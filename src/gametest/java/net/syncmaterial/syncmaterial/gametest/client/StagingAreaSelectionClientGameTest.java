package net.syncmaterial.syncmaterial.gametest.client;

import java.sql.SQLException;
import java.util.Optional;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.gametest.LegacyDatabaseFixture;
import net.syncmaterial.syncmaterial.client.gui.StagingAreaSelector;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.network.StagingAreaConfigC2SPacket;
import net.syncmaterial.syncmaterial.server.SchematicDatabase;

/**
 * 准星选区 → 创建备货区 → 服务端扫描统计 的端到端测试。
 *
 * 覆盖三段此前无自动化验证的链路：
 * 1. 选区状态机：start 关界面、左右键设点、确认回调携带正确坐标、取消不回调
 * 2. 备货区创建：ADD 包 → 服务端建区 → 响应回客户端 → 渲染器收到线框数据
 * 3. 备货区扫描：区内放箱子装物品 → 服务端统计出该材料的备货区存量
 *
 * 左右键由 KeyMapping.isDown() 读取，Enter/Esc 经 MaLiLib 键盘事件进入同一
 * 选区状态机；本用例全部通过客户端合成输入驱动，不直接调用确认/取消方法。
 */
public class StagingAreaSelectionClientGameTest implements FabricClientGameTest {

    private static final BlockPos POS1 = new BlockPos(4, 64, 4);
    private static final BlockPos POS2 = new BlockPos(6, 66, 6);
    /** 箱子放在选区内部，用于验证服务端扫描确实覆盖该范围 */
    private static final BlockPos CHEST_POS = new BlockPos(5, 65, 5);

    @Override
    public void runTest(ClientGameTestContext ctx) {
        String schematicId = "client-selection-" + System.nanoTime();

        try (var server = ctx.worldBuilder().createServer();
             var connection = server.connect()) {

            ctx.waitTicks(20);

            int materialId = onDatabase(server, database -> {
                database.executeUpdate(
                    "INSERT INTO schematics (id, name, file_path, uploaded_by) VALUES (?, ?, ?, ?)",
                    schematicId, "Selection Test", "/selection-test.litematic", "Player0");
                database.executeUpdate(
                    "INSERT INTO material_entries (schematic_id, item_id, count) VALUES (?, ?, ?)",
                    schematicId, "minecraft:stone", 64);
                try (var result = database.executeQuery("SELECT last_insert_rowid()")) {
                    result.next();
                    return result.getInt(1);
                }
            });

            // ===== 第一段：选区状态机 =====

            ctx.runOnClient(client -> {
                if (!net.syncmaterial.syncmaterial.client.SyncMaterialClient.requestMaterialList(schematicId)) {
                    throw new AssertionError("无法打开选区所属的真实项目视图");
                }
            });
            ctx.waitForScreen(net.syncmaterial.syncmaterial.client.gui.GuiMaterialList.class);
            ctx.runOnClient(client -> {
                net.syncmaterial.syncmaterial.client.ProjectViewClient.current()
                        .ifPresent(view -> view.openEditor(schematicId));
                net.syncmaterial.syncmaterial.client.ClientScreenAccess.showScreen(client, null);
            });

            verifyCancelDoesNotCallBack(ctx, schematicId);
            BlockPos[] confirmed = verifyConfirmReportsPositions(ctx, schematicId);

            // ===== 第二段：用选区结果创建备货区 =====

            long addRequest = ctx.computeOnClient(client ->
                    net.syncmaterial.syncmaterial.client.ProjectViewClient.current()
                            .map(view -> view.areaConfig(
                                    net.syncmaterial.syncmaterial.core.ProjectViewScope.project(schematicId),
                                    0, "ADD", Optional.of(new StagingAreaConfigC2SPacket.AreaData(
                                            "选区备货区", confirmed[0].getX(), confirmed[0].getY(), confirmed[0].getZ(),
                                            confirmed[1].getX(), confirmed[1].getY(), confirmed[1].getZ(),
                                            Optional.of("minecraft:overworld")))))
                            .orElse(-1L));
            if (addRequest <= 0) throw new AssertionError("协议5 ADD 未绑定到原项目视图");

            int areaId = waitForAreaId(ctx, server, schematicId);
            if (areaId <= 0) {
                throw new AssertionError("发送 ADD 后服务端未创建备货区");
            }

            // 服务端响应应回流到渲染器：客户端能画出这个备货区的线框
            boolean rendererHasArea = waitForCondition(ctx, () ->
                ctx.computeOnClient(client -> {
                    var projection = net.syncmaterial.syncmaterial.client.session.ClientSessionManager.current()
                            .orElseThrow().rendering().projectAreas(schematicId);
                    return projection != null && !projection.areas().isEmpty();
                }));
            if (!rendererHasArea) {
                throw new AssertionError("备货区创建后客户端渲染器未收到线框数据");
            }

            // ===== 第三段：备货区扫描统计 =====

            server.runOnServer(instance -> {
                var level = instance.overworld();
                level.setBlock(CHEST_POS, Blocks.CHEST.defaultBlockState(), 3);
                if (level.getBlockEntity(CHEST_POS)
                        instanceof net.minecraft.world.level.block.entity.ChestBlockEntity chest) {
                    chest.setItem(0, new net.minecraft.world.item.ItemStack(
                        net.minecraft.world.item.Items.STONE, 32));
                    chest.setChanged();
                }
            });

            long staged = waitForStagingCount(ctx, server, schematicId, 32);
            if (staged != 32) {
                throw new AssertionError(
                    "选区内箱子放入 32 个石头后备货区存量应为 32，实际为 " + staged);
            }

            onDatabase(server, database -> {
                database.executeUpdate("DELETE FROM schematics WHERE id = ?", schematicId);
                return null;
            });
        } finally {
            ctx.runOnClient(client -> {
                StagingAreaSelector.getInstance().reset();
                StagingAreaRenderer.getInstance().removeRenderData(schematicId);
            });
        }
    }

