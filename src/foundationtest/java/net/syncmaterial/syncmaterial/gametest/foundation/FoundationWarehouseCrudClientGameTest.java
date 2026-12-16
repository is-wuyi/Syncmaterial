package net.syncmaterial.syncmaterial.gametest.foundation;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationWarehouseScenarios.*;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.core.BlockPos;
import net.syncmaterial.syncmaterial.client.ClientProjectViewStore;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.gui.GuiWarehouseEditor;
import net.syncmaterial.syncmaterial.client.gui.GuiWarehouseManager;
import net.syncmaterial.syncmaterial.client.gui.WarehouseEntry;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.core.AreaDefinition;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.network.StagingAreaConfigC2SPacket;
import fi.dy.masa.litematica.util.PositionUtils.Corner;
import fi.dy.masa.malilib.gui.GuiListBase;
import fi.dy.masa.malilib.gui.widgets.WidgetListBase;
import fi.dy.masa.malilib.util.position.PositionUtils.CoordinateType;

/**
 * 仓库 GUI CRUD 端到端测试（Foundation 真实后端迁移）。
 *
 * <p>原断言不减弱：GUI 创建（真实选区回调）→ 编辑器改名 → 坐标去抖（静默期内服务端
 * 不变、静默后生效）→ 协议 5 引用增删 → 旧协议引用包驱动协议 5 本项目权威快照 →
 * 旧协议删除仓库并级联引用。每一步同时断言生产 SQLite store 与客户端全局/项目视图。</p>
 *
 * <p>存储与投影全部来自 Foundation：区域行由生产 store 创建，仓库容器来自真实区域扫描，
 * 客户端列表来自协议 5 typed 配置；旧协议只作为必要兼容入口验证，不写旧库。</p>
 */
public final class FoundationWarehouseCrudClientGameTest implements FabricClientGameTest {
    private static final String WAREHOUSE_NAME = "Crud warehouse";
    private static final String RENAMED = "Crud warehouse renamed";

