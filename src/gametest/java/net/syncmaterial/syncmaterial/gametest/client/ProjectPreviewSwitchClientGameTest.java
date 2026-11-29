package net.syncmaterial.syncmaterial.gametest.client;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.MaterialListEntry;
import net.syncmaterial.syncmaterial.client.gui.SyncMaterialList;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.server.SchematicDatabase;
import net.syncmaterial.syncmaterial.server.runtime.BackendMode;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/** Real two-project proof that browsing is read-only and only explicit promotion moves inventory. */
public final class ProjectPreviewSwitchClientGameTest implements FabricClientGameTest {
    private static final String DIRT = "minecraft:dirt";

    @Override
    public void runTest(ClientGameTestContext context) {
        runScenario(context);
    }

    public static void runScenario(ClientGameTestContext context) {
        String suffix = UUID.randomUUID().toString();
        String projectA = "preview-a-" + suffix;
        String projectB = "preview-b-" + suffix;
        try (var server = context.worldBuilder().createServer();
             var connection = server.connect()) {
            if (connection == null) throw new AssertionError("测试客户端连接未建立");
            try {
                context.waitTicks(20);
                int materialA = insertProject(server, projectA, "Preview A");
                int materialB = insertProject(server, projectB, "Preview B");
                context.waitFor(client -> ClientProtocolState.serverSupports(
                        ProtocolVersion.SCOPED_PROJECT_VIEWS));

                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.requestMaterialList(projectA), "A 项目打开请求未发送"));
                waitActiveProgress(context, projectA);
                SyncMaterialList activeA = activeList(context);
                claim(context, activeA, materialA);
                server.runCommand("give @a minecraft:dirt 6");
                waitInventory(context, server, projectA, materialA, 6);
                waitAvailable(context, activeA, materialA, 6, "A 初始背包贡献");

                context.runOnClient(client -> {
                    var session = ClientSessionManager.current().orElseThrow();
                    session.pickup().setActive(true);
                    session.projectView().setPickup(projectA, true);
                });

                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.requestMaterialList(projectB), "B 预览请求未发送"));
                waitPreviewProgress(context, projectB);
                require(context, () -> context.computeOnClient(client ->
                        SyncMaterialClient.getActiveMaterialList() == activeA
                                && ClientSessionManager.current().orElseThrow().projectCoordinator()
                                .previewScreen().isPreviewMode()), "打开 B 预览后 A 不再是活动模型");
                SyncMaterialList previewB = previewList(context);

                server.runCommand("clear @a minecraft:dirt");
                waitInventory(context, server, projectA, materialA, 0);
                waitAvailable(context, activeA, materialA, 0, "预览期间 A 清空背包");
                waitAvailable(context, previewB, materialB, 0, "B 预览只读计数");
                server.runCommand("give @a minecraft:dirt 5");
                waitInventory(context, server, projectA, materialA, 5);
                waitAvailable(context, activeA, materialA, 5, "预览期间 A 新背包贡献");

                context.runOnClient(client -> ClientSessionManager.current().orElseThrow()
                        .projectCoordinator().closePreview());
                require(context, () -> context.computeOnClient(client ->
                        ClientSessionManager.current().orElseThrow().projectCoordinator()
                                .previewMaterialList() == null
                                && SyncMaterialClient.getActiveMaterialList() == activeA),
                        "关闭预览后活动模型发生变化");
                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.requestMaterialList(projectA), "回点 A 材料清单失败"));
                waitActiveConfiguration(context, projectA);
                waitForAreaInterest(context, server, projectA);
                server.runCommand("give @a minecraft:dirt 1");
                waitInventory(context, server, projectA, materialA, 6);
                waitAvailable(context, activeA, materialA, 6, "关闭预览后的 A 背包贡献");

                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.requestMaterialList(projectB), "第二次 B 预览请求未发送"));
                waitPreviewProgress(context, projectB);
                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.promoteToCurrentProject(projectB), "B 显式提升未接受"));
                waitActiveProgress(context, projectB);
                waitActiveConfiguration(context, projectB);
                waitForAreaInterest(context, server, projectB);
                require(context, () -> context.computeOnClient(client -> {
                    var session = ClientSessionManager.current().orElseThrow();
                    return session.projectCoordinator().previewMaterialList() == null
                            && session.pickup().isActive()
                            && projectB.equals(session.inventory().currentSchematicId())
                            && (session.projectView().desiredMask()
                            & InterestKind.WAREHOUSE_CONTENTS.bit()) != 0
                            && (session.projectView().desiredMask()
                            & InterestKind.AREA_CONFIG.bit()) != 0;
                }), "提升后背包或取货上下文未完整迁移");
                waitForWarehouseInterest(context, server, projectB);

                SyncMaterialList activeB = activeList(context);
                claim(context, activeB, materialB);
                waitInventory(context, server, projectB, materialB, 6);
                waitAvailable(context, activeB, materialB, 6, "提升后 B 接收当前背包");

                server.runCommand("clear @a minecraft:dirt");
                waitInventory(context, server, projectB, materialB, 0);
                waitAvailable(context, activeB, materialB, 0, "提升后 B 清空背包");
                int inactiveA = persistedInventory(server, projectA, materialA);
                if (inactiveA != 6) {
                    throw new AssertionError("B 活跃后 A 的最后已知贡献被改写: " + inactiveA);
                }
            } finally {
                context.runOnClient(client -> {
                    ProjectViewClient.current().ifPresent(view -> view.closeProject(true));
                    InventoryWatcher.clearContext();
                    ClientSessionManager.current().ifPresent(session -> session.pickup().clear());
                });
                removeProject(server, projectA);
                removeProject(server, projectB);
            }
        }
    }

    private static void claim(ClientGameTestContext context, SyncMaterialList list, int materialId) {
        MaterialListEntry entry = findEntry(list, materialId);
        context.runOnClient(client -> list.claimEntry(entry));
        require(context, () -> context.computeOnClient(client -> entry.isCurrentPlayerClaimed()),
                "材料认领未生效: " + materialId);
    }

    private static void waitActiveProgress(ClientGameTestContext context, String projectId) {
        require(context, () -> context.computeOnClient(client -> {
            SyncMaterialList list = SyncMaterialClient.getActiveMaterialList();
            return list != null && projectId.equals(list.getSchematicId())
                    && list.hasProjectProgress() && !list.getMaterialsAll().isEmpty();
        }), "活动项目未收到权威进度: " + projectId);
    }

    private static void waitActiveConfiguration(ClientGameTestContext context, String projectId) {
        require(context, () -> context.computeOnClient(client -> {
            var session = ClientSessionManager.current().orElseThrow();
            return (session.projectView().desiredMask() & InterestKind.AREA_CONFIG.bit()) != 0
                    && session.projectView().projectStore()
                    .filter(store -> store.scope().isProject()
                            && projectId.equals(store.scope().projectId()))
                    .flatMap(store -> store.configuration("LIST")).isPresent();
        }), "活动项目未恢复区域配置订阅: " + projectId);
    }

    private static void waitPreviewProgress(ClientGameTestContext context, String projectId) {
        require(context, () -> context.computeOnClient(client -> {
            SyncMaterialList list = ClientSessionManager.current().orElseThrow()
                    .projectCoordinator().previewMaterialList();
            return list != null && projectId.equals(list.getSchematicId())
                    && list.hasProjectProgress() && !list.getMaterialsAll().isEmpty();
        }), "预览项目未收到权威进度: " + projectId);
    }

    private static SyncMaterialList activeList(ClientGameTestContext context) {
        return context.computeOnClient(client -> SyncMaterialClient.getActiveMaterialList());
    }

    private static SyncMaterialList previewList(ClientGameTestContext context) {
        return context.computeOnClient(client -> ClientSessionManager.current().orElseThrow()
                .projectCoordinator().previewMaterialList());
    }

    private static MaterialListEntry findEntry(SyncMaterialList list, int materialId) {
        return list.getMaterialsAll().stream().filter(entry -> entry.getDatabaseId() == materialId)
                .findFirst().orElseThrow(() -> new AssertionError("材料不存在: " + materialId));
    }

    private static void waitAvailable(ClientGameTestContext context, SyncMaterialList list,
            int materialId, long expected, String label) {
        require(context, () -> context.computeOnClient(client ->
                findEntry(list, materialId).getCountAvailable() == expected),
                () -> label + "应为 " + expected + "，实际为 " + findEntry(list, materialId).getCountAvailable());
    }

    private static void waitInventory(ClientGameTestContext context, TestDedicatedServerContext server,
            String projectId, int materialId, int expected) {
        require(context, () -> persistedInventory(server, projectId, materialId) == expected,
                () -> projectId + " 服务端背包应为 " + expected + "，实际为 "
                        + persistedInventory(server, projectId, materialId));
    }

    private static int persistedInventory(TestDedicatedServerContext server, String projectId, int materialId) {
        return server.computeOnServer(instance -> {
            if (BackendMode.isFoundationEnabled()) {
                var player = instance.getPlayerList().getPlayers().get(0);
                var identity = new PlayerIdentity(player.getUUID(), player.getName().getString());
                return ServerRuntimeRegistry.get(instance).store().inventory(projectId, identity).join()
                        .getOrDefault(materialId, 0L).intValue();
            }
            try (var result = SyncMaterial.getSharedDatabase().executeQuery(
                    "SELECT count FROM player_inventories WHERE schematic_id = ? AND material_id = ?",
                    projectId, materialId)) {
                return result.next() ? result.getInt("count") : 0;
            } catch (SQLException failure) {
                throw new RuntimeException("读取 legacy 背包失败", failure);
            }
        });
    }

    private static int insertProject(TestDedicatedServerContext server, String projectId, String name) {
        return server.computeOnServer(instance -> {
            if (BackendMode.isFoundationEnabled()) {
                var runtime = ServerRuntimeRegistry.get(instance);
                var player = instance.getPlayerList().getPlayers().get(0);
                var owner = new PlayerIdentity(player.getUUID(), player.getName().getString());
                runtime.store().ingest(new SchematicMetadata(projectId, name,
                                Path.of("preview.litematic"), "preview", owner),
                        List.of(new MaterialCount(DIRT, 64)), runtime.interpretationId()).join();
                return runtime.store().findProject(projectId).join().orElseThrow()
                        .materials().get(0).id();
            }
            try {
                SchematicDatabase database = SyncMaterial.getSharedDatabase();
                database.executeUpdate(
                        "INSERT INTO schematics (id, name, file_path, uploaded_by) VALUES (?, ?, ?, ?)",
                        projectId, name, "/preview.litematic", "Player0");
                database.executeUpdate(
                        "INSERT INTO material_entries (schematic_id, item_id, count) VALUES (?, ?, ?)",
                        projectId, DIRT, 64);
                try (var result = database.executeQuery("SELECT last_insert_rowid()")) {
                    result.next();
                    return result.getInt(1);
                }
            } catch (SQLException failure) {
                throw new RuntimeException("创建 legacy 预览项目失败", failure);
            }
        });
    }

    private static void removeProject(TestDedicatedServerContext server, String projectId) {
        server.computeOnServer(instance -> {
            if (BackendMode.isFoundationEnabled()) {
                ServerRuntimeRegistry.get(instance).store().removeProject(projectId).join();
                return null;
            }
            try {
                SchematicDatabase database = SyncMaterial.getSharedDatabase();
                database.executeUpdate("DELETE FROM claims WHERE schematic_id = ?", projectId);
                database.executeUpdate("DELETE FROM player_inventories WHERE schematic_id = ?", projectId);
                database.executeUpdate("DELETE FROM material_entries WHERE schematic_id = ?", projectId);
                database.executeUpdate("DELETE FROM schematics WHERE id = ?", projectId);
                return null;
            } catch (SQLException failure) {
                throw new RuntimeException("清理 legacy 预览项目失败", failure);
            }
        });
    }

    private static void waitForWarehouseInterest(ClientGameTestContext context,
            TestDedicatedServerContext server, String projectId) {
        waitForInterest(context, server, projectId, InterestKind.WAREHOUSE_CONTENTS,
                "提升后服务端取货兴趣与本地状态不一致");
    }

    private static void waitForAreaInterest(ClientGameTestContext context,
            TestDedicatedServerContext server, String projectId) {
        waitForInterest(context, server, projectId, InterestKind.AREA_CONFIG,
                "活动项目服务端区域配置兴趣未恢复");
    }

    private static void waitForInterest(ClientGameTestContext context, TestDedicatedServerContext server,
            String projectId, InterestKind kind, String message) {
        require(context, () -> Boolean.TRUE.equals(server.computeOnServer(instance -> {
            var views = BackendMode.isFoundationEnabled()
                    ? ServerRuntimeRegistry.get(instance).views().views(projectId, kind)
                    : net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry.get(instance)
                    .views().views(projectId, kind);
            return views.size() == 1 && (views.get(0).mask() & kind.bit()) != 0;
        })), message);
    }

    private static void requireTrue(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void require(ClientGameTestContext context, BooleanSupplier condition, String message) {
        require(context, condition, () -> message);
    }

    private static void require(ClientGameTestContext context, BooleanSupplier condition,
            java.util.function.Supplier<String> message) {
        for (int elapsed = 0; elapsed < 240; elapsed += 5) {
            if (condition.getAsBoolean()) return;
            context.waitTicks(5);
        }
        throw new AssertionError(message.get());
    }
}
