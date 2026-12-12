package net.syncmaterial.syncmaterial.gametest.client;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;

/** Legacy 同一项目跨维度的真实取货、容器和线框恢复证据。 */
public final class LegacyDimensionPickupClientGameTest implements FabricClientGameTest {
    private static final String OVERWORLD = "minecraft:overworld";
    private static final String NETHER = "minecraft:the_nether";
    private static final String STONE = "minecraft:stone";

    @Override
    public void runTest(ClientGameTestContext context) {
        String projectId = "legacy-dimension-pickup-" + UUID.randomUUID();
        List<Fixture> fixtures = new ArrayList<>();
        try (var server = context.worldBuilder().createServer();
             var connection = server.connect()) {
            Objects.requireNonNull(connection, "legacy dimension test client connection");
            try {
                await(context, () -> context.computeOnClient(client -> ClientProtocolState.isUsable()),
                        "protocol handshake");
                Fixture overworld = prepareOverworld(server, projectId);
                fixtures.add(overworld);
                await(context, () -> server.computeOnServer(instance -> scanned(
                        LegacyServerRegistry.get(instance), overworld, OVERWORLD, 16)),
                        "initial overworld containers and SQLite scan");

                context.runOnClient(client -> {
                    if (!SyncMaterialClient.requestMaterialList(projectId)) {
                        throw new AssertionError("无法打开 legacy 真实项目材料清单");
                    }
                });
                context.waitForScreen(GuiMaterialList.class);
                context.runOnClient(client -> {
                    ProjectViewClient.current().orElseThrow().setOutlines(projectId, true);
                    GuiMaterialList gui = (GuiMaterialList) ClientScreenAccess.currentScreen(client);
                    if (!gui.togglePickupMode()) {
                        throw new AssertionError("生产 GuiMaterialList.togglePickupMode 未能开启取货");
                    }
                });
                await(context, () -> context.computeOnClient(client ->
                        hasWarehouse(client, projectId, OVERWORLD, overworld.container())
                                && hasVisibleArea(projectId, "Overworld staging", OVERWORLD)),
                        "overworld pickup and outline");
                var oldView = context.computeOnClient(client -> ProjectViewClient.current().orElseThrow()
                        .viewToken(ProjectViewScope.project(projectId)));

                Fixture nether = prepareNether(server, projectId);
                fixtures.add(nether);
                await(context, () -> server.computeOnServer(instance -> scanned(
                        LegacyServerRegistry.get(instance), nether, NETHER, 32)),
                        "nether containers and SQLite scan");
                teleportToNether(server);
                await(context, () -> context.computeOnClient(client -> {
                    if (client.player == null || !NETHER.equals(McCompat.dimensionId(client.player.level()))) {
                        return false;
                    }
                    var current = ProjectViewClient.current().orElseThrow()
                            .viewToken(ProjectViewScope.project(projectId));
                    return current != null && current.generation() > oldView.generation()
                            && noContainer(client, projectId, overworld.container());
                }), "client dimension transition and old-view withdrawal");
                context.computeOnClient(client -> {
                    assertNoContainer(client, projectId, overworld.container());
                    return null;
                });

                await(context, () -> context.computeOnClient(client ->
                        hasWarehouse(client, projectId, NETHER, nether.container())
                                && hasVisibleArea(projectId, "Nether staging", NETHER)
                                && !hasVisibleArea(projectId, "Overworld staging", NETHER)),
                        "nether pickup and outline recovery without reopening or manual refresh");
                long recoveredGeneration = context.computeOnClient(client -> ProjectViewClient.current()
                        .orElseThrow().viewToken(ProjectViewScope.project(projectId)).generation());

                // 旧维度真实脏容器与区块扫描仍可运行，但发布必须读取玩家当前维度，不能把
                // 已恢复的视图代次或下界投影替换回主世界。
                server.computeOnServer(instance -> {
                    LegacyServerContext owner = LegacyServerRegistry.get(instance);
                    ServerLevel level = instance.getLevel(Level.OVERWORLD);
                    owner.staging().scheduleContainerScan(overworld.container(), level);
                    owner.staging().scanChunkForContainerAreas(
                            level.getChunkAt(overworld.container()), level);
                    owner.projectViews().markWarehouseDirty(projectId);
                    return null;
                });
                context.waitTicks(30);
                await(context, () -> context.computeOnClient(client -> {
                    var current = ProjectViewClient.current().orElseThrow()
                            .viewToken(ProjectViewScope.project(projectId));
                    return current.generation() == recoveredGeneration
                            && hasWarehouse(client, projectId, NETHER, nether.container())
                            && hasVisibleArea(projectId, "Nether staging", NETHER)
                            && !hasVisibleArea(projectId, "Overworld staging", NETHER)
                            && noContainer(client, projectId, overworld.container());
                }), "old-world events remain isolated from the recovered legacy view");
            } finally {
                context.runOnClient(client -> {
                    if (ClientSessionManager.pickup().isActive()
                            && ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui
                            && projectId.equals(gui.getSchematicId())) {
                        gui.togglePickupMode();
                    }
                    ProjectViewClient.current().ifPresent(view -> {
                        view.setOutlines(projectId, false);
                        view.closeProject(true);
                    });
                    ClientSessionManager.pickup().clear();
                    InventoryWatcher.clearContext();
                    ClientScreenAccess.showScreen(client, null);
                });
                cleanup(server, projectId, fixtures);
            }
        } finally {
            context.runOnClient(client -> InventoryWatcher.clearContext());
        }
    }