    @Override
    public void runTest(ClientGameTestContext ctx) {
        AtomicReference<ProjectViewClient.GlobalLease> globalLease = new AtomicReference<>();
        AtomicReference<GuiWarehouseManager> managerRef = new AtomicReference<>();
        try (var server = ctx.worldBuilder().createServer();
             var connection = server.connect()) {
            awaitHandshake(ctx);
            FoundationStoreFixture.Project project = seedProject(ctx, server, "warehouse-crud", 64);
            String projectId = project.id();

            ctx.runOnClient(client -> {
                ProjectViewClient view = ProjectViewClient.current()
                        .orElseThrow(() -> new AssertionError("仓库 CRUD 缺少项目视图会话"));
                globalLease.set(view.acquireGlobalWarehouse(InterestKind.AREA_CONFIG.bit()));
            });
            await(ctx, "global authoritative warehouse configuration",
                    () -> ctx.computeOnClient(client -> ProjectViewClient.current()
                            .flatMap(ProjectViewClient::globalStore)
                            .flatMap(store -> store.configuration("LIST_WAREHOUSES"))
                            .isPresent()));

            ctx.runOnClient(client -> {
                GuiWarehouseManager manager = new GuiWarehouseManager();
                managerRef.set(manager);
                ClientScreenAccess.showScreen(client, manager);
            });
            ctx.waitTicks(5);

            BlockPos base = server.computeOnServer(instance -> requirePlayer(instance).blockPosition());
            BlockPos pos1 = base.offset(-8, -2, -8);
            BlockPos pos2 = base.offset(0, 2, 0);
            ctx.runOnClient(client -> {
                GuiWarehouseManager manager = managerRef.get();
                manager.setPendingWarehouseNameForTest(WAREHOUSE_NAME);
                manager.onSelectionConfirmed(null, pos1, pos2);
            });
            await(ctx, "created warehouse appears in the GUI list with the new name",
                    () -> ctx.computeOnClient(client -> {
                        GuiWarehouseManager manager = managerRef.get();
                        return manager != null && manager.getWarehouses().size() == 1
                                && displayedWarehouses(manager).stream()
                                        .anyMatch(row -> WAREHOUSE_NAME.equals(row.name()));
                    }));
            WarehouseEntry created = ctx.computeOnClient(client -> managerRef.get().getWarehouses().get(0));
            int warehouseId = created.warehouseId();
            String world = created.world();
            Warehouse warehouse = new Warehouse(world, warehouseId, pos1, pos2);

            await(ctx, "created warehouse is a real store row",
                    () -> {
                        AreaDefinition area = area(server, warehouseId);
                        return area != null && WAREHOUSE_NAME.equals(area.name());
                    });
            await(ctx, "created warehouse is in the real global configuration",
                    () -> globalWarehouseListed(ctx, warehouseId));

            ctx.runOnClient(client -> ClientScreenAccess.showScreen(client,
                    new GuiWarehouseEditor(created, managerRef.get())));
            ctx.waitTicks(5);
            ctx.runOnClient(client -> {
                if (!(ClientScreenAccess.currentScreen(client) instanceof GuiWarehouseEditor editor)) {
                    throw new AssertionError("仓库编辑器未打开");
                }
                editor.renameForTest(RENAMED);
            });
            await(ctx, "rename reaches the real store row",
                    () -> {
                        AreaDefinition area = area(server, warehouseId);
                        return area != null && RENAMED.equals(area.name());
                    });
            await(ctx, "rename reaches the real global configuration",
                    () -> globalWarehouseNamed(ctx, warehouseId, RENAMED));

            int finalX = pos1.getX() + 10;
            ctx.runOnClient(client -> {
                if (!(ClientScreenAccess.currentScreen(client) instanceof GuiWarehouseEditor editor)) {
                    throw new AssertionError("仓库编辑器未打开");
                }
                editor.simulateCoordinateInputForTest(Corner.CORNER_1, CoordinateType.X, 20);
                editor.simulateCoordinateInputForTest(Corner.CORNER_1, CoordinateType.X, 30);
                editor.simulateCoordinateInputForTest(Corner.CORNER_1, CoordinateType.X, finalX);
            });
            ctx.waitTicks(5);
            int silentX = server.computeOnServer(instance -> {
                AreaDefinition area = runtime(instance).store().areaCatalog().join()
                        .findArea(warehouseId).orElse(null);
                return area == null ? Integer.MIN_VALUE : area.bounds().x1();
            });
            if (silentX != pos1.getX()) {
                throw new AssertionError("去抖静默期内服务端坐标不应变化，期望 "
                        + pos1.getX() + "，实际 " + silentX);
            }
            await(ctx, "debounced coordinate write reaches the real store row",
                    () -> {
                        AreaDefinition area = area(server, warehouseId);
                        return area != null && area.bounds().x1() == finalX;
                    });

            ctx.runOnClient(client -> ClientScreenAccess.showScreen(client, managerRef.get()));
            ctx.waitTicks(2);
            await(ctx, "returned GUI list displays the renamed warehouse row",
                    () -> ctx.computeOnClient(client -> {
                        GuiWarehouseManager manager = managerRef.get();
                        return ClientScreenAccess.currentScreen(client) == manager
                                && displayedWarehouses(manager).stream()
                                        .anyMatch(row -> row.warehouseId() == warehouseId
                                                && RENAMED.equals(row.name()));
                    }));

            openMaterialList(ctx, projectId);
            ctx.runOnClient(client -> ProjectViewClient.current().orElseThrow()
                    .openEditor(projectId));
            closeScreen(ctx);

            long addCommand = ctx.computeOnClient(client -> ProjectViewClient.current().orElseThrow()
                    .areaConfig(ProjectViewScope.project(projectId), warehouseId,
                            "ADD_WAREHOUSE_REF", Optional.empty()));
            if (addCommand <= 0) {
                throw new AssertionError("协议 5 添加仓库引用请求未被发送");
            }
            await(ctx, "protocol-5 reference reaches the real store",
                    () -> projectReferencesWarehouse(server, projectId, warehouseId));
            await(ctx, "protocol-5 reference reaches the renderer",
                    () -> ctx.computeOnClient(client -> StagingAreaRenderer.getInstance()
                            .isWarehouseReferenced(warehouseId)));

            long removeCommand = ctx.computeOnClient(client -> ProjectViewClient.current().orElseThrow()
                    .areaConfig(ProjectViewScope.project(projectId), warehouseId,
                            "REMOVE_WAREHOUSE_REF", Optional.empty()));
            if (removeCommand <= 0) {
                throw new AssertionError("协议 5 移除仓库引用请求未被发送");
            }
            await(ctx, "protocol-5 reference removal reaches the real store",
                    () -> !projectReferencesWarehouse(server, projectId, warehouseId));
            await(ctx, "protocol-5 reference removal reaches the renderer",
                    () -> ctx.computeOnClient(client -> !StagingAreaRenderer.getInstance()
                            .isWarehouseReferenced(warehouseId)));

            // ===== 旧协议引用包驱动协议 5 本项目权威快照 =====

            AreaDefinition edited = area(server, warehouseId);
            if (edited == null) throw new AssertionError("坐标编辑后仓库行丢失");
            BlockPos chest = interiorPoint(edited);
            placeChest(server, chest, List.of(stack(STONE_ITEM, 64)));

            openMaterialList(ctx, projectId);
            togglePickup(ctx, true);
            await(ctx, "project warehouse snapshot baseline before the old reference packet",
                    () -> ctx.computeOnClient(client -> {
                        ClientProjectViewStore store = ProjectViewClient.current()
                                .flatMap(ProjectViewClient::projectStore).orElse(null);
                        return store != null && store.valid() && store.hasWarehouseSnapshot()
                                && store.configuration("LIST_WAREHOUSE_REFS").isPresent()
                                && store.warehouse().isEmpty();
                    }));

            ctx.runOnClient(client -> ClientPlayNetworking.send(
                    new StagingAreaConfigC2SPacket(projectId, "ADD_WAREHOUSE_REF", warehouseId,
                            Optional.empty())));
            await(ctx, "old reference packet updates the real store",
                    () -> projectReferencesWarehouse(server, projectId, warehouseId));
            await(ctx, "old reference packet publishes protocol-5 refs to the project view",
                    () -> projectRefsOnClient(ctx, warehouseId));
            await(ctx, "old reference packet publishes the real scanned container",
                    () -> warehouseObservationOnClient(ctx, chest));

            ctx.runOnClient(client -> ClientPlayNetworking.send(
                    new StagingAreaConfigC2SPacket(projectId, "REMOVE_WAREHOUSE_REF", warehouseId,
                            Optional.empty())));
            await(ctx, "old reference removal updates the real store",
                    () -> !projectReferencesWarehouse(server, projectId, warehouseId));
            await(ctx, "old reference removal clears the protocol-5 refs and snapshot",
                    () -> !projectRefsOnClient(ctx, warehouseId) && warehouseEmptyOnClient(ctx));

            // ===== 旧协议删除仓库并级联引用 =====

            long readdCommand = ctx.computeOnClient(client -> ProjectViewClient.current().orElseThrow()
                    .areaConfig(ProjectViewScope.project(projectId), warehouseId,
                            "ADD_WAREHOUSE_REF", Optional.empty()));
            if (readdCommand <= 0) {
                throw new AssertionError("删除前重新添加引用未发出");
            }
            await(ctx, "reference re-add reaches the real store",
                    () -> projectReferencesWarehouse(server, projectId, warehouseId));
            await(ctx, "reference re-add reaches the project view",
                    () -> projectRefsOnClient(ctx, warehouseId));

            ctx.runOnClient(client -> ClientPlayNetworking.send(
                    new StagingAreaConfigC2SPacket("", "DELETE_WAREHOUSE", warehouseId,
                            Optional.empty())));
            await(ctx, "old delete packet removes the real warehouse row",
                    () -> area(server, warehouseId) == null);
            await(ctx, "old delete packet cascades project references",
                    () -> !anyProjectReferencesWarehouse(server, warehouseId));
            await(ctx, "old delete packet clears the global GUI configuration",
                    () -> !globalWarehouseListed(ctx, warehouseId));
            await(ctx, "old delete packet clears the project view references",
                    () -> !projectRefsOnClient(ctx, warehouseId));
            clearClientState(ctx);
            if (globalLease.get() != null) {
                ctx.runOnClient(client -> globalLease.get().close());
            }
            cleanup(server, project, warehouse);
        }
    }