    /** 取消选区不应触发回调，且必须退出激活态（残留会让下次进服仍处于选区模式） */
    private void verifyCancelDoesNotCallBack(ClientGameTestContext ctx, String schematicId) {
        boolean[] called = {false};
        ctx.runOnClient(client -> StagingAreaSelector.getInstance().start(
            (name, p1, p2) -> called[0] = true, null, "取消测试", POS1, POS2,
                StagingAreaSelector.TargetType.STAGING_AREA, schematicId, -1));
        ctx.waitTicks(5);

        boolean activeAfterStart = ctx.computeOnClient(client ->
            StagingAreaSelector.getInstance().isActive());
        if (!activeAfterStart) {
            throw new AssertionError("start 后选区模式应处于激活态");
        }

        ctx.getInput().pressKey(256);
        ctx.waitTicks(5);

        boolean stillActive = ctx.computeOnClient(client ->
            StagingAreaSelector.getInstance().isActive());
        if (stillActive) {
            throw new AssertionError("取消选区后仍处于激活态，下次进服会残留选区模式");
        }
        if (called[0]) {
            throw new AssertionError("取消选区不应触发确认回调");
        }
    }

    /** 确认选区应把两个角点原样交给回调 */
    private BlockPos[] verifyConfirmReportsPositions(ClientGameTestContext ctx, String schematicId) {
        BlockPos[] captured = new BlockPos[2];
        ctx.runOnClient(client -> StagingAreaSelector.getInstance().start(
            (name, p1, p2) -> {
                captured[0] = p1;
                captured[1] = p2;
            }, null, "确认测试", POS1, POS2, StagingAreaSelector.TargetType.STAGING_AREA,
                schematicId, -1));
        ctx.waitTicks(5);

        ctx.getInput().pressKey(257);
        ctx.waitTicks(5);

        if (!POS1.equals(captured[0]) || !POS2.equals(captured[1])) {
            throw new AssertionError("确认选区回调收到的坐标不正确: pos1=" + captured[0]
                + ", pos2=" + captured[1] + "（期望 " + POS1 + " / " + POS2 + "）");
        }

        boolean stillActive = ctx.computeOnClient(client ->
            StagingAreaSelector.getInstance().isActive());
        if (stillActive) {
            throw new AssertionError("确认选区后应退出激活态");
        }
        return captured;
    }

    private int waitForAreaId(ClientGameTestContext ctx, TestDedicatedServerContext server,
                              String schematicId) {
        for (int elapsed = 0; elapsed < 60; elapsed += 5) {
            ctx.waitTicks(5);
            int id = onDatabase(server, database -> {
                try (var result = database.executeQuery(
                    "SELECT id FROM staging_areas WHERE schematic_id = ?", schematicId)) {
                    return result.next() ? result.getInt("id") : -1;
                }
            });
            if (id > 0) {
                return id;
            }
        }
        return -1;
    }

    private long waitForStagingCount(ClientGameTestContext ctx, TestDedicatedServerContext server,
                                    String schematicId, long expected) {
        long last = -1;
        for (int elapsed = 0; elapsed < 100; elapsed += 5) {
            ctx.waitTicks(5);
            last = server.computeOnServer(instance -> {
                var manager = LegacyDatabaseFixture.staging();
                return manager == null ? -1L
                    : manager.getStagingCountForMaterial(schematicId, "minecraft:stone");
            });
            if (last == expected) {
                return last;
            }
        }
        return last;
    }

    private boolean waitForCondition(ClientGameTestContext ctx, java.util.function.Supplier<Boolean> condition) {
        for (int elapsed = 0; elapsed < 60; elapsed += 5) {
            ctx.waitTicks(5);
            if (Boolean.TRUE.equals(condition.get())) {
                return true;
            }
        }
        return false;
    }

    private <T> T onDatabase(TestDedicatedServerContext server,
                             SqlFunction<SchematicDatabase, T> action) {
        return server.computeOnServer(instance -> {
            try {
                return action.apply(LegacyDatabaseFixture.database());
            } catch (SQLException e) {
                throw new RuntimeException("测试数据库操作失败", e);
            }
        });
    }

    @FunctionalInterface
    private interface SqlFunction<I, O> {
        O apply(I input) throws SQLException;
    }
}