    private static Fixture prepareOverworld(TestDedicatedServerContext server, String projectId) {
        return server.computeOnServer(instance -> {
            LegacyServerContext owner = LegacyServerRegistry.get(instance);
            if (owner == null) throw new AssertionError("legacy 跨维度测试上下文未初始化");
            var player = instance.getPlayerList().getPlayers().get(0);
            ServerLevel level = player.level();
            try {
                owner.database().executeUpdate(
                        "INSERT INTO schematics (id, name, file_path, uploaded_by) VALUES (?, ?, ?, ?)",
                        projectId, "Legacy dimension pickup", "/legacy-dimension.litematic",
                        player.getName().getString());
                owner.database().executeUpdate(
                        "INSERT INTO material_entries (schematic_id, item_id, count) VALUES (?, ?, ?)",
                        projectId, STONE, 64);
            } catch (SQLException failure) {
                throw new RuntimeException("创建 legacy 跨维度项目失败", failure);
            }
            BlockPos staging = player.blockPosition().offset(2, 2, 2);
            BlockPos warehouse = player.blockPosition().offset(5, 2, 5);
            return createFixture(owner, level, projectId, "Overworld", staging, warehouse, 16);
        });
    }

    private static Fixture prepareNether(TestDedicatedServerContext server, String projectId) {
        return server.computeOnServer(instance -> {
            LegacyServerContext owner = LegacyServerRegistry.get(instance);
            ServerLevel level = instance.getLevel(Level.NETHER);
            return createFixture(owner, level, projectId, "Nether",
                    new BlockPos(102, 201, 102), new BlockPos(105, 201, 105), 32);
        });
    }

    private static Fixture createFixture(LegacyServerContext owner, ServerLevel level, String projectId,
            String prefix, BlockPos staging, BlockPos warehouse, int count) {
        String world = McCompat.dimensionId(level);
        level.setBlockAndUpdate(staging, Blocks.BARREL.defaultBlockState());
        level.setBlockAndUpdate(warehouse, Blocks.BARREL.defaultBlockState());
        ((Container) level.getBlockEntity(staging)).setItem(0, new ItemStack(Items.STONE, 8));
        ((Container) level.getBlockEntity(warehouse)).setItem(0, new ItemStack(Items.STONE, count));
        int stagingId = owner.staging().addStagingArea(projectId, world, prefix + " staging",
                staging.getX(), staging.getY(), staging.getZ(),
                staging.getX(), staging.getY(), staging.getZ());
        int warehouseId = owner.staging().addWarehouse(prefix + " warehouse", world,
                warehouse.getX(), warehouse.getY(), warehouse.getZ(),
                warehouse.getX(), warehouse.getY(), warehouse.getZ());
        if (stagingId <= 0 || warehouseId <= 0) {
            throw new AssertionError(prefix + " 真实区域夹具创建失败");
        }
        owner.staging().addWarehouseReference(projectId, warehouseId);
        if (!owner.staging().rescanStagingAreaExact(stagingId)
                || !owner.staging().rescanWarehouseExact(warehouseId)) {
            throw new AssertionError(prefix + " 已加载真实容器未完成整区扫描");
        }
        return new Fixture(stagingId, warehouseId, staging, warehouse);
    }