    /** 读取仓库管理界面真实列表控件当前渲染的行，而不是只看数据库或配置数据。 */
    private static List<WarehouseEntry> displayedWarehouses(GuiWarehouseManager manager) {
        try {
            var getter = GuiListBase.class.getDeclaredMethod("getListWidget");
            getter.setAccessible(true);
            Object widget = getter.invoke(manager);
            if (widget == null) {
                return List.of();
            }
            @SuppressWarnings("unchecked")
            List<WarehouseEntry> rows = (List<WarehouseEntry>) ((WidgetListBase<?, ?>) widget)
                    .getCurrentEntries();
            return List.copyOf(rows);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("无法读取仓库列表显示行", failure);
        }
    }

    private static boolean globalWarehouseListed(ClientGameTestContext ctx, int warehouseId) {
        return ctx.computeOnClient(client -> ProjectViewClient.current()
                .flatMap(ProjectViewClient::globalStore)
                .flatMap(store -> store.configuration("LIST_WAREHOUSES"))
                .map(areas -> areas.stream().anyMatch(area -> area.id() == warehouseId))
                .orElse(false));
    }

    private static boolean globalWarehouseNamed(ClientGameTestContext ctx, int warehouseId, String name) {
        return ctx.computeOnClient(client -> ProjectViewClient.current()
                .flatMap(ProjectViewClient::globalStore)
                .flatMap(store -> store.configuration("LIST_WAREHOUSES"))
                .map(areas -> areas.stream().anyMatch(area -> area.id() == warehouseId
                        && name.equals(area.name())))
                .orElse(false));
    }

