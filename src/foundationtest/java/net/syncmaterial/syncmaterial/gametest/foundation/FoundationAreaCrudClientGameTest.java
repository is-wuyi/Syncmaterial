package net.syncmaterial.syncmaterial.gametest.foundation;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.gui.GuiListBase;
import fi.dy.masa.malilib.gui.GuiTextInput;
import fi.dy.masa.malilib.gui.GuiTextInputFeedback;
import fi.dy.masa.malilib.gui.button.ButtonBase;
import fi.dy.masa.malilib.gui.widgets.WidgetListEntryBase;
import fi.dy.masa.malilib.gui.wrappers.TextFieldWrapper;
import fi.dy.masa.malilib.util.FileUtils;
import fi.dy.masa.malilib.util.StringUtils;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.core.BlockPos;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.WarehouseVisibility;
import net.syncmaterial.syncmaterial.client.config.Configs;
import net.syncmaterial.syncmaterial.client.gui.GuiStagingAreaEditorNormal;
import net.syncmaterial.syncmaterial.client.gui.GuiStagingAreaEditorSubRegion;
import net.syncmaterial.syncmaterial.client.gui.GuiWarehouseEditor;
import net.syncmaterial.syncmaterial.client.gui.GuiWarehouseManager;
import net.syncmaterial.syncmaterial.client.gui.StagingAreaEntry;
import net.syncmaterial.syncmaterial.client.gui.StagingAreaSelector;
import net.syncmaterial.syncmaterial.client.gui.WarehouseEntry;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaDefinition;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.gametest.common.StagingAreaDimensionScenario;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.selection.AreaSelection;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

import static org.lwjgl.glfw.GLFW.GLFW_KEY_BACKSPACE;
import static org.lwjgl.glfw.GLFW.GLFW_KEY_END;
import static org.lwjgl.glfw.GLFW.GLFW_KEY_ENTER;
import static org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_SHIFT;

/** Production area editors and protocol 5 round trips, using actual buttons and text input. */
public final class FoundationAreaCrudClientGameTest implements FabricClientGameTest {
    private static final String WAREHOUSES = "LIST_WAREHOUSES";
    private static final String STAGING = "LIST";
    private static final String DELETE = "syncmaterial.gui.button.shift_delete";
    private static final String RENAME = "syncmaterial.gui.button.rename";