    private static boolean scanned(LegacyServerContext owner, Fixture fixture,
            String world, int warehouseCount) {
        if (owner == null || !owner.staging().isStagingAreaCurrent(fixture.stagingId())
                || !owner.staging().isWarehouseCurrent(fixture.warehouseId())
                || areaCount(owner, "staging_area_inventory", "staging_area_id",
                        fixture.stagingId()) != 8
                || areaCount(owner, "warehouse_inventory", "warehouse_id",
                        fixture.warehouseId()) != warehouseCount) {
            return false;
        }
        return owner.staging().getContainerEntriesForWarehouses(Set.of(fixture.warehouseId()), world)
                .stream().anyMatch(entry -> entry.posX() == fixture.container().getX()
                        && entry.posY() == fixture.container().getY()
                        && entry.posZ() == fixture.container().getZ()
                        && entry.itemIds().contains(STONE));
    }

    private static long areaCount(LegacyServerContext owner, String table, String column, int areaId) {
        try (var rows = owner.database().executeQuery("SELECT COALESCE(SUM(count), 0) FROM "
                + table + " WHERE " + column + " = ? AND item_id = ?", areaId, STONE)) {
            rows.next();
            return rows.getLong(1);
        } catch (SQLException failure) {
            throw new RuntimeException("读取 legacy 分区域真实库存失败", failure);
        }
    }

    private static void teleportToNether(TestDedicatedServerContext server) {
        server.runOnServer(instance -> {
            var player = instance.getPlayerList().getPlayers().get(0);
            ServerLevel nether = instance.getLevel(Level.NETHER);
            int baseY = 200;
            for (int dx = -1; dx <= 3; dx++) {
                for (int dz = -1; dz <= 3; dz++) {
                    nether.setBlock(new BlockPos(100 + dx, baseY - 1, 100 + dz),
                            Blocks.STONE.defaultBlockState(), 3);
                    for (int dy = 0; dy <= 2; dy++) {
                        nether.setBlock(new BlockPos(100 + dx, baseY + dy, 100 + dz),
                                Blocks.AIR.defaultBlockState(), 3);
                    }
                }
            }
            player.teleportTo(nether, 100.5, baseY, 100.5, Set.of(), 0f, 0f, true);
        });
    }

    private static boolean hasWarehouse(Minecraft client, String projectId, String world,
            BlockPos container) {
        if (!ClientSessionManager.pickup().isActive()) return false;
        var store = ProjectViewClient.current().flatMap(ProjectViewClient::projectStore).orElse(null);
        if (store == null || !store.hasWarehouseSnapshot() || store.warehouseUnavailable()
                || !world.equals(store.warehouseWorld())
                || store.warehouse().stream().anyMatch(observation ->
                        !world.equals(observation.key().world()))) {
            return false;
        }
        // legacy SQLite 只保存逐容器物品存在性，不保存逐箱数量。16/32 的真实数量由 scanned
        // 在服务端权威表核对；网络侧必须保持 opaque，不能伪造精确逐箱计数。
        boolean authoritative = store.warehouse().stream().anyMatch(observation ->
                observation.key().world().equals(world)
                        && observation.key().x() == container.getX()
                        && observation.key().y() == container.getY()
                        && observation.key().z() == container.getZ()
                        && observation.isOpaque() && observation.presentItemIds().contains(STONE));
        var rendered = StagingAreaRenderer.getInstance().getProjectWarehouseContainers(projectId);
        return authoritative && rendered != null && rendered.loaded() && world.equals(rendered.world())
                && rendered.entries().stream().anyMatch(entry -> entry.posX() == container.getX()
                && entry.posY() == container.getY() && entry.posZ() == container.getZ()
                && entry.itemIds().contains(STONE));
    }

