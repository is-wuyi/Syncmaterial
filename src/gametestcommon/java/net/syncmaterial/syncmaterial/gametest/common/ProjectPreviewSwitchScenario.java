package net.syncmaterial.syncmaterial.gametest.common;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.MaterialListEntry;
import net.syncmaterial.syncmaterial.client.gui.SyncMaterialList;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/** Real two-project proof that browsing is read-only and only explicit promotion moves inventory. */
public final class ProjectPreviewSwitchScenario {
    private ProjectPreviewSwitchScenario() {}

    /** 双后端共用真实 UI/网络合同，各自只提供服务器绑定的权威夹具。 */
    public interface Backend {
        int insertProject(TestDedicatedServerContext server, String projectId, String name);

        int persistedInventory(TestDedicatedServerContext server, String projectId, int materialId);

        void removeProject(TestDedicatedServerContext server, String projectId);

        boolean hasInterest(TestDedicatedServerContext server, String projectId, InterestKind kind);

        /** 后端可选的附加合同，默认没有额外步骤。 */
        default void afterProjectSwitches(ClientGameTestContext context,
                TestDedicatedServerContext server, String projectA, String projectB, int materialA) {
        }
    }

    public static void runScenario(ClientGameTestContext context, Backend backend) {
        String suffix = UUID.randomUUID().toString();
        String projectA = "preview-a-" + suffix;
        String projectB = "preview-b-" + suffix;
        try (var server = context.worldBuilder().createServer();
             var connection = server.connect()) {
            if (connection == null) throw new AssertionError("测试客户端连接未建立");
            try {
                context.waitTicks(20);
                int materialA = backend.insertProject(server, projectA, "Preview A");
                int materialB = backend.insertProject(server, projectB, "Preview B");
                context.waitFor(client -> ClientProtocolState.serverSupports(
                        ProtocolVersion.SCOPED_PROJECT_VIEWS));

                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.requestMaterialList(projectA), "A 项目打开请求未发送"));
                waitActiveProgress(context, projectA);
                SyncMaterialList activeA = activeList(context);
                claim(context, activeA, materialA);
                server.runCommand("give @a minecraft:dirt 6");
                waitInventory(context, backend, server, projectA, materialA, 6);
                waitAvailable(context, activeA, materialA, 6, "A 初始背包贡献");

                context.runOnClient(client -> requireTrue(
                        ClientSessionManager.current().orElseThrow().projectCoordinator()
                                .materialScreen().togglePickupMode(), "A 项目生产取货模式开启失败"));

                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.requestMaterialList(projectB), "B 预览请求未发送"));
                waitPreviewProgress(context, projectB);
                require(context, () -> context.computeOnClient(client ->
                        SyncMaterialClient.getActiveMaterialList() == activeA
                                && ClientSessionManager.current().orElseThrow().projectCoordinator()
                                .previewScreen().isPreviewMode()), "打开 B 预览后 A 不再是活动模型");
                SyncMaterialList previewB = previewList(context);
                String longA = "A 主仓库扩建与全服备货协作项目 · 当前活动名称需要截断";
                String longB = "B 下界合金升级与远古城市探索项目 · 只读预览名称需要截断";
                context.runOnClient(client -> {
                    activeA.setTitle(longA);
                    previewB.setTitle(longB);
                    ClientSessionManager.current().orElseThrow().projectCoordinator()
                            .previewScreen().initGui();
                });
                assertProjectIdentity(context, longA, longB);
                captureIdentityScreenshot(context);

                server.runCommand("clear @a minecraft:dirt");
                waitInventory(context, backend, server, projectA, materialA, 0);
                waitAvailable(context, activeA, materialA, 0, "预览期间 A 清空背包");
                waitAvailable(context, previewB, materialB, 0, "B 预览只读计数");
                server.runCommand("give @a minecraft:dirt 5");
                waitInventory(context, backend, server, projectA, materialA, 5);
                waitAvailable(context, activeA, materialA, 5, "预览期间 A 新背包贡献");

                // Real user close path: the material page close button/ESC calls closeGui(true).
                context.runOnClient(client -> {
                    var coordinator = ClientSessionManager.current().orElseThrow().projectCoordinator();
                    requireTrue(coordinator.previewScreen() != null, "预览界面未打开");
                    coordinator.previewScreen().closeGui(true);
                });
                require(context, () -> context.computeOnClient(client -> {
                    var coordinator = ClientSessionManager.current().orElseThrow().projectCoordinator();
                    GuiMaterialList screen = coordinator.materialScreen();
                    return coordinator.previewMaterialList() == null
                            && coordinator.previewScreen() == null
                            && SyncMaterialClient.getActiveMaterialList() == activeA
                            && screen != null
                            && !screen.isPreviewMode()
                            && screen.getMaterialList() == activeA
                            && ClientScreenAccess.currentScreen(client) == screen;
                }), "关闭预览未返回活动材料页，或活动模型/界面被替换");
                waitActiveConfiguration(context, projectA);
                waitForAreaInterest(context, backend, server, projectA);
                server.runCommand("give @a minecraft:dirt 1");
                waitInventory(context, backend, server, projectA, materialA, 6);
                waitAvailable(context, activeA, materialA, 6, "关闭预览后的 A 背包贡献");

                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.requestMaterialList(projectB), "第二次 B 预览请求未发送"));
                waitPreviewProgress(context, projectB);
                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.promoteToCurrentProject(projectB), "B 显式提升未接受"));
                waitActiveProgress(context, projectB);
                waitActiveConfiguration(context, projectB);
                waitForAreaInterest(context, backend, server, projectB);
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
                waitForWarehouseInterest(context, backend, server, projectB);

                SyncMaterialList activeB = activeList(context);
                claim(context, activeB, materialB);
                waitInventory(context, backend, server, projectB, materialB, 6);
                waitAvailable(context, activeB, materialB, 6, "提升后 B 接收当前背包");
                assertActiveIdentity(context, projectB);
                assertActiveRole(context, projectB, true);
                context.runOnClient(client -> ClientSessionManager.current().orElseThrow()
                        .projectCoordinator().materialScreen().toggleSelfClaim());
                assertActiveRole(context, projectB, false);

                server.runCommand("clear @a minecraft:dirt");
                waitInventory(context, backend, server, projectB, materialB, 0);
                waitAvailable(context, activeB, materialB, 0, "提升后 B 清空背包");
                int inactiveA = backend.persistedInventory(server, projectA, materialA);
                if (inactiveA != 6) {
                    throw new AssertionError("B 活跃后 A 的最后已知贡献被改写: " + inactiveA);
                }

                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.requestMaterialList(projectA), "切回 A 的预览请求未发送"));
                waitPreviewProgress(context, projectA);
                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.promoteToCurrentProject(projectA), "切回 A 的显式提升未接受"));
                waitActiveProgress(context, projectA);
                waitInventory(context, backend, server, projectA, materialA, 0);
                SyncMaterialList reactivatedA = activeList(context);
                waitAvailable(context, reactivatedA, materialA, 0, "空背包切回 A 必须补零");
                assertActiveRole(context, projectA, true);

                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.requestMaterialList(projectB), "再次切回 B 的预览请求未发送"));
                waitPreviewProgress(context, projectB);
                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.promoteToCurrentProject(projectB), "再次切回 B 的显式提升未接受"));
                waitActiveProgress(context, projectB);
                assertActiveRole(context, projectB, false);
                backend.afterProjectSwitches(context, server, projectA, projectB, materialA);

                // 预览项目真实删除：服务端生产入口删除后，客户端必须提示原因并回到活动材料页。
                context.runOnClient(client -> requireTrue(
                        SyncMaterialClient.requestMaterialList(projectA), "删除回归：A 预览请求未发送"));
                waitPreviewProgress(context, projectA);
                SyncMaterialList activeBeforeDeletion = activeList(context);
                if (activeBeforeDeletion == null
                        || !projectB.equals(activeBeforeDeletion.getSchematicId())) {
                    throw new AssertionError("删除回归：删除前活动模型不是 B");
                }
                require(context, () -> context.computeOnClient(client ->
                        ClientScreenAccess.currentScreen(client) == ClientSessionManager.current()
                                .orElseThrow().projectCoordinator().previewScreen()),
                        "删除回归：A 预览页未显示");
                String previewTitle = context.computeOnClient(client -> {
                    SyncMaterialList preview = ClientSessionManager.current().orElseThrow()
                            .projectCoordinator().previewMaterialList();
                    if (preview == null || !projectA.equals(preview.getSchematicId())) {
                        throw new AssertionError("删除回归：A 预览模型缺失");
                    }
                    return preview.getTitle();
                });
                if (previewTitle == null || previewTitle.isBlank()) {
                    throw new AssertionError("删除回归：A 预览标题缺失");
                }
                String expectedDeletionMessage = context.computeOnClient(client ->
                        fi.dy.masa.malilib.util.StringUtils.translate(
                                "syncmaterial.gui.result.preview_deleted_returned", previewTitle));
                long[] activeView = context.computeOnClient(client -> {
                    var token = ClientSessionManager.current().orElseThrow().projectView()
                            .viewToken(ProjectViewScope.project(projectB));
                    return token == null ? null : new long[]{token.viewId(), token.generation()};
                });
                if (activeView == null) throw new AssertionError("删除回归：活动项目 B 缺少视图租约");
                require(context, () -> context.computeOnClient(client -> {
                    var session = ClientSessionManager.current().orElseThrow();
                    return session.projectView().previewStore().isPresent()
                            && session.projectView().previewProjectId()
                            .filter(projectA::equals).isPresent();
                }), "删除回归：A 预览租约未建立");

                deleteProjectThroughRuntime(server, projectA);

                require(context, () -> context.computeOnClient(client -> {
                    var session = ClientSessionManager.current().orElseThrow();
                    var coordinator = session.projectCoordinator();
                    var materialScreen = coordinator.materialScreen();
                    return coordinator.previewMaterialList() == null
                            && coordinator.previewScreen() == null
                            && session.projectView().previewStore().isEmpty()
                            && session.projectView().previewProjectId().isEmpty()
                            && coordinator.materialList() != null
                            && projectB.equals(coordinator.materialList().getSchematicId())
                            && materialScreen != null && !materialScreen.isPreviewMode()
                            && projectB.equals(materialScreen.getSchematicId())
                            && ClientScreenAccess.currentScreen(client) == materialScreen
                            && hasGuiMessage(materialScreen, expectedDeletionMessage);
                }), "预览项目删除后未提示原因或未恢复活动材料页");
                require(context, () -> context.computeOnClient(client -> {
                    var token = ClientSessionManager.current().orElseThrow().projectView()
                            .viewToken(ProjectViewScope.project(projectB));
                    return token != null && token.viewId() == activeView[0]
                            && token.generation() == activeView[1];
                }), "预览项目删除后活动项目租约发生变化");
                if (activeList(context) != activeBeforeDeletion) {
                    throw new AssertionError("预览项目删除后活动材料模型被替换");
                }
                require(context, () -> server.computeOnServer(instance -> {
                    var runtime = ServerRuntimeRegistry.get(instance);
                    if (runtime == null || !runtime.isOpen()) return false;
                    var projectViews = runtime.views().views(projectB, InterestKind.MATERIALS);
                    return runtime.views().views(projectA, InterestKind.MATERIALS).isEmpty()
                            && projectViews.size() == 1
                            && projectViews.get(0).viewId() == activeView[0]
                            && projectViews.get(0).generation() == activeView[1]
                            && runtime.interests().projectCount() == 1;
                }), "预览项目删除后服务端残留预览兴趣或为无关项目打开了视图");
            } finally {
                context.runOnClient(client -> {
                    ProjectViewClient.current().ifPresent(view -> view.closeProject(true));
                    InventoryWatcher.clearContext();
                    ClientSessionManager.current().ifPresent(session -> session.pickup().clear());
                });
                backend.removeProject(server, projectA);
                backend.removeProject(server, projectB);
            }
        }
    }

    private static void claim(ClientGameTestContext context, SyncMaterialList list, int materialId) {
        MaterialListEntry entry = findEntry(list, materialId);
        context.runOnClient(client -> list.claimEntry(entry));
        require(context, () -> context.computeOnClient(client -> entry.isCurrentPlayerClaimed()),
                "材料认领未生效: " + materialId);
    }

    private static void assertProjectIdentity(ClientGameTestContext context,
            String activeName, String previewName) {
        require(context, () -> context.computeOnClient(client -> {
            var session = ClientSessionManager.current().orElseThrow();
            String hud = net.syncmaterial.syncmaterial.client.gui.MaterialListHudRenderer
                    .titleText(activeName, session.pickup().isActive());
            String previewTitle = session.projectCoordinator().previewScreen().getTitleString();
            return hud.contains(activeName) && !hud.contains(previewName)
                    && previewTitle.contains(previewName)
                    && previewTitle.contains(fi.dy.masa.malilib.util.StringUtils.translate(
                    "syncmaterial.gui.label.preview"))
                    && net.syncmaterial.syncmaterial.client.SyncmaticaProjectState
                    .isCurrentProject(session.projectCoordinator().materialList().getSchematicId());
        }), "HUD、预览页或Syncmatica的项目身份不一致");
    }

    private static void assertActiveIdentity(ClientGameTestContext context, String projectId) {
        require(context, () -> context.computeOnClient(client -> {
            var session = ClientSessionManager.current().orElseThrow();
            String title = session.projectCoordinator().materialList().getTitle();
            return title != null && projectId.equals(session.projectCoordinator().materialList().getSchematicId())
                    && net.syncmaterial.syncmaterial.client.gui.MaterialListHudRenderer
                    .titleText(title, session.pickup().isActive()).contains(title)
                    && net.syncmaterial.syncmaterial.client.SyncmaticaProjectState
                    .isCurrentProject(projectId);
        }), "提升后的活动项目身份未切换: " + projectId);
    }

    private static void captureIdentityScreenshot(ClientGameTestContext context) {
        context.getInput().resizeWindow(854, 480);
        context.runOnClient(client -> {
            client.options.guiScale().set(2);
            //? if >=26.2 {
            client.resizeGui();
            //?} else {
            /*client.resizeDisplay();
            *///?}
        });
        context.waitTicks(3);
        Path path = context.takeScreenshot(TestScreenshotOptions.of("project-preview-identity")
                .disableCounterPrefix());
        long size = Files.isRegularFile(path) ? path.toFile().length() : -1;
        SyncMaterial.LOGGER.info("UI_SHOT project-preview-identity path={} bytes={}", path, size);
        if (size <= 0) throw new AssertionError("项目身份截图未生成");
    }

    private static void assertActiveRole(ClientGameTestContext context, String projectId,
            boolean allowSelfClaim) {
        require(context, () -> context.computeOnClient(client -> {
            SyncMaterialList list = SyncMaterialClient.getActiveMaterialList();
            return list != null && projectId.equals(list.getSchematicId())
                    && list.isOwner() && list.isAllowSelfClaim() == allowSelfClaim
                    && net.syncmaterial.syncmaterial.client.TeamManagementClient
                    .getTeamState(projectId) != null;
        }), "提升后的负责人或自行认领状态未恢复: " + projectId);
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

    private static void waitInventory(ClientGameTestContext context, Backend backend,
            TestDedicatedServerContext server, String projectId, int materialId, int expected) {
        require(context, () -> backend.persistedInventory(server, projectId, materialId) == expected,
                () -> projectId + " 服务端背包应为 " + expected + "，实际为 "
                        + backend.persistedInventory(server, projectId, materialId));
    }

    private static void waitForWarehouseInterest(ClientGameTestContext context, Backend backend,
            TestDedicatedServerContext server, String projectId) {
        waitForInterest(context, backend, server, projectId, InterestKind.WAREHOUSE_CONTENTS,
                "提升后服务端取货兴趣与本地状态不一致");
    }

    private static void waitForAreaInterest(ClientGameTestContext context, Backend backend,
            TestDedicatedServerContext server, String projectId) {
        waitForInterest(context, backend, server, projectId, InterestKind.AREA_CONFIG,
                "活动项目服务端区域配置兴趣未恢复");
    }

    private static void waitForInterest(ClientGameTestContext context, Backend backend,
            TestDedicatedServerContext server, String projectId, InterestKind kind, String message) {
        require(context, () -> backend.hasInterest(server, projectId, kind), message);
    }

    /** 服务端生产删除入口：runtime 会在下一 tick 广播 DELETED，而不是只删数据库行。 */
    private static void deleteProjectThroughRuntime(TestDedicatedServerContext server, String projectId) {
        server.computeOnServer(instance -> {
            var runtime = ServerRuntimeRegistry.get(instance);
            if (runtime == null || !runtime.isOpen()) {
                throw new AssertionError("删除回归缺少已打开的 Foundation runtime");
            }
            runtime.removeProject(projectId).join();
            return null;
        });
    }

    /** MaLiLib 界面提示没有读取接口；动态合同通过反射读取提示文本，避免只验证 mock。 */
    private static boolean hasGuiMessage(GuiMaterialList screen, String expected) {
        if (screen == null || expected == null || expected.isBlank()) return false;
        try {
            Field rendererField = fi.dy.masa.malilib.gui.GuiBase.class.getDeclaredField("messageRenderer");
            rendererField.setAccessible(true);
            Object renderer = rendererField.get(screen);
            Field messagesField = renderer.getClass().getDeclaredField("messages");
            messagesField.setAccessible(true);
            Object stored = messagesField.get(renderer);
            if (!(stored instanceof List<?> messages)) return false;
            String wanted = normalizeGuiText(expected);
            for (Object message : messages) {
                Field linesField = message.getClass().getDeclaredField("messageLines");
                linesField.setAccessible(true);
                Object lines = linesField.get(message);
                if (!(lines instanceof List<?> texts)) continue;
                StringBuilder joined = new StringBuilder();
                for (Object line : texts) joined.append(line);
                if (normalizeGuiText(joined.toString()).contains(wanted)) return true;
            }
            return false;
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("读取 MaLiLib 界面提示失败: " + error);
        }
    }

    private static String normalizeGuiText(String text) {
        return text.replaceAll("\\s+", "");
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