    @Override
    public void runTest(ClientGameTestContext context) {
        String project = "foundation-area-crud-" + System.nanoTime();
        try (var server = context.worldBuilder().createServer(); var connection = server.connect()) {
            Objects.requireNonNull(connection, "区域 CRUD 客户端连接未建立");
            context.waitFor(client -> ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS));
            try {
                warehouseCrud(context, server);
                stagingCrud(context, server, project);
            } finally {
                context.runOnClient(client -> {
                    StagingAreaSelector.getInstance().reset();
                    ClientScreenAccess.showScreen(client, null);
                });
            }
        }
    }

    private static void warehouseCrud(ClientGameTestContext context, TestDedicatedServerContext server) {
        GuiWarehouseManager manager = open(context, GuiWarehouseManager::new);
        await(context, "仓库管理器未收到全局清单", () -> clientAreas(context, WAREHOUSES).isPresent());
        clickButton(context, manager, "syncmaterial.gui.button.add_warehouse");
        context.waitForScreen(GuiTextInput.class);
        // MaLiLib deliberately ignores the first char for 100ms after opening a dialog.
        context.waitTicks(4);
        context.getInput().typeChars("Depot");
        context.getInput().pressKey(GLFW_KEY_ENTER);
        context.waitFor(client -> StagingAreaSelector.getInstance().isActive()
                && ClientScreenAccess.currentScreen(client) == null);
        context.runOnClient(client -> ClientScreenAccess.showScreen(client,
                new InventoryScreen(client.player)));
        context.waitForScreen(InventoryScreen.class);
        context.waitTicks(2);
        if (clientAreas(context, WAREHOUSES).isEmpty()) {
            throw new AssertionError("选区中打开背包不应释放仓库视图");
        }
        await(context, "选区中打开背包后服务端仓库视图被释放", () -> server.computeOnServer(instance ->
                ServerRuntimeRegistry.get(instance).views().viewCount() == 1));
        context.runOnClient(client -> ClientScreenAccess.showScreen(client, null));
        context.waitFor(client -> ClientScreenAccess.currentScreen(client) == null);
        context.waitTicks(2);
        if (!context.computeOnClient(client -> StagingAreaSelector.getInstance().isActive())
                || clientAreas(context, WAREHOUSES).isEmpty()) {
            throw new AssertionError("关闭背包后选区及其仓库返回视图必须继续有效");
        }
        BlockPos first = StagingAreaDimensionScenario.setCornerByRealClick(context, server, true);
        BlockPos second = StagingAreaDimensionScenario.setCornerByRealClick(context, server, false);
        context.getInput().pressKey(GLFW_KEY_ENTER);
        await(context, "仓库选区确认后未恢复管理器", () -> context.computeOnClient(client ->
                ClientScreenAccess.currentScreen(client) == manager));
        GuiWarehouseManager list = screen(context, GuiWarehouseManager.class);
        await(context, "选区确认后仓库列表未出现新行", () -> warehouseRow(context, list, "Depot").isPresent(),
                () -> "server=" + serverAreas(server) + ", manager=" + manager.getWarehouses()
                        + ", client=" + clientAreas(context, WAREHOUSES));
        WarehouseEntry row = warehouseRow(context, list, "Depot").orElseThrow();
        int id = row.warehouseId();
        AreaBounds initial = new AreaBounds(first.getX(), first.getY(), first.getZ(),
                second.getX(), second.getY(), second.getZ());
        assertArea(context, server, WAREHOUSES, id, "Depot", initial);

        Supplier<Object> widget = () -> warehouseList(list);
        Predicate<Object> rowId = entry -> entry instanceof WarehouseEntry warehouse && warehouse.warehouseId() == id;
        verifyWarehouseVisibilityPersistence(context, list, widget, rowId, id);
        clickRow(context, list, widget, rowId, GuiBase.TXT_AQUA + StringUtils.translate("syncmaterial.gui.button.edit"));
        context.waitForScreen(GuiWarehouseEditor.class);
        GuiWarehouseEditor editor = screen(context, GuiWarehouseEditor.class);
        replaceText(context, editor, () -> (EditBox) field(editor, "textFieldName"), "Stores");
        clickButton(context, editor, RENAME);
        assertArea(context, server, WAREHOUSES, id, "Stores", initial);
        int newX = initial.x1() - 2;
        replaceText(context, editor, () -> textField(editor, 1), Integer.toString(newX));
        assertArea(context, server, WAREHOUSES, id, "Stores", withFirstX(initial, newX));

        clickButton(context, editor, "gui.back");
        context.waitForScreen(GuiWarehouseManager.class);
        await(context, "仓库管理器恢复后未回显修改", () -> warehouseRow(context, list, "Stores")
                .filter(warehouse -> warehouse.warehouseId() == id && warehouse.x1() == newX).isPresent());
        String deleteLabel = GuiBase.TXT_RED + StringUtils.translate(DELETE);
        clickRow(context, list, widget, rowId, deleteLabel);
        context.waitTicks(5);
        if (serverAreas(server).stream().noneMatch(area -> area.id() == id)) {
            throw new AssertionError("未按 Shift 就删除了仓库");
        }
        shiftClickRow(context, list, widget, rowId, deleteLabel);
        assertDeleted(context, server, WAREHOUSES, id);
        await(context, "仓库列表未移除已删除行", () -> warehouseRow(context, list, "Stores").isEmpty());

        clickButton(context, list, "syncmaterial.gui.button.add_warehouse");
        context.waitForScreen(GuiTextInput.class);
        context.waitTicks(2);
        if (clientAreas(context, WAREHOUSES).isEmpty()) {
            throw new AssertionError("名称弹窗遮挡管理器时不应释放仓库视图");
        }
        context.runOnClient(client -> ClientScreenAccess.showScreen(client, null));
        await(context, "仓库弹窗被替换后客户端仍持有全局视图", () -> context.computeOnClient(client ->
                ProjectViewClient.current().orElseThrow().globalStore().isEmpty()));
        await(context, "仓库弹窗被替换后服务器仍持有全局视图", () -> server.computeOnServer(instance ->
                ServerRuntimeRegistry.get(instance).views().viewCount() == 0));
    }

    /** Real row-button input plus the production Configs JSON round trip on the created warehouse. */
    private static void verifyWarehouseVisibilityPersistence(ClientGameTestContext context,
                                                              GuiWarehouseManager list,
                                                              Supplier<Object> widget,
                                                              Predicate<Object> rowId, int warehouseId) {
        String serverKey = context.computeOnClient(client -> StagingAreaRenderer.getServerKey());
        String storedKey = WarehouseVisibility.warehouseKey(serverKey, warehouseId);
        context.runOnClient(client -> {
            if (Configs.isWarehouseHidden(serverKey, warehouseId)) {
                Configs.setWarehouseHidden(serverKey, warehouseId, false);
            }
        });
        try {
            clickRow(context, list, widget, rowId, warehouseVisibilityLabel(false));
            await(context, "隐藏按钮未写内存或配置 JSON", () -> context.computeOnClient(client ->
                    Configs.isWarehouseHidden(serverKey, warehouseId) && storedWarehouseKey(storedKey)));

            context.runOnClient(client -> {
                // Test-only memory reset deliberately does not save: this simulates a fresh
                // process before its first config read without replacing the production file.
                Configs.clearHiddenWarehouses();
                if (Configs.isWarehouseHidden(serverKey, warehouseId)) {
                    throw new AssertionError("内存篡改后仓库仍被隐藏");
                }
                if (!storedWarehouseKey(storedKey)) {
                    throw new AssertionError("内存篡改不应删除已落盘的 HiddenWarehouses 键");
                }
                Configs.loadFromFile();
                if (!Configs.isWarehouseHidden(serverKey, warehouseId)) {
                    throw new AssertionError("JSON 重载后未恢复仓库隐藏状态: " + storedKey);
                }
            });

            clickRow(context, list, widget, rowId, warehouseVisibilityLabel(true));
            await(context, "恢复显示按钮未更新内存或配置 JSON", () -> context.computeOnClient(client ->
                    !Configs.isWarehouseHidden(serverKey, warehouseId) && !storedWarehouseKey(storedKey)));
            SyncMaterial.LOGGER.info(
                    "UI_AREA_WAREHOUSE_VISIBILITY PASS warehouse={} evidence=real-click/write/tamper/reload-hidden/restore-visible lease=inventory-during-selection",
                    warehouseId);
        } finally {
            context.runOnClient(client -> {
                Configs.loadFromFile();
                Configs.setWarehouseHidden(serverKey, warehouseId, false);
            });
        }
    }

    private static String warehouseVisibilityLabel(boolean hidden) {
        return StringUtils.translate("syncmaterial.gui.button.warehouse_wireframe",
                StringUtils.translate(hidden ? "syncmaterial.gui.label.hide" : "syncmaterial.gui.label.show"));
    }

    private static boolean storedWarehouseKey(String expected) {
        var configFile = FileUtils.getConfigDirectoryAsPath().resolve(SyncMaterial.MOD_ID + ".json");
        if (!Files.isRegularFile(configFile)) return false;
        try {
            var root = com.google.gson.JsonParser.parseString(Files.readString(configFile)).getAsJsonObject();
            if (!root.has("HiddenWarehouses") || !root.get("HiddenWarehouses").isJsonArray()) return false;
            for (var element : root.getAsJsonArray("HiddenWarehouses")) {
                if (element.isJsonPrimitive() && expected.equals(element.getAsString())) return true;
            }
            return false;
        } catch (java.io.IOException failure) {
            throw new AssertionError("无法读取仓库隐藏配置 " + configFile, failure);
        }
    }

    private static void stagingCrud(ClientGameTestContext context, TestDedicatedServerContext server, String project) {
        AreaBounds initial = new AreaBounds(0, -60, 0, 4, -56, 4);
        List<Integer> ids = server.computeOnServer(instance -> {
            var runtime = ServerRuntimeRegistry.get(instance);
            var player = instance.getPlayerList().getPlayers().getFirst();
            var owner = new PlayerIdentity(player.getUUID(), player.getName().getString());
            runtime.store().ingest(new SchematicMetadata(project, "Foundation area CRUD",
                            java.nio.file.Path.of("area-crud.litematic"), "area-crud", owner),
                    List.of(new MaterialCount("minecraft:stone", 64)), runtime.interpretationId()).join();
            String world = McCompat.dimensionId(player.level());
            var sentinel = runtime.store().addArea(project, AreaKind.STAGING_AREA,
                    new AreaSpec("Keep", world, new AreaBounds(6, -60, 6, 8, -56, 8))).join();
            var target = runtime.store().addArea(project, AreaKind.STAGING_AREA,
                    new AreaSpec("Stock", world, initial)).join();
            return List.of(sentinel.id(), target.id());
        });
        int sentinel = ids.getFirst();
        int id = ids.getLast();

        GuiStagingAreaEditorNormal list = open(context, () -> new GuiStagingAreaEditorNormal(new AreaSelection(), null, project));
        assertArea(context, server, STAGING, id, "Stock", initial);
        await(context, "备货区列表未同步真实区域 ID", () -> context.computeOnClient(client ->
                Objects.equals(id, list.getAreaServerId("Stock")) && Objects.equals(sentinel, list.getAreaServerId("Keep"))));
        Supplier<Object> widget = () -> field(list, "stagingListWidget");
        clickRow(context, list, widget, stagingNamed("Stock"), StringUtils.translate(RENAME));
        context.waitForScreen(GuiTextInputFeedback.class);
        GuiTextInputFeedback dialog = screen(context, GuiTextInputFeedback.class);
        replaceText(context, dialog, () -> (EditBox) field(dialog, "textField"), "Supply");
        context.getInput().pressKey(GLFW_KEY_ENTER);
        context.waitForScreen(GuiStagingAreaEditorNormal.class);
        assertArea(context, server, STAGING, id, "Supply", initial);
        await(context, "备货区改名后列表未按原 ID 更新", () -> context.computeOnClient(client ->
                Objects.equals(id, list.getAreaServerId("Supply")) && list.getAreaServerId("Stock") == null));

        clickRow(context, list, widget, stagingNamed("Supply"), StringUtils.translate("syncmaterial.gui.button.configure"));
        context.waitForScreen(GuiStagingAreaEditorSubRegion.class);
        GuiStagingAreaEditorSubRegion editor = screen(context, GuiStagingAreaEditorSubRegion.class);
        replaceText(context, editor, () -> textField(editor, 1), "2");
        assertArea(context, server, STAGING, id, "Supply", withFirstX(initial, 2));
        clickButton(context, editor, "gui.back");
        context.waitForScreen(GuiStagingAreaEditorNormal.class);
        await(context, "返回备货区列表后未显示新坐标", () -> context.computeOnClient(client ->
                entries(widget.get()).stream().anyMatch(entry -> entry instanceof StagingAreaEntry area
                        && area.name().equals("Supply") && area.x1() == 2)));

        shiftClickRow(context, list, widget, stagingNamed("Supply"), GuiBase.TXT_RED + StringUtils.translate(DELETE));
        assertDeleted(context, server, STAGING, id);
        if (serverAreas(server).stream().noneMatch(area -> area.id() == sentinel && area.name().equals("Keep"))
                || !context.computeOnClient(client -> Objects.equals(sentinel, list.getAreaServerId("Keep"))
                        && list.getAreaServerId("Supply") == null)) {
            throw new AssertionError("删除备货区错用了行序号，或客户端列表未同步");
        }
    }

    private static void assertArea(ClientGameTestContext context, TestDedicatedServerContext server,
                                   String action, int id, String name, AreaBounds bounds) {
        Predicate<AreaDefinition> matches = area -> area.id() == id && area.name().equals(name)
                && area.bounds().equals(bounds);
        await(context, action + " 服务端未保存 " + name + " " + bounds,
                () -> serverAreas(server).stream().anyMatch(matches));
        await(context, action + " 客户端未收到 " + name + " " + bounds,
                () -> clientAreas(context, action).filter(areas -> areas.stream().anyMatch(matches)).isPresent());
    }

    private static void assertDeleted(ClientGameTestContext context, TestDedicatedServerContext server,
                                      String action, int id) {
        await(context, action + " 服务端仍保留已删除区域 " + id,
                () -> serverAreas(server).stream().noneMatch(area -> area.id() == id));
        await(context, action + " 客户端仍保留已删除区域 " + id, () -> clientAreas(context, action)
                .filter(areas -> areas.stream().noneMatch(area -> area.id() == id)).isPresent());
    }

    private static List<AreaDefinition> serverAreas(TestDedicatedServerContext server) {
        return server.computeOnServer(instance -> ServerRuntimeRegistry.get(instance).store().areaCatalog().join().areas());
    }

    private static Optional<List<AreaDefinition>> clientAreas(ClientGameTestContext context, String action) {
        return context.computeOnClient(client -> ProjectViewClient.current()
                .flatMap(view -> WAREHOUSES.equals(action) ? view.globalStore() : view.projectStore())
                .filter(store -> store.valid()).flatMap(store -> store.configuration(action)));
    }

    private static Optional<WarehouseEntry> warehouseRow(ClientGameTestContext context, GuiWarehouseManager manager,
                                                          String name) {
        return context.computeOnClient(client -> manager.getWarehouses().stream()
                .filter(warehouse -> warehouse.name().equals(name)).findFirst());
    }

    private static Predicate<Object> stagingNamed(String name) {
        return entry -> entry instanceof StagingAreaEntry area && area.name().equals(name);
    }

    private static AreaBounds withFirstX(AreaBounds bounds, int x) {
        return new AreaBounds(x, bounds.y1(), bounds.z1(), bounds.x2(), bounds.y2(), bounds.z2());
    }

    private static <T extends Screen> T open(ClientGameTestContext context, Supplier<T> screen) {
        T opened = context.computeOnClient(client -> {
            T value = screen.get();
            ClientScreenAccess.showScreen(client, value);
            return value;
        });
        context.waitFor(client -> ClientScreenAccess.currentScreen(client) == opened);
        return opened;
    }

    private static <T extends Screen> T screen(ClientGameTestContext context, Class<T> type) {
        return context.computeOnClient(client -> type.cast(ClientScreenAccess.currentScreen(client)));
    }

    private static void shiftClickRow(ClientGameTestContext context, Screen screen, Supplier<Object> list,
                                      Predicate<Object> entry, String label) {
        context.getInput().holdKey(GLFW_KEY_LEFT_SHIFT);
        try {
            clickRow(context, screen, list, entry, label);
        } finally {
            context.getInput().releaseKey(GLFW_KEY_LEFT_SHIFT);
        }
    }

    private static void clickRow(ClientGameTestContext context, Screen screen, Supplier<Object> list,
                                 Predicate<Object> entry, String label) {
        click(context, screen, () -> {
            var row = rows(list.get()).stream().filter(widget -> entry.test(widget.getEntry())).findFirst()
                    .orElseThrow(() -> new AssertionError("找不到可见的目标区域行：" + label));
            return buttonPoint((List<?>) field(row, "subWidgets"), label);
        });
    }

    private static void clickButton(ClientGameTestContext context, Screen screen, String key) {
        click(context, screen, () -> buttonPoint((List<?>) field(screen, "buttons"), StringUtils.translate(key)));
    }

    private static Point buttonPoint(List<?> widgets, String label) {
        for (Object widget : widgets) {
            if (widget instanceof ButtonBase button && label.equals(field(button, "displayString"))) {
                return new Point(button.getX() + button.getWidth() / 2.0, button.getY() + button.getHeight() / 2.0);
            }
        }
        throw new AssertionError("找不到生产按钮：" + label);
    }

    private static void replaceText(ClientGameTestContext context, Screen screen, Supplier<EditBox> field,
                                    String value) {
        int length = context.computeOnClient(client -> field.get().getValue().length());
        click(context, screen, () -> {
            EditBox box = field.get();
            return new Point(box.getX() + box.getWidth() / 2.0, box.getY() + box.getHeight() / 2.0);
        });
        context.getInput().pressKey(GLFW_KEY_END);
        for (int i = 0; i < length; i++) context.getInput().pressKey(GLFW_KEY_BACKSPACE);
        context.getInput().typeChars(value);
        context.waitFor(client -> field.get().getValue().equals(value));
    }

    private static EditBox textField(Screen screen, int index) {
        //? if >=26.2 {
        return ((TextFieldWrapper<?>) ((List<?>) field(screen, "textFields")).get(index)).textField();
        //?} else {
        /*return ((TextFieldWrapper<?>) ((List<?>) field(screen, "textFields")).get(index)).getTextField();
        *///?}
    }

    private static void click(ClientGameTestContext context, Screen screen, Supplier<Point> target) {
        Point point = context.computeOnClient(client -> {
            if (ClientScreenAccess.currentScreen(client) != screen) {
                throw new AssertionError("目标区域界面不在前台");
            }
            Point gui = target.get();
            var window = client.getWindow();
            return new Point(gui.x() * window.getScreenWidth() / window.getGuiScaledWidth(),
                    gui.y() * window.getScreenHeight() / window.getGuiScaledHeight());
        });
        context.getInput().setCursorPos(point.x(), point.y());
        context.getInput().holdMouse(0);
        try {
            context.waitTicks(2);
        } finally {
            context.getInput().releaseMouse(0);
        }
    }

    private static Object warehouseList(GuiWarehouseManager manager) {
        try {
            var getter = GuiListBase.class.getDeclaredMethod("getListWidget");
            getter.setAccessible(true);
            return getter.invoke(manager);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("无法定位仓库列表控件", failure);
        }
    }

    private static List<WidgetListEntryBase<?>> rows(Object list) {
        return ((List<?>) field(list, "listWidgets")).stream()
                .<WidgetListEntryBase<?>>map(widget -> (WidgetListEntryBase<?>) widget).toList();
    }

    private static List<?> entries(Object list) {
        return rows(list).stream().map(WidgetListEntryBase::getEntry).toList();
    }

    /** Reflection only locates the visible controls; production handlers receive the actual input. */
    private static Object field(Object target, String name) {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field member = type.getDeclaredField(name);
                member.setAccessible(true);
                return member.get(target);
            } catch (NoSuchFieldException ignored) {
                // MaLiLib keeps shared layout fields on the parent widgets.
            } catch (IllegalAccessException failure) {
                throw new AssertionError("无法读取控件字段 " + name, failure);
            }
        }
        throw new AssertionError(target.getClass().getSimpleName() + " 缺少控件字段 " + name);
    }

    private static void await(ClientGameTestContext context, String failure, BooleanSupplier condition) {
        await(context, failure, condition, () -> context.computeOnClient(client ->
                ProjectViewClient.current().map(session -> {
                    var token = session.viewToken(net.syncmaterial.syncmaterial.core.ProjectViewScope.globalWarehouse());
                    return "globalView=" + token + ", accepted=" + session.isAcceptedView(token)
                            + ", store=" + session.globalStore().map(store -> store.lastError()).orElse("closed");
                }).orElse("session=closed")));
    }

    private static void await(ClientGameTestContext context, String failure, BooleanSupplier condition,
                              Supplier<String> diagnostic) {
        for (int elapsed = 0; elapsed < 240; elapsed += 5) {
            if (condition.getAsBoolean()) return;
            context.waitTicks(5);
        }
        throw new AssertionError(failure + "；" + diagnostic.get());
    }

    private record Point(double x, double y) {}
}
