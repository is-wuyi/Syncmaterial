package net.syncmaterial.syncmaterial.gametest.foundation;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.gui.button.ButtonBase;
import fi.dy.masa.malilib.gui.widgets.WidgetListEntryBase;
import fi.dy.masa.malilib.gui.wrappers.TextFieldWrapper;
import fi.dy.masa.malilib.util.StringUtils;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.MaterialListEntry;
import net.syncmaterial.syncmaterial.client.gui.SyncMaterialList;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.core.AreaDefinition;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

import static org.lwjgl.glfw.GLFW.GLFW_KEY_BACKSPACE;
import static org.lwjgl.glfw.GLFW.GLFW_KEY_END;

/**
 * WP10 客户端场景迁移共用的真实输入与权威数据读取工具。
 *
 * <p>所有写操作都走生产 GUI／输入管线；反射只用于定位可见控件或读取投影，不替代业务路径。</p>
 */
final class FoundationUiMigrationSupport {
    static final int DEFAULT_WAIT_STEPS = 240;
    static final int STEP_TICKS = 5;

    private FoundationUiMigrationSupport() {}

    record Point(double x, double y) {}

    static void await(ClientGameTestContext context, String phase, BooleanSupplier condition) {
        await(context, phase, condition, DEFAULT_WAIT_STEPS, () -> "");
    }

    static void await(ClientGameTestContext context, String phase, BooleanSupplier condition,
            Supplier<String> diagnostic) {
        await(context, phase, condition, DEFAULT_WAIT_STEPS, diagnostic);
    }

    static void await(ClientGameTestContext context, String phase, BooleanSupplier condition,
            int steps, Supplier<String> diagnostic) {
        for (int step = 0; step < steps; step++) {
            if (condition.getAsBoolean()) return;
            context.waitTicks(STEP_TICKS);
        }
        String detail = diagnostic == null ? "" : diagnostic.get();
        throw new AssertionError("等待超时: " + phase + (detail.isEmpty() ? "" : "；" + detail));
    }

    static boolean waitFor(ClientGameTestContext context, BooleanSupplier condition, int maxTicks) {
        for (int elapsed = 0; elapsed < maxTicks; elapsed += STEP_TICKS) {
            if (condition.getAsBoolean()) return true;
            context.waitTicks(STEP_TICKS);
        }
        return condition.getAsBoolean();
    }

    static <T extends Screen> T screen(ClientGameTestContext context, Class<T> type) {
        return context.computeOnClient(client -> type.cast(ClientScreenAccess.currentScreen(client)));
    }

    static <T extends Screen> T open(ClientGameTestContext context, Supplier<T> factory) {
        T opened = context.computeOnClient(client -> {
            T value = factory.get();
            ClientScreenAccess.showScreen(client, value);
            return value;
        });
        context.waitFor(client -> ClientScreenAccess.currentScreen(client) == opened);
        return opened;
    }