    private static boolean projectRefsOnClient(ClientGameTestContext ctx, int warehouseId) {
        return ctx.computeOnClient(client -> ProjectViewClient.current()
                .flatMap(ProjectViewClient::projectStore)
                .filter(ClientProjectViewStore::valid)
                .flatMap(store -> store.configuration("LIST_WAREHOUSE_REFS"))
                .map(areas -> areas.stream().anyMatch(area -> area.id() == warehouseId))
                .orElse(false));
    }

    private static boolean warehouseObservationOnClient(ClientGameTestContext ctx, BlockPos pos) {
        return ctx.computeOnClient(client -> ProjectViewClient.current()
                .flatMap(ProjectViewClient::projectStore)
                .filter(ClientProjectViewStore::valid)
                .filter(ClientProjectViewStore::hasWarehouseSnapshot)
                .map(store -> store.warehouse().stream().anyMatch(observation ->
                        observation.key().x() == pos.getX() && observation.key().y() == pos.getY()
                                && observation.key().z() == pos.getZ()
                                && observation.counts().containsKey(STONE)))
                .orElse(false));
    }

    private static boolean warehouseEmptyOnClient(ClientGameTestContext ctx) {
        return ctx.computeOnClient(client -> ProjectViewClient.current()
                .flatMap(ProjectViewClient::projectStore)
                .filter(ClientProjectViewStore::valid)
                .map(store -> !store.hasWarehouseSnapshot() || store.warehouse().isEmpty())
                .orElse(false));
    }
}