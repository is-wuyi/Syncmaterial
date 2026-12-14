package net.syncmaterial.syncmaterial.gametest.client;

import java.sql.SQLException;
import java.util.List;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.syncmaterial.syncmaterial.gametest.common.ProjectPreviewSwitchScenario;
import net.syncmaterial.syncmaterial.api.MaterialEntry;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.server.SchematicDatabase;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;

/** Legacy entry for the shared preview contract and its old-protocol pickup assertions. */
public final class ProjectPreviewSwitchClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        ProjectPreviewSwitchScenario.runScenario(context, new LegacyBackend());
    }

    private static final class LegacyBackend implements ProjectPreviewSwitchScenario.Backend {
        private static final String DIRT = "minecraft:dirt";

        @Override
        public int insertProject(TestDedicatedServerContext server, String projectId, String name) {
            return server.computeOnServer(instance -> {
                try {
                    SchematicDatabase database = legacyOwner(instance).database();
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

        @Override
        public int persistedInventory(TestDedicatedServerContext server, String projectId, int materialId) {
            return server.computeOnServer(instance -> {
                try (var result = legacyOwner(instance).database().executeQuery(
                        "SELECT count FROM player_inventories WHERE schematic_id = ? AND material_id = ?",
                        projectId, materialId)) {
                    return result.next() ? result.getInt("count") : 0;
                } catch (SQLException failure) {
                    throw new RuntimeException("读取 legacy 背包失败", failure);
                }
            });
        }

        @Override
        public void removeProject(TestDedicatedServerContext server, String projectId) {
            server.computeOnServer(instance -> {
                try {
                    SchematicDatabase database = legacyOwner(instance).database();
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

        @Override
        public boolean hasInterest(TestDedicatedServerContext server, String projectId, InterestKind kind) {
            return server.computeOnServer(instance -> {
                var views = legacyOwner(instance).views().views(projectId, kind);
                return views.size() == 1 && (views.get(0).mask() & kind.bit()) != 0;
            });
        }

        @Override
        public void afterProjectSwitches(ClientGameTestContext context, TestDedicatedServerContext server,
                String projectA, String projectB, int materialA) {
            runLegacyPickupSubscriptionScenario(context, server, projectA, projectB, materialA);
        }

        private static void runLegacyPickupSubscriptionScenario(ClientGameTestContext context,
                TestDedicatedServerContext server, String projectA, String projectB, int materialA) {
            int originalProtocol = context.computeOnClient(client ->
                    net.syncmaterial.syncmaterial.network.ClientProtocolState.getServerProtocolVersion());
            String originalMod = context.computeOnClient(client ->
                    net.syncmaterial.syncmaterial.network.ClientProtocolState.getServerModVersion());
            int[] warehouses = {0, 0};
            try {
                warehouses = server.computeOnServer(instance -> {
                    var player = instance.getPlayerList().getPlayerByName("Player0");
                    var manager = legacyOwner(instance).staging();
                    var base = player.blockPosition();
                    String world = net.syncmaterial.syncmaterial.compat.McCompat.dimensionId(player.level());
                    int first = manager.addWarehouse("Preview pickup A", world,
                            base.getX() + 4, base.getY(), base.getZ(),
                            base.getX() + 4, base.getY(), base.getZ());
                    int second = manager.addWarehouse("Preview pickup B", world,
                            base.getX() + 6, base.getY(), base.getZ(),
                            base.getX() + 6, base.getY(), base.getZ());
                    manager.addWarehouseReference(projectA, first);
                    manager.addWarehouseReference(projectB, second);
                    return new int[]{first, second};
                });
                final int first = warehouses[0];
                final int second = warehouses[1];
                context.runOnClient(client -> {
                    ProjectViewClient.current().ifPresent(view -> view.closeProject(true));
                    net.syncmaterial.syncmaterial.network.ClientProtocolState.onHandshakeResponse(
                            4, "legacy-pickup-preview", true);
                    var coordinator = ClientSessionManager.current().orElseThrow().projectCoordinator();
                    coordinator.presentMaterialList(projectA, "Legacy A",
                            List.of(new MaterialEntry(materialA, new ItemStack(Items.DIRT), 64)),
                            true, true, "Player0", List.of(), true);
                    ClientSessionManager.current().orElseThrow().pickup().clear();
                    coordinator.materialScreen().togglePickupMode();
                });
                require(context, () -> legacyWarehouseIds(server).equals(java.util.Set.of(first)),
                        "旧协议 A 初始取货订阅未建立");

                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.requestMaterialList(projectB), "旧协议 B 预览请求未发送"));
                require(context, () -> context.computeOnClient(client -> {
                    var preview = ClientSessionManager.current().orElseThrow()
                            .projectCoordinator().previewMaterialList();
                    return preview != null && projectB.equals(preview.getSchematicId())
                            && !preview.getMaterialsAll().isEmpty();
                }), "旧协议 B 预览未收到真实材料响应");
                context.runOnClient(client -> requireTrue(ClientSessionManager.current().orElseThrow()
                        .projectCoordinator().promotePreview(), "旧协议 B 提升未接受"));
                require(context, () -> legacyWarehouseIds(server).equals(java.util.Set.of(second)),
                        "旧协议提升后取货订阅未从 A 迁移到 B");

                context.runOnClient(client -> ClientSessionManager.current().orElseThrow()
                        .projectCoordinator().deleted(projectB));
                require(context, () -> legacyWarehouseIds(server).isEmpty(),
                        "旧协议删除活动项目后取货订阅未清空");
            } finally {
                final int first = warehouses[0];
                final int second = warehouses[1];
                server.computeOnServer(instance -> {
                    var manager = legacyOwner(instance).staging();
                    if (first > 0) manager.deleteWarehouse(first);
                    if (second > 0) manager.deleteWarehouse(second);
                    return null;
                });
                context.runOnClient(client -> net.syncmaterial.syncmaterial.network.ClientProtocolState
                        .onHandshakeResponse(originalProtocol, originalMod, true));
            }
        }

        private static java.util.Set<Integer> legacyWarehouseIds(TestDedicatedServerContext server) {
            return server.computeOnServer(instance -> {
                var owner = legacyOwner(instance);
                var player = instance.getPlayerList().getPlayerByName("Player0");
                return owner.subscriptions().warehouseIds(player);
            });
        }

        private static LegacyServerContext legacyOwner(MinecraftServer server) {
            LegacyServerContext owner = LegacyServerRegistry.get(server);
            if (owner == null || owner.server() != server || !owner.isOpen()) {
                throw new AssertionError("legacy 预览夹具必须绑定当前 server 的打开上下文");
            }
            return owner;
        }

        private static void requireTrue(boolean value, String message) {
            if (!value) throw new AssertionError(message);
        }

        private static void require(ClientGameTestContext context, BooleanSupplier condition, String message) {
            for (int elapsed = 0; elapsed < 240; elapsed += 5) {
                if (condition.getAsBoolean()) return;
                context.waitTicks(5);
            }
            throw new AssertionError(message);
        }
    }
}