    /**
     * 并发测试运行隔离：为本次专用服务器申请一个空闲端口，避免与其他并发测试的默认 25565 冲突。
     * 连接地址由 Fabric 从实际 server.getPort() 读取，不依赖测试侧硬编码端口。
     */
    static java.util.Properties serverProperties() {
        java.util.Properties properties = new java.util.Properties();
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            properties.setProperty("server-port", Integer.toString(socket.getLocalPort()));
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException("无法为专用测试服务器分配空闲端口", failure);
        }
        return properties;
    }

    static void closeScreen(ClientGameTestContext context) {
        context.runOnClient(client -> ClientScreenAccess.showScreen(client, null));
    }

    static void closeMaterialList(ClientGameTestContext context) {
        context.runOnClient(client -> {
            if (ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui) {
                gui.closeGui(false);
            }
        });
        context.waitFor(client -> ClientScreenAccess.currentScreen(client) == null);
    }

    static void click(ClientGameTestContext context, Screen screen, Supplier<Point> target) {
        Point point = context.computeOnClient(client -> {
            if (ClientScreenAccess.currentScreen(client) != screen) {
                throw new AssertionError("目标界面不在前台");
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

    static void clickButton(ClientGameTestContext context, Screen screen, String labelKey) {
        click(context, screen, () -> buttonPoint(listField(screen, "buttons"),
                StringUtils.translate(labelKey)));
    }

    static void clickRow(ClientGameTestContext context, Screen screen, Supplier<Object> list,
            Predicate<Object> entry, String label) {
        click(context, screen, () -> {
            var row = rows(list.get()).stream().filter(widget -> entry.test(widget.getEntry())).findFirst()
                    .orElseThrow(() -> new AssertionError("找不到目标区域行: " + label));
            return buttonPoint(listField(row, "subWidgets"), label);
        });
    }

    private static Point buttonPoint(List<?> widgets, String label) {
        for (Object widget : widgets) {
            if (widget instanceof ButtonBase button && label.equals(fieldValue(button, "displayString"))) {
                return new Point(button.getX() + button.getWidth() / 2.0,
                        button.getY() + button.getHeight() / 2.0);
            }
        }
        throw new AssertionError("找不到生产按钮: " + label);
    }

    static void replaceText(ClientGameTestContext context, Screen screen, Supplier<EditBox> textField,
            String value) {
        int length = context.computeOnClient(client -> textField.get().getValue().length());
        click(context, screen, () -> {
            EditBox box = textField.get();
            return new Point(box.getX() + box.getWidth() / 2.0, box.getY() + box.getHeight() / 2.0);
        });
        context.getInput().pressKey(GLFW_KEY_END);
        for (int i = 0; i < length; i++) context.getInput().pressKey(GLFW_KEY_BACKSPACE);
        context.getInput().typeChars(value);
        context.waitFor(client -> textField.get().getValue().equals(value));
    }

    static EditBox textField(Screen screen, int index) {
        //? if >=26.2 {
        return ((TextFieldWrapper<?>) listField(screen, "textFields").get(index)).textField();
        //?} else {
        /*return ((TextFieldWrapper<?>) listField(screen, "textFields").get(index)).getTextField();
        *///?}
    }

    static int buttonCount(Screen screen) {
        return listField(screen, "buttons").size();
    }

    static Optional<List<AreaDefinition>> clientAreas(ClientGameTestContext context, String action) {
        return context.computeOnClient(client -> ProjectViewClient.current()
                .flatMap(ProjectViewClient::projectStore)
                .filter(store -> store.valid())
                .flatMap(store -> store.configuration(action)));
    }

    static List<AreaDefinition> serverAreas(TestDedicatedServerContext server, AreaKind kind) {
        return server.computeOnServer(instance -> ServerRuntimeRegistry.get(instance)
                .store().areaCatalog().join().areas().stream()
                .filter(area -> area.kind() == kind)
                .toList());
    }

    static List<AreaDefinition> projectAreas(TestDedicatedServerContext server, AreaKind kind,
            String projectId) {
        return serverAreas(server, kind).stream()
                .filter(area -> projectId.equals(area.projectId()))
                .toList();
    }

    static Optional<AreaDefinition> stagingNamed(TestDedicatedServerContext server, String projectId,
            String name) {
        return projectAreas(server, AreaKind.STAGING_AREA, projectId).stream()
                .filter(area -> name.equals(area.name()))
                .findFirst();
    }

    static StagingAreaRenderer.State.ProjectAreasSnapshot renderingAreas(ClientGameTestContext context,
            String projectId) {
        return context.computeOnClient(client -> ClientSessionManager.current()
                .map(session -> session.rendering().projectAreas(projectId)).orElse(null));
    }

    static MaterialListEntry findEntry(GuiMaterialList gui, String itemId) {
        for (MaterialListEntry entry : gui.getMaterialList().getMaterialsAll()) {
            if (entry.getStack().getItem().toString().equals(itemId)) return entry;
        }
        return null;
    }

    static MaterialListEntry findEntry(SyncMaterialList list, String itemId) {
        for (MaterialListEntry entry : list.getMaterialsAll()) {
            if (entry.getStack().getItem().toString().equals(itemId)) return entry;
        }
        return null;
    }

    static boolean projectViewMask(TestDedicatedServerContext server, String projectId, int expectedMask) {
        return server.computeOnServer(instance -> {
            var views = ServerRuntimeRegistry.get(instance).views().views(projectId, InterestKind.MATERIALS);
            return views.size() == 1 && views.getFirst().mask() == expectedMask;
        });
    }

    static boolean baseMask(TestDedicatedServerContext server, String projectId) {
        return projectViewMask(server, projectId,
                net.syncmaterial.syncmaterial.client.ProjectInterestLeases.BASE_MASK);
    }

    static boolean areaConfigInterest(TestDedicatedServerContext server, String projectId) {
        return server.computeOnServer(instance -> {
            ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
            var player = instance.getPlayerList().getPlayers().getFirst();
            long connection = runtime.connection(player.getUUID());
            return connection > 0L && runtime.views().hasAnyInterest(player.getUUID(), connection,
                    ProjectViewScope.project(projectId), InterestKind.AREA_CONFIG);
        });
    }

    static List<WidgetListEntryBase<?>> rows(Object list) {
        List<WidgetListEntryBase<?>> result = new java.util.ArrayList<>();
        for (Object widget : listField(list, "listWidgets")) {
            result.add((WidgetListEntryBase<?>) widget);
        }
        return result;
    }

    static Object fieldValue(Object target, String name) {
        try {
            return field(target.getClass(), name).get(target);
        } catch (IllegalAccessException failure) {
            throw new AssertionError("无法读取字段 " + name, failure);
        }
    }

    static List<?> listField(Object target, String name) {
        Object value = fieldValue(target, name);
        if (value instanceof List<?> list) return list;
        throw new AssertionError("字段不是列表: " + name);
    }

    private static Field field(Class<?> owner, String name) {
        for (Class<?> type = owner; type != null; type = type.getSuperclass()) {
            try {
                Field member = type.getDeclaredField(name);
                member.setAccessible(true);
                return member;
            } catch (NoSuchFieldException ignored) {
                // walk to the superclass
            }
        }
        throw new AssertionError("找不到字段: " + owner.getName() + "#" + name);
    }
}
