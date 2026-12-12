package net.syncmaterial.syncmaterial.gametest.client;

import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.core.BlockPos;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;

/**
 * Legacy 生产删除链的真实协议 5 证据。
 *
 * <p>删除只通过 {@code LegacySchematicIngest.remove} 提交，数据库提交和删除通知均由生产
 * 串行器及服务端队列完成。测试不调用任何客户端删除回调；目标视图消失的同时，无关项目
 * 预览和独立 global 仓库视图必须继续有效。</p>
 */
public final class LegacyProjectDeletionClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        String suffix = UUID.randomUUID().toString();
        String deletedProject = "legacy-delete-" + suffix;
        String preservedProject = "legacy-preserved-" + suffix;
        AtomicReference<ProjectViewClient.GlobalLease> globalLease = new AtomicReference<>();
        int[] globalWarehouse = {0};
        try (var server = context.worldBuilder().createServer();
             var connection = server.connect()) {
            if (connection == null) throw new AssertionError("legacy 删除测试客户端连接未建立");
            try {
                context.waitTicks(20);
                globalWarehouse[0] = prepare(server, deletedProject, preservedProject);
                context.waitFor(client -> ClientProtocolState.serverSupports(
                        ProtocolVersion.SCOPED_PROJECT_VIEWS));
                context.runOnClient(client -> {
                    ProjectViewClient view = ProjectViewClient.current()
                            .orElseThrow(() -> new AssertionError("legacy 删除测试缺少项目视图会话"));
                    globalLease.set(view.acquireGlobalWarehouse(InterestKind.AREA_CONFIG.bit()));
                    if (view.openProject(deletedProject, InterestKind.TEAM.bit()) <= 0) {
                        throw new AssertionError("待删项目 TEAM-only 视图未发送");
                    }
                });
                await(context, server, deletedProject, preservedProject, () -> server.computeOnServer(instance -> {
                    LegacyServerContext owner = LegacyServerRegistry.get(instance);
                    return teamView(owner, deletedProject)
                            && owner.views().views(deletedProject, InterestKind.MATERIALS).isEmpty()
                            && owner.subscriptions().materialSubscribers(deletedProject).size() == 1
                            && globalView(owner);
                }), "待删项目与 global 初始订阅");

                context.runOnClient(client -> {
                    // 生产入口同时登记 coordinator.previewRequested；直接 openPreview 会让
                    // previewOpened 早退，无法形成这份真实材料预览及其 legacy 订阅。
                    if (!SyncMaterialClient.requestMaterialList(preservedProject)) {
                        throw new AssertionError("无关项目生产材料预览请求未发送");
                    }
                });
                await(context, server, deletedProject, preservedProject, () -> server.computeOnServer(instance -> {
                    LegacyServerContext owner = LegacyServerRegistry.get(instance);
                    return teamView(owner, deletedProject) && teamView(owner, preservedProject)
                            && owner.subscriptions().materialSubscribers(preservedProject).size() == 1
                            && owner.interests().projectCount() == 2 && globalView(owner);
                }), "无关项目初始订阅");
                await(context, server, deletedProject, preservedProject, () -> context.computeOnClient(client -> validClientObservers(
                        deletedProject, preservedProject, globalWarehouse[0])), "客户端初始观察视图");

                // computeOnServer 只把生产删除提交到服务端线程并返回 future 本身；异步删除的
                // 完成由测试线程逐 tick 轮询，绝不在服务端线程 join，避免阻塞发布队列。
                CompletableFuture<Boolean> removal = server.computeOnServer(instance ->
                        LegacyServerRegistry.get(instance).ingest().remove(deletedProject));
                await(context, server, deletedProject, preservedProject,
                        removal::isDone, "生产删除 future 完成");
                if (!Boolean.TRUE.equals(removal.join())) {
                    throw new AssertionError("LegacySchematicIngest.remove 未提交真实删除");
                }

                await(context, server, deletedProject, preservedProject, () -> server.computeOnServer(instance -> {
                    LegacyServerContext owner = LegacyServerRegistry.get(instance);
                    return owner.views().interestedViews(ProjectViewScope.project(deletedProject)).isEmpty()
                            && owner.subscriptions().materialSubscribers(deletedProject).isEmpty()
                            && owner.subscriptions().pendingMaterialPlayers(deletedProject).isEmpty()
                            && !owner.subscriptions().hasWarehouseSubscription(
                                    instance.getPlayerList().getPlayers().get(0), deletedProject)
                            && teamView(owner, preservedProject)
                            && owner.subscriptions().materialSubscribers(preservedProject).size() == 1
                            && owner.interests().projectCount() == 1
                            && owner.interests().globalScopeCount() == 1 && globalView(owner);
                }), "目标订阅释放且无关服务端视图保留");
                await(context, server, deletedProject, preservedProject, () -> context.computeOnClient(client ->
                        ProjectViewClient.current().map(view -> view.projectStore().isEmpty()
                                && validPreviewAndGlobal(view, preservedProject, globalWarehouse[0]))
                                .orElse(false)), "真实 DELETED 通知使目标客户端视图失效");
                assertPersistentState(server, deletedProject, preservedProject, globalWarehouse[0]);
            } finally {
                context.runOnClient(client -> {
                    ProjectViewClient.GlobalLease lease = globalLease.getAndSet(null);
                    if (lease != null) lease.close();
                    ProjectViewClient.current().ifPresent(view -> view.closeProject(true));
                });
                cleanup(server, deletedProject, preservedProject, globalWarehouse[0]);
            }
        }
    }

    private static int prepare(TestDedicatedServerContext server, String deletedProject,
            String preservedProject) {
        return server.computeOnServer(instance -> {
            LegacyServerContext owner = LegacyServerRegistry.get(instance);
            if (owner == null) throw new AssertionError("legacy 删除测试上下文未初始化");
            var player = instance.getPlayerList().getPlayers().get(0);
            try {
                insertProject(owner, deletedProject, "Legacy deletion", "minecraft:dirt", 64,
                        player.getName().getString());
                insertProject(owner, preservedProject, "Preserved project", "minecraft:stone", 32,
                        player.getName().getString());
            } catch (SQLException failure) {
                throw new RuntimeException("创建 legacy 删除夹具失败", failure);
            }
            BlockPos pos = player.blockPosition().offset(4, 2, 4);
            int warehouse = owner.staging().addWarehouse("Deletion global warehouse", "minecraft:overworld",
                    pos.getX(), pos.getY(), pos.getZ(), pos.getX(), pos.getY(), pos.getZ());
            if (warehouse <= 0) throw new AssertionError("global 仓库夹具创建失败");
            return warehouse;
        });
    }

    private static void insertProject(LegacyServerContext owner, String projectId, String name,
            String itemId, long count, String uploader) throws SQLException {
        owner.database().executeUpdate(
                "INSERT INTO schematics (id, name, file_path, uploaded_by) VALUES (?, ?, ?, ?)",
                projectId, name, "/" + projectId + ".litematic", uploader);
        owner.database().executeUpdate(
                "INSERT INTO material_entries (schematic_id, item_id, count) VALUES (?, ?, ?)",
                projectId, itemId, count);
    }

    private static boolean validClientObservers(String deletedProject, String preservedProject,
            int globalWarehouse) {
        return ProjectViewClient.current().map(view -> view.projectStore()
                .filter(store -> store.valid() && store.scope() != null
                        && deletedProject.equals(store.scope().projectId())).isPresent()
                && validPreviewAndGlobal(view, preservedProject, globalWarehouse)).orElse(false);
    }

    private static boolean validPreviewAndGlobal(ProjectViewClient view, String preservedProject,
            int globalWarehouse) {
        boolean preview = view.previewStore().filter(store -> store.valid() && store.scope() != null
                && preservedProject.equals(store.scope().projectId())).isPresent();
        boolean global = view.globalStore().filter(store -> store.valid())
                .flatMap(store -> store.configuration("LIST_WAREHOUSES"))
                .filter(areas -> areas.stream().anyMatch(area -> area.id() == globalWarehouse
                        && area.isGlobalWarehouse())).isPresent();
        return preview && global;
    }

    private static boolean teamView(LegacyServerContext owner, String projectId) {
        var views = owner.views().views(projectId, InterestKind.TEAM);
        return views.size() == 1 && (views.get(0).mask() & InterestKind.TEAM.bit()) != 0;
    }

    private static boolean globalView(LegacyServerContext owner) {
        return owner.views().views(ProjectViewScope.globalWarehouse(), InterestKind.AREA_CONFIG).size() == 1;
    }

    private static void assertPersistentState(TestDedicatedServerContext server, String deletedProject,
            String preservedProject, int globalWarehouse) {
        server.computeOnServer(instance -> {
            LegacyServerContext owner = LegacyServerRegistry.get(instance);
            try {
                if (count(owner, "schematics", "id", deletedProject) != 0
                        || count(owner, "material_entries", "schematic_id", deletedProject) != 0) {
                    throw new AssertionError("目标项目或材料仍残留在 legacy SQLite");
                }
                if (count(owner, "schematics", "id", preservedProject) != 1
                        || count(owner, "material_entries", "schematic_id", preservedProject) != 1) {
                    throw new AssertionError("无关项目或材料被目标删除误删");
                }
                if (count(owner, "warehouses", "id", Integer.toString(globalWarehouse)) != 1) {
                    throw new AssertionError("无关 global 仓库被目标删除误删");
                }
            } catch (SQLException failure) {
                throw new RuntimeException("核对 legacy 删除后的 SQLite 状态失败", failure);
            }
            return null;
        });
    }

    private static long count(LegacyServerContext owner, String table, String column, String value)
            throws SQLException {
        // table/column 仅来自本类的固定调用，项目 ID 仍使用参数绑定。
        try (var rows = owner.database().executeQuery(
                "SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?", value)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static void cleanup(TestDedicatedServerContext server, String deletedProject,
            String preservedProject, int globalWarehouse) {
        server.computeOnServer(instance -> {
            LegacyServerContext owner = LegacyServerRegistry.get(instance);
            if (owner == null) return null;
            if (globalWarehouse > 0) owner.staging().deleteWarehouse(globalWarehouse);
            try {
                owner.database().deleteSchematicRecords(deletedProject);
                owner.database().deleteSchematicRecords(preservedProject);
            } catch (SQLException failure) {
                throw new RuntimeException("清理 legacy 删除夹具失败", failure);
            }
            return null;
        });
    }

    private static void await(ClientGameTestContext context, TestDedicatedServerContext server,
            String deletedProject, String preservedProject, BooleanSupplier condition, String phase) {
        for (int attempt = 0; attempt < 400; attempt++) {
            if (condition.getAsBoolean()) return;
            context.waitTicks(1);
        }
        String diagnostics = server.computeOnServer(instance -> {
            LegacyServerContext owner = LegacyServerRegistry.get(instance);
            if (owner == null) return "legacy context=<missing>";
            return "deletedTeamViews=" + owner.views().views(deletedProject, InterestKind.TEAM)
                    + ", preservedTeamViews=" + owner.views().views(preservedProject, InterestKind.TEAM)
                    + ", deletedMaterialSubscribers="
                    + owner.subscriptions().materialSubscribers(deletedProject).size()
                    + ", preservedMaterialSubscribers="
                    + owner.subscriptions().materialSubscribers(preservedProject).size()
                    + ", projectInterests=" + owner.interests().projectCount()
                    + ", globalInterests=" + owner.interests().globalScopeCount()
                    + ", totalInterests=" + owner.interests().interestCount()
                    + ", globalView=" + globalView(owner)
                    + ", globalViews=" + owner.views().views(
                            ProjectViewScope.globalWarehouse(), InterestKind.AREA_CONFIG);
        });
        throw new AssertionError("legacy 真实删除场景等待超时: " + phase + "; " + diagnostics);
    }
}