    private static boolean noContainer(Minecraft client, String projectId, BlockPos container) {
        var store = ProjectViewClient.current().flatMap(ProjectViewClient::projectStore).orElse(null);
        boolean stored = store != null && store.warehouse().stream().anyMatch(observation ->
                observation.key().x() == container.getX() && observation.key().y() == container.getY()
                        && observation.key().z() == container.getZ());
        var rendered = StagingAreaRenderer.getInstance().getProjectWarehouseContainers(projectId);
        boolean drawn = rendered != null && rendered.entries().stream().anyMatch(entry ->
                entry.posX() == container.getX() && entry.posY() == container.getY()
                        && entry.posZ() == container.getZ());
        return !stored && !drawn;
    }

    private static void assertNoContainer(Minecraft client, String projectId, BlockPos container) {
        if (!noContainer(client, projectId, container)) {
            throw new AssertionError("旧维度取货容器在视图切换后仍残留");
        }
    }

    private static boolean hasVisibleArea(String projectId, String name, String world) {
        var state = ClientSessionManager.current().orElseThrow().rendering();
        if (!state.isRenderEnabled(projectId)) return false;
        var snapshot = state.projectAreas(projectId);
        var currentView = ProjectViewClient.current().orElseThrow()
                .viewToken(ProjectViewScope.project(projectId));
        // 名称相同也不能接受旧代次残留：权威线框必须属于当前客户端视图身份。
        if (snapshot == null || currentView == null || !currentView.equals(snapshot.viewIdentity())) {
            return false;
        }
        return snapshot.areas().stream()
                .anyMatch(area -> area.name().equals(name) && world.equals(area.world()));
    }

    private static void cleanup(TestDedicatedServerContext server, String projectId,
            List<Fixture> fixtures) {
        server.computeOnServer(instance -> {
            LegacyServerContext owner = LegacyServerRegistry.get(instance);
            if (owner == null) return null;
            for (Fixture fixture : fixtures) {
                owner.staging().deleteWarehouse(fixture.warehouseId());
                ServerLevel level = fixture.warehouseId() == fixtures.get(0).warehouseId()
                        ? instance.getLevel(Level.OVERWORLD) : instance.getLevel(Level.NETHER);
                level.setBlockAndUpdate(fixture.staging(), Blocks.AIR.defaultBlockState());
                level.setBlockAndUpdate(fixture.container(), Blocks.AIR.defaultBlockState());
            }
            try {
                owner.database().deleteSchematicRecords(projectId);
            } catch (SQLException failure) {
                throw new RuntimeException("清理 legacy 跨维度项目失败", failure);
            }
            return null;
        });
    }

    private static void await(ClientGameTestContext context, BooleanSupplier condition, String message) {
        for (int tick = 0; tick < 400; tick++) {
            if (condition.getAsBoolean()) return;
            context.waitTicks(1);
        }
        String detail = context.computeOnClient(client -> ProjectViewClient.current()
                .flatMap(ProjectViewClient::projectStore).map(store -> "scope=" + store.scope()
                        + ", generation=" + ProjectViewClient.current().orElseThrow()
                        .viewToken(store.scope()) + ", world=" + store.warehouseWorld()
                        + ", unavailable=" + store.warehouseUnavailable()
                        + ", containers=" + store.warehouse()
                        + ", rendered=" + StagingAreaRenderer.getInstance().getWarehouseContainers()
                        + ", projectedAreas=" + ClientSessionManager.current().orElseThrow().rendering()
                        .allProjectAreas())
                .orElse("no project view"));
        throw new AssertionError(message + "; " + detail);
    }

    private record Fixture(int stagingId, int warehouseId, BlockPos staging, BlockPos container) {}
}
