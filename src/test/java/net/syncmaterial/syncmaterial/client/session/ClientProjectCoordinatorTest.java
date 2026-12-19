package net.syncmaterial.syncmaterial.client.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import fi.dy.masa.malilib.gui.GuiBase;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.syncmaterial.syncmaterial.TestGameBootstrap;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.SyncMaterialList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

class ClientProjectCoordinatorTest {
    private final List<CustomPacketPayload> sent = new ArrayList<>();
    private MockedStatic<Minecraft> minecraft;
    private Minecraft minecraftClient;
    private MockedStatic<fi.dy.masa.malilib.util.InfoUtils> info;
    private MockedConstruction<GuiMaterialList> screens;
    private ClientConnectionSession session;
    private ClientProjectCoordinator coordinator;

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        TestGameBootstrap.bindDataComponents();
    }

    @BeforeEach
    void setUp() {
        this.minecraft = mockStatic(Minecraft.class);
        this.minecraftClient = mock(Minecraft.class);
        this.minecraft.when(Minecraft::getInstance).thenReturn(this.minecraftClient);
        this.info = mockStatic(fi.dy.masa.malilib.util.InfoUtils.class);
        this.screens = mockConstruction(GuiMaterialList.class, (mock, context) -> {
            SyncMaterialList projection = (SyncMaterialList) context.arguments().getFirst();
            when(mock.getSchematicId()).thenAnswer(ignored -> projection.getSchematicId());
            when(mock.getMaterialList()).thenReturn(projection);
            when(mock.isPreviewMode()).thenReturn(context.arguments().size() >= 5
                    && Boolean.TRUE.equals(context.arguments().get(4)));
        });
        this.session = ClientSessionManager.join(new Object(), this.sent::add);
        this.coordinator = this.session.projectCoordinator();
    }

    @AfterEach
    void tearDown() {
        if (this.coordinator != null) this.coordinator.close();
        this.screens.close();
        this.info.close();
        this.minecraft.close();
        ClientSessionManager.resetForTesting();
    }

    @Test
    void reopenKeepsOneProjectionAndClosingDoesNotDiscardHudData() {
        this.coordinator.acceptLegacyMaterialList("project", "Project", List.of(),
                false, false, "", List.of(), true);
        SyncMaterialList model = this.coordinator.materialList();
        GuiMaterialList first = this.screens.constructed().getFirst();

        this.coordinator.closeMaterialScreen(first);
        verify(first).suspendBinding();
        assertNull(this.coordinator.materialScreen());
        assertSame(model, this.coordinator.materialList());

        this.coordinator.acceptLegacyMaterialList("project", "Project", List.of(),
                false, false, "", List.of(), true);
        assertSame(model, this.coordinator.materialList());
        assertEquals(2, this.screens.constructed().size(), "新界面应重新绑定同一模型");
        assertSame(model, this.screens.constructed().get(1).getMaterialList());
    }

    @Test
    void childSuspendsButDirectReplacementClosesTheScreenBinding() {
        this.coordinator.acceptLegacyMaterialList("project", "Project", List.of(),
                false, false, "", List.of(), true);
        GuiMaterialList first = this.screens.constructed().getFirst();
        GuiBase child = mock(GuiBase.class);
        when(child.getParent()).thenReturn(first);

        this.coordinator.materialScreenRemoved(first, child);
        assertSame(first, this.coordinator.materialScreen());
        this.coordinator.materialScreenShown(first);
        verify(first).resumeBinding();

        this.coordinator.materialScreenRemoved(first, mock(Screen.class));
        assertNull(this.coordinator.materialScreen());
        assertNotNull(this.coordinator.materialList());
    }

    @Test
    void directEditorSwitchRetiresTheOldHudWithoutTransferringGuiInterest() {
        this.coordinator.acceptLegacyMaterialList("project", "Project", List.of(),
                false, false, "", List.of(), true);
        this.session.handshake().response(5, "server", true);
        this.session.projectView().openEditor("other");
        var open = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.scope().projectId().equals("other")).findFirst().orElseThrow();
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.opened(open.scope(), open.requestId(),
                        open.viewId(), open.generation(), java.util.UUID.randomUUID()));

        assertNull(this.coordinator.materialList());
        assertNull(this.coordinator.materialScreen());
        assertEquals(1, this.screens.constructed().size());
        org.junit.jupiter.api.Assertions.assertFalse(
                net.syncmaterial.syncmaterial.client.InventoryWatcher.isWatching());
    }

    @Test
    void directEditorSwitchKeepsPickupStateAndWarehouseInterestAligned() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        this.session.projectView().setPickup("project", true);
        this.session.pickup().setActive(true);
        this.sent.clear();

        this.session.projectView().openEditor("other");
        var open = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.scope().projectId().equals("other")).findFirst().orElseThrow();
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.opened(open.scope(), open.requestId(),
                        open.viewId(), open.generation(), java.util.UUID.randomUUID()));

        assertNull(this.coordinator.materialList(), "direct editor switches still do not transfer the material GUI");
        assertTrue(this.session.pickup().isActive());
        assertTrue(this.sent.stream().anyMatch(packet ->
                packet instanceof net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket command
                        && command.scope().projectId().equals("other")
                        && command.action() == net.syncmaterial.syncmaterial.core.ProjectViewAction.SET_INTERESTS
                        && (command.interestMask() & net.syncmaterial.syncmaterial.core.InterestKind.WAREHOUSE_CONTENTS.bit()) != 0));
    }

    @Test
    void directEditorSwitchKeepsAreaConfigInterestAndConfigurationSubscription() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");

        this.session.projectView().openEditor("other");
        var open = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action()
                        == net.syncmaterial.syncmaterial.core.ProjectViewAction.OPEN
                        && packet.scope().projectId().equals("other"))
                .reduce((first, second) -> second).orElseThrow();
        assertEquals(net.syncmaterial.syncmaterial.client.ProjectInterestLeases.BASE_MASK
                        | net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit(),
                open.interestMask());
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.opened(open.scope(), open.requestId(),
                        open.viewId(), open.generation(), java.util.UUID.randomUUID()));

        assertNull(this.coordinator.materialList(), "直接编辑器切换仍不转移旧材料 GUI");
        assertEquals(net.syncmaterial.syncmaterial.client.ProjectInterestLeases.BASE_MASK
                        | net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit(),
                this.session.projectView().desiredMask());

        GuiBase owner = mock(GuiBase.class);
        var received = new java.util.concurrent.atomic.AtomicInteger();
        this.session.screenBindings().subscribeConfigurations(owner,
                net.syncmaterial.syncmaterial.core.ProjectViewScope.project("other"),
                (action, areas) -> received.incrementAndGet());
        pushAreaConfiguration("other", 1);

        assertEquals(1, received.get(), "新项目的首份 LIST 必须送达编辑器订阅");
        assertNotNull(this.session.rendering().projectAreas("other"));

        this.session.projectView().setEditor("other", false);
        assertEquals(net.syncmaterial.syncmaterial.client.ProjectInterestLeases.BASE_MASK,
                this.session.projectView().desiredMask(),
                "关闭编辑器后不得残留 AREA_CONFIG 租约");
    }

    @Test
    void legacyDirectReplacementMigratesBothLegacySubscriptions() {
        this.coordinator.acceptLegacyMaterialList("project", "Project", List.of(),
                false, false, "", List.of(), true);
        this.session.pickup().setActive(true);
        this.sent.clear();

        this.coordinator.presentMaterialList("other", "Other", List.of(),
                false, false, "", List.of(), true);

        assertTrue(this.session.pickup().isActive());
        assertEquals("other", this.coordinator.materialList().getSchematicId());
        assertTrue(this.sent.stream().anyMatch(packet ->
                packet instanceof net.syncmaterial.syncmaterial.network.MaterialListCloseC2SPacket close
                        && close.schematicId().equals("project")));
        assertTrue(this.sent.stream().anyMatch(packet ->
                packet instanceof net.syncmaterial.syncmaterial.network.WarehouseContainerRequestC2SPacket request
                        && request.schematicId().equals("project") && !request.subscribe()));
        assertTrue(this.sent.stream().anyMatch(packet ->
                packet instanceof net.syncmaterial.syncmaterial.network.WarehouseContainerRequestC2SPacket request
                        && request.schematicId().equals("other") && request.subscribe()));
    }

    @Test
    void modernLegacyReplacementDoesNotCreateLegacyPickupSubscription() {
        this.coordinator.acceptLegacyMaterialList("project", "Project", List.of(),
                false, false, "", List.of(), true);
        this.session.handshake().response(5, "server", true);
        this.session.pickup().setActive(true);
        this.sent.clear();

        this.coordinator.presentMaterialList("other", "Other", List.of(),
                false, false, "", List.of(), true);

        assertTrue(this.sent.stream().noneMatch(packet ->
                packet instanceof net.syncmaterial.syncmaterial.network.WarehouseContainerRequestC2SPacket request
                        && request.schematicId().equals("other") && request.subscribe()));
    }

    @Test
    void initialOpenPreservesCallerOwnedPickupState() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        this.session.pickup().setActive(true);

        acceptOnlyOpen("project");

        assertTrue(this.session.pickup().isActive());
        assertEquals("project", this.coordinator.materialList().getSchematicId());
    }

    @Test
    void projectStagingConfigurationControlsNoStagingFlag() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        SyncMaterialList model = this.coordinator.materialList();
        assertTrue(model.hasStagingAreas(), "配置到达前按已配置处理，避免误报未配置");

        pushProjectConfigurationAreas("project", 1, "LIST", List.of());
        assertFalse(model.hasStagingAreas(), "空备货区列表应关闭已配置标记");

        var warehouse = new net.syncmaterial.syncmaterial.core.AreaDefinition(9, null,
                net.syncmaterial.syncmaterial.core.AreaKind.WAREHOUSE, "wh",
                "minecraft:overworld", new net.syncmaterial.syncmaterial.core.AreaBounds(
                        0, 64, 0, 2, 66, 2), 1, 0);
        pushProjectConfigurationAreas("project", 2, "LIST", List.of(warehouse));
        assertFalse(model.hasStagingAreas(), "全局仓库不是项目备货区");

        pushAreaConfiguration("project", 3);
        assertTrue(model.hasStagingAreas(), "新的备货区配置应恢复已配置标记");
    }

    @Test
    void failedCandidateKeepsTheAcceptedProjectAndItsModel() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        var model = this.coordinator.materialList();
        var screen = this.coordinator.materialScreen();

        this.coordinator.requestMaterialList("other");
        var pending = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.scope().projectId().equals("other")).findFirst().orElseThrow();
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.error(pending.scope(), pending.requestId(),
                        pending.viewId(), pending.generation(), net.syncmaterial.syncmaterial.core.ProjectViewAction.OPEN,
                        "denied"));
        assertSame(model, this.coordinator.materialList());
        assertSame(screen, this.coordinator.materialScreen());
    }

    private void acceptOnlyOpen(String projectId) {
        var open = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.scope().projectId().equals(projectId)).findFirst().orElseThrow();
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.opened(open.scope(), open.requestId(),
                        open.viewId(), open.generation(), java.util.UUID.randomUUID()));
    }

    private void acceptLatestOpen(String projectId) {
        var open = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.scope().projectId().equals(projectId)
                        && packet.action() == net.syncmaterial.syncmaterial.core.ProjectViewAction.OPEN)
                .reduce((first, second) -> second).orElseThrow();
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.opened(open.scope(), open.requestId(),
                        open.viewId(), open.generation(), java.util.UUID.randomUUID()));
    }

    /** Delivers one complete authoritative progress snapshot so the model counts as loaded. */
    private void deliverProgress(String projectId, String name, long sequence) {
        var player = mock(net.minecraft.client.player.LocalPlayer.class);
        when(player.getUUID()).thenReturn(java.util.UUID.randomUUID());
        when(player.getName()).thenReturn(net.minecraft.network.chat.Component.literal("Viewer"));
        when(player.getInventory()).thenReturn(mock(net.minecraft.world.entity.player.Inventory.class));
        this.minecraftClient.player = player;
        var scope = net.syncmaterial.syncmaterial.core.ProjectViewScope.project(projectId);
        var open = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action()
                        == net.syncmaterial.syncmaterial.core.ProjectViewAction.OPEN
                        && packet.scope().equals(scope))
                .reduce((first, second) -> second).orElseThrow();
        var snapshot = new net.syncmaterial.syncmaterial.core.ProjectProgressSnapshot(
                projectId, name, 1, 1, sequence, true, true, false, List.of(), List.of());
        var snapshotId = java.util.UUID.randomUUID();
        for (var fragment : net.syncmaterial.syncmaterial.network.ProjectProgressFragmenter.encode(snapshot)) {
            this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                    net.syncmaterial.syncmaterial.network.ProjectViewPackets.progress(
                            scope, open.viewId(), open.generation(), snapshot, snapshotId, fragment));
        }
    }

    private static String activeProjectDeletedMessage(String title) {
        return fi.dy.masa.malilib.util.StringUtils.translate(
                "syncmaterial.gui.label.current_project", title) + " — "
                + fi.dy.masa.malilib.util.StringUtils.translate(
                        "syncmaterial.gui.error.warehouse_missing");
    }

    private static String previewUnavailableMessage() {
        return fi.dy.masa.malilib.util.StringUtils.translate(
                "syncmaterial.gui.result.preview_failed",
                fi.dy.masa.malilib.util.StringUtils.translate(
                        "syncmaterial.gui.result.project_missing"));
    }

    @Test
    void hiddenEditorReceivesConfigurationUntilItsIntentIsClosed() {
        this.session.handshake().response(5, "server", true);
        var lease = this.session.projectView().acquireGlobalWarehouse(
                net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit());
        var open = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .findFirst().orElseThrow();
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.opened(open.scope(), open.requestId(),
                        open.viewId(), open.generation(), java.util.UUID.randomUUID()));
        GuiBase owner = mock(GuiBase.class);
        var received = new java.util.concurrent.atomic.AtomicInteger();
        this.session.screenBindings().subscribeConfigurations(owner, open.scope(),
                (action, areas) -> received.incrementAndGet());
        GuiBase child = mock(GuiBase.class);
        when(child.getParent()).thenReturn(owner);
        this.coordinator.reconcileScreen(child);

        pushGlobalConfiguration(open, 1);
        assertEquals(1, received.get());
        pushGlobalConfiguration(open, 2);
        assertEquals(2, received.get());

        this.coordinator.reconcileScreen(mock(Screen.class));
        pushGlobalConfiguration(open, 3);
        assertEquals(2, received.get(), "真正退出后不得再保留编辑器回调");
        lease.close();
    }

    private void pushGlobalConfiguration(
            net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket open, long sequence) {
        var area = new net.syncmaterial.syncmaterial.core.AreaDefinition(1, null,
                net.syncmaterial.syncmaterial.core.AreaKind.WAREHOUSE, "warehouse",
                "minecraft:overworld", new net.syncmaterial.syncmaterial.core.AreaBounds(
                        0, 64, 0, 2, 66, 2), sequence, 0);
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.configuration(open.scope(), 0,
                        open.viewId(), open.generation(), sequence,
                        net.syncmaterial.syncmaterial.core.ProjectViewAction.AREA_CONFIG, true, "",
                        new net.syncmaterial.syncmaterial.network.ProjectViewS2CPacket.AreaConfigData(
                                "LIST_WAREHOUSES", List.of(area))));
    }

    @Test
    void repeatedScreenInitializationKeepsOneConfigurationSubscription() {
        this.session.handshake().response(5, "server", true);
        var lease = this.session.projectView().acquireGlobalWarehouse(
                net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit());
        var open = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .findFirst().orElseThrow();
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.opened(open.scope(), open.requestId(),
                        open.viewId(), open.generation(), java.util.UUID.randomUUID()));
        GuiBase owner = mock(GuiBase.class);
        var received = new java.util.concurrent.atomic.AtomicInteger();
        var first = this.session.screenBindings().subscribeConfigurations(owner, open.scope(),
                (action, areas) -> received.incrementAndGet(), false);
        var second = this.session.screenBindings().subscribeConfigurations(owner, open.scope(),
                (action, areas) -> received.incrementAndGet(), false);
        assertSame(first, second);

        pushGlobalConfiguration(open, 1);
        pushGlobalConfiguration(open, 2);
        assertEquals(2, received.get(), "同一 owner/scope 不得随 initGui 累积重复回调");
        lease.close();
    }

    @Test
    void configurationCallbacksMayCloseAndSubscribeDuringPublication() {
        this.session.handshake().response(5, "server", true);
        var lease = this.session.projectView().acquireGlobalWarehouse(
                net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit());
        var open = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .findFirst().orElseThrow();
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.opened(open.scope(), open.requestId(),
                        open.viewId(), open.generation(), java.util.UUID.randomUUID()));
        GuiBase firstOwner = mock(GuiBase.class);
        GuiBase secondOwner = mock(GuiBase.class);
        var firstCalls = new java.util.concurrent.atomic.AtomicInteger();
        var secondCalls = new java.util.concurrent.atomic.AtomicInteger();
        var first = new java.util.concurrent.atomic.AtomicReference<ClientScreenBindings.ConfigurationSubscription>();
        first.set(this.session.screenBindings().subscribeConfigurations(firstOwner, open.scope(), (action, areas) -> {
            firstCalls.incrementAndGet();
            first.get().close();
            this.session.screenBindings().subscribeConfigurations(secondOwner, open.scope(),
                    (nextAction, nextAreas) -> secondCalls.incrementAndGet(), false);
        }, false));

        pushGlobalConfiguration(open, 1);
        assertEquals(1, firstCalls.get());
        assertEquals(0, secondCalls.get(), "发布快照期间新增的订阅不得被同一轮重入调用");
        pushGlobalConfiguration(open, 2);
        assertEquals(1, firstCalls.get(), "回调内关闭必须立即停止后续快照投递");
        assertEquals(1, secondCalls.get());
        lease.close();
    }

    @Test
    void closingSubscriptionDuringFirstActionSkipsRemainingConfigurationsInSamePublication() {
        var scope = net.syncmaterial.syncmaterial.core.ProjectViewScope.project("project");
        List<net.syncmaterial.syncmaterial.core.AreaDefinition> areas = List.of();
        var store = mock(net.syncmaterial.syncmaterial.client.ClientProjectViewStore.class);
        when(store.scope()).thenReturn(scope);
        when(store.valid()).thenReturn(true);
        when(store.configuration("LIST")).thenReturn(java.util.Optional.of(areas));
        when(store.configuration("LIST_WAREHOUSE_REFS")).thenReturn(java.util.Optional.of(areas));
        when(store.configuration("LIST_WAREHOUSES")).thenReturn(java.util.Optional.of(areas));
        var received = new ArrayList<String>();
        var subscription = new java.util.concurrent.atomic.AtomicReference<
                ClientScreenBindings.ConfigurationSubscription>();
        subscription.set(this.session.screenBindings().subscribeConfigurations(mock(GuiBase.class), scope, (action, value) -> {
            received.add(action);
            subscription.get().close();
        }, false));

        this.session.screenBindings().publishConfigurations(store);

        assertEquals(List.of("LIST"), received,
                "LIST 内关闭后不得继续调用 LIST_WAREHOUSE_REFS/LIST_WAREHOUSES");
        this.session.screenBindings().publishConfigurations(store);
        assertEquals(List.of("LIST"), received, "已关闭订阅也不得参与后续发布快照");
    }

    @Test
    void subscribeAfterBindingsCloseReturnsDetachedSubscriptionWithoutReplay() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        pushProjectConfiguration("project", 1, "LIST");
        pushProjectConfiguration("project", 1, "LIST_WAREHOUSE_REFS");
        var store = this.session.projectView().projectStore().orElseThrow();
        assertTrue(store.valid());
        assertTrue(store.configuration("LIST").isPresent());
        this.session.screenBindings().close();
        var received = new ArrayList<String>();

        var subscription = this.session.screenBindings().subscribeConfigurations(mock(GuiBase.class), store.scope(),
                (action, areas) -> received.add(action));

        assertNotNull(subscription);
        assertTrue(received.isEmpty(), "关闭后的 subscribe 不得 replay 旧 store");
        this.session.screenBindings().publishConfigurations(store);
        assertTrue(received.isEmpty(), "关闭后的 subscribe 不得重新注册回调");
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> {
            subscription.close();
            subscription.close();
        }, "未注册订阅必须可幂等关闭");
    }

    @Test
    void selectorScopeFallbackAppliesOnlyWithoutAVisibleScreen() {
        this.session.handshake().response(5, "server", true);
        var lease = this.session.projectView().acquireGlobalWarehouse(
                net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit());
        var open = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .findFirst().orElseThrow();
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.opened(open.scope(), open.requestId(),
                        open.viewId(), open.generation(), java.util.UUID.randomUUID()));
        GuiBase owner = mock(GuiBase.class);
        var received = new java.util.concurrent.atomic.AtomicInteger();
        this.session.screenBindings().subscribeConfigurations(owner, open.scope(),
                (action, areas) -> received.incrementAndGet(), false);
        this.session.selector().start((boxName, pos1, pos2) -> { }, owner, null, null, null,
                net.syncmaterial.syncmaterial.client.gui.StagingAreaSelector.TargetType.WAREHOUSE, null, 1);

        this.coordinator.reconcileScreen(null);
        pushGlobalConfiguration(open, 1);
        assertEquals(1, received.get(), "无可见界面时按 active selector 的同 scope 保留订阅");

        this.coordinator.reconcileScreen(mock(Screen.class));
        pushGlobalConfiguration(open, 2);
        assertEquals(1, received.get(), "存在可见界面时不得退回 selector scope 或 returnScreen");
        this.session.selector().discard();
        lease.close();
    }

    @Test
    void warehouseLeaseSurvivesUnrelatedVisibleScreenThroughSelectionReturnPath() {
        GuiBase owner = mock(GuiBase.class);
        GuiBase selectionReturn = mock(GuiBase.class);
        when(selectionReturn.getParent()).thenReturn(owner);
        var lease = mock(net.syncmaterial.syncmaterial.client.ProjectViewClient.GlobalLease.class);
        when(lease.isHeld()).thenReturn(true);
        this.session.screenBindings().trackWarehouseLease(owner, lease);
        this.session.selector().start((boxName, pos1, pos2) -> { }, selectionReturn, null, null, null,
                net.syncmaterial.syncmaterial.client.gui.StagingAreaSelector.TargetType.WAREHOUSE, null, 1);

        this.coordinator.reconcileScreen(mock(Screen.class));

        verify(lease, org.mockito.Mockito.never()).close();
        this.session.selector().discard();
        this.coordinator.reconcileScreen(mock(Screen.class));
        verify(lease).close();
    }

    @Test
    void replacementLeaseIsInstalledBeforeThePreviousOneCloses() {
        GuiBase owner = mock(GuiBase.class);
        var first = mock(net.syncmaterial.syncmaterial.client.ProjectViewClient.GlobalLease.class);
        var replacement = mock(net.syncmaterial.syncmaterial.client.ProjectViewClient.GlobalLease.class);
        var reentrant = mock(net.syncmaterial.syncmaterial.client.ProjectViewClient.GlobalLease.class);
        when(replacement.isHeld()).thenReturn(true);
        when(reentrant.isHeld()).thenReturn(true);
        this.session.screenBindings().trackWarehouseLease(owner, first);
        org.mockito.Mockito.doAnswer(ignored -> {
            this.session.screenBindings().trackWarehouseLease(owner, reentrant);
            return null;
        }).when(first).close();

        this.session.screenBindings().trackWarehouseLease(owner, replacement);

        verify(replacement).close();
        verify(reentrant, org.mockito.Mockito.never()).close();
        this.coordinator.reconcileScreen(mock(Screen.class));
        verify(reentrant).close();
    }

    @Test
    void subscriptionReplaysOnlyConfigurationsFromItsValidScope() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        pushProjectConfiguration("project", 1, "LIST");
        pushProjectConfiguration("project", 1, "LIST_WAREHOUSE_REFS");
        var globalLease = this.session.projectView().acquireGlobalWarehouse(
                net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit());
        var globalOpen = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.scope().global()).findFirst().orElseThrow();
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.opened(globalOpen.scope(), globalOpen.requestId(),
                        globalOpen.viewId(), globalOpen.generation(), java.util.UUID.randomUUID()));
        pushGlobalConfiguration(globalOpen, 1);

        var projectActions = new ArrayList<String>();
        this.session.screenBindings().subscribeConfigurations(mock(GuiBase.class),
                net.syncmaterial.syncmaterial.core.ProjectViewScope.project("project"),
                (action, areas) -> projectActions.add(action));
        var globalActions = new ArrayList<String>();
        this.session.screenBindings().subscribeConfigurations(mock(GuiBase.class), globalOpen.scope(),
                (action, areas) -> globalActions.add(action));

        assertEquals(List.of("LIST", "LIST_WAREHOUSE_REFS"), projectActions);
        assertEquals(List.of("LIST_WAREHOUSES"), globalActions);
        globalLease.close();
    }

    @Test
    void onlyAcceptedViewCanReplaceWorldProjection() {
        this.session.handshake().response(5, "server", true);
        this.session.projectView().openEditor("project");
        acceptOnlyOpen("project");
        pushAreaConfiguration("project", 1);
        assertNotNull(this.session.rendering().projectAreas("project"));

        this.session.projectView().openEditor("candidate");
        pushAreaConfiguration("candidate", 1);
        assertNull(this.session.rendering().projectAreas("candidate"));
        assertNotNull(this.session.rendering().projectAreas("project"));
    }

    private void pushAreaConfiguration(String projectId, long sequence) {
        pushProjectConfiguration(projectId, sequence, "LIST");
    }

    private void pushProjectConfiguration(String projectId, long sequence, String configurationAction) {
        var area = new net.syncmaterial.syncmaterial.core.AreaDefinition(1, projectId,
                net.syncmaterial.syncmaterial.core.AreaKind.STAGING_AREA, "area",
                "minecraft:overworld", new net.syncmaterial.syncmaterial.core.AreaBounds(
                        0, 64, 0, 2, 66, 2), sequence, 0);
        pushProjectConfigurationAreas(projectId, sequence, configurationAction, List.of(area));
    }

    private void pushProjectConfigurationAreas(String projectId, long sequence,
            String configurationAction, List<net.syncmaterial.syncmaterial.core.AreaDefinition> areas) {
        var scope = net.syncmaterial.syncmaterial.core.ProjectViewScope.project(projectId);
        var token = this.session.projectView().viewToken(scope);
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.configuration(scope, 0,
                        token.viewId(), token.generation(), sequence,
                        net.syncmaterial.syncmaterial.core.ProjectViewAction.AREA_CONFIG, true, "",
                        new net.syncmaterial.syncmaterial.network.ProjectViewS2CPacket.AreaConfigData(
                                configurationAction, areas)));
    }

    @Test
    void dimensionChangeWithoutMaterialScreenAdvancesViewAndDropsOldProjection() {
        this.session.handshake().response(5, "server", true);
        this.session.projectView().openEditor("project");
        acceptOnlyOpen("project");
        var area = new net.syncmaterial.syncmaterial.core.AreaDefinition(1, "project",
                net.syncmaterial.syncmaterial.core.AreaKind.STAGING_AREA, "area",
                "minecraft:overworld", new net.syncmaterial.syncmaterial.core.AreaBounds(
                        0, 64, 0, 2, 66, 2), 1, 0);
        var renderer = net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer.getInstance();
        renderer.applyProjectConfiguration("project", List.of(area), 7,
                this.session.projectView().viewToken(net.syncmaterial.syncmaterial.core.ProjectViewScope.project("project")));
        renderer.updateWarehouseContainers("project", List.of(), "minecraft:overworld");
        renderer.setRenderEnabled("project", false);

        this.coordinator.dimensionChanged();

        assertNull(this.session.rendering().projectAreas("project"));
        assertNull(this.session.rendering().projectWarehouseContainers("project"));
        org.junit.jupiter.api.Assertions.assertFalse(renderer.isRenderEnabled("project"));
        assertNull(this.coordinator.materialScreen());
        org.junit.jupiter.api.Assertions.assertTrue(this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .anyMatch(packet -> packet.generation() > 1));
    }

    @Test
    void unavailableWarehouseRetiresOnlyThatProjectsHighlight() {
        this.session.handshake().response(5, "server", true);
        this.session.projectView().openEditor("project");
        acceptOnlyOpen("project");
        var scope = net.syncmaterial.syncmaterial.core.ProjectViewScope.project("project");
        var token = this.session.projectView().viewToken(scope);
        var observation = new net.syncmaterial.syncmaterial.core.ContainerObservation(
                new net.syncmaterial.syncmaterial.core.ContainerKey("minecraft:overworld", 1, 64, 1),
                java.util.Map.of("minecraft:stone", 16L), "");
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.warehouse(scope,
                        token.viewId(), token.generation(), 1, observation));
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.warehouseComplete(scope,
                        token.viewId(), token.generation(), 1));
        assertEquals(1, this.session.rendering().projectWarehouseContainers("project").entries().size());

        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.warehouseUnavailable(scope,
                        token.viewId(), token.generation(), 2));

        assertNull(this.session.rendering().projectWarehouseContainers("project"));
        assertEquals(1, this.session.projectView().projectStore().orElseThrow().warehouse().size(),
                "最近观测仍保留，只有当前高亮被撤销");
    }

    @Test
    void previewKeepsActiveProjectionAndClosingItOnlyClosesPreview() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        SyncMaterialList active = this.coordinator.materialList();

        this.coordinator.requestMaterialList("other");
        acceptOnlyOpen("other");

        assertSame(active, this.coordinator.materialList());
        assertNull(this.coordinator.materialScreen(), "预览屏替换可见界面，但不替换活动模型");
        assertEquals("other", this.coordinator.previewMaterialList().getSchematicId());
        org.junit.jupiter.api.Assertions.assertTrue(this.coordinator.previewScreen().isPreviewMode());

        this.sent.clear();
        this.coordinator.closePreview();

        assertSame(active, this.coordinator.materialList());
        assertNull(this.coordinator.previewMaterialList());
        assertTrue(this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .anyMatch(packet -> packet.action() == net.syncmaterial.syncmaterial.core.ProjectViewAction.CLOSE
                        && packet.scope().projectId().equals("other")));
        assertTrue(this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .noneMatch(packet -> packet.action() == net.syncmaterial.syncmaterial.core.ProjectViewAction.CLOSE
                        && packet.scope().projectId().equals("project")));
        assertNotNull(this.coordinator.materialScreen(),
                "关闭预览必须返回仍存活的活动材料页，而不是掉回世界");
        assertFalse(this.coordinator.materialScreen().isPreviewMode());
        assertSame(active, this.coordinator.materialScreen().getMaterialList());
        assertTrue((this.session.projectView().desiredMask()
                & net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit()) != 0,
                "返回活动材料页必须恢复区域配置兴趣");
        assertTrue(this.sent.stream().noneMatch(packet ->
                packet instanceof net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket command
                        && command.action() == net.syncmaterial.syncmaterial.core.ProjectViewAction.OPEN),
                "返回活动材料页不得重新 OPEN 项目视图");
    }

    @Test
    void promotionAdoptsPreviewAndRestoresInventoryAndPickupContext() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        this.coordinator.requestMaterialList("other");
        acceptOnlyOpen("other");
        SyncMaterialList preview = this.coordinator.previewMaterialList();
        this.session.pickup().setActive(true);
        this.session.projectView().setPickup("project", true);

        org.junit.jupiter.api.Assertions.assertTrue(this.coordinator.promoteToCurrentProject("other"));

        assertSame(preview, this.coordinator.materialList());
        assertNull(this.coordinator.previewMaterialList());
        assertEquals("other", this.session.inventory().currentSchematicId());
        org.junit.jupiter.api.Assertions.assertTrue(this.session.inventory().hasPeriodicReports());
        org.junit.jupiter.api.Assertions.assertTrue(this.session.pickup().isActive());
        assertTrue((this.session.projectView().desiredMask()
                & net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit()) != 0,
                "提升后必须恢复区域配置兴趣");
        assertTrue(this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .anyMatch(packet -> packet.action() == net.syncmaterial.syncmaterial.core.ProjectViewAction.CLOSE
                        && packet.scope().projectId().equals("project")));
    }

    @Test
    void explicitPinIntentSwitchesOnlyAfterItsOwnPreviewOpened() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        SyncMaterialList active = this.coordinator.materialList();

        org.junit.jupiter.api.Assertions.assertTrue(this.coordinator.promoteToCurrentProject("other"));
        assertSame(active, this.coordinator.materialList());
        acceptOnlyOpen("other");

        assertEquals("other", this.coordinator.materialList().getSchematicId());
        assertNull(this.coordinator.previewMaterialList());
    }

    @Test
    void ordinaryBrowseIntentCancelsPendingPinPromotion() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        SyncMaterialList active = this.coordinator.materialList();
        this.coordinator.promoteToCurrentProject("other");

        this.coordinator.requestMaterialList("other");
        acceptOnlyOpen("other");

        assertSame(active, this.coordinator.materialList());
        assertEquals("other", this.coordinator.previewMaterialList().getSchematicId());
    }

    @Test
    void choosingCurrentProjectCancelsPendingPinBeforeItsLateOpened() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        SyncMaterialList active = this.coordinator.materialList();
        this.coordinator.promoteToCurrentProject("other");

        org.junit.jupiter.api.Assertions.assertTrue(this.coordinator.promoteToCurrentProject("project"));
        acceptOnlyOpen("other");

        assertSame(active, this.coordinator.materialList());
        assertNull(this.coordinator.previewMaterialList());
        assertNotNull(this.coordinator.materialScreen());
        assertTrue((this.session.projectView().desiredMask()
                & net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit()) != 0);
    }

    @Test
    void pinPromotionRetriesAfterTheBlockingRefreshCompletes() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        this.coordinator.promoteToCurrentProject("other");
        this.session.projectView().refreshProject("project");

        acceptOnlyOpen("other");
        assertEquals("project", this.coordinator.materialList().getSchematicId());
        assertEquals("other", this.coordinator.previewMaterialList().getSchematicId());
        acceptLatestOpen("project");
        this.coordinator.reconcileScreen(this.coordinator.previewScreen());

        assertEquals("other", this.coordinator.materialList().getSchematicId());
        assertNull(this.coordinator.previewMaterialList());
    }

    @Test
    void legacyPreviewIsReadOnlyAndPromotionClosesOnlyThePreviousActiveProject() {
        this.coordinator.acceptLegacyMaterialList("project", "Project", List.of(),
                false, false, "", List.of(), true);
        SyncMaterialList active = this.coordinator.materialList();
        this.coordinator.requestMaterialList("other");
        this.coordinator.acceptLegacyMaterialList("other", "Other", List.of(),
                false, false, "", List.of(), true);

        assertSame(active, this.coordinator.materialList());
        assertEquals("other", this.coordinator.previewMaterialList().getSchematicId());
        assertTrue(this.sent.stream().noneMatch(packet ->
                packet instanceof net.syncmaterial.syncmaterial.network.MaterialListCloseC2SPacket));

        this.coordinator.closePreview();
        assertTrue(this.sent.stream().anyMatch(packet ->
                packet instanceof net.syncmaterial.syncmaterial.network.MaterialListCloseC2SPacket close
                        && close.schematicId().equals("other")));
        assertSame(active, this.coordinator.materialList());

        this.coordinator.requestMaterialList("other");
        this.coordinator.acceptLegacyMaterialList("other", "Other", List.of(),
                false, false, "", List.of(), true);
        this.session.pickup().setActive(true);
        org.junit.jupiter.api.Assertions.assertTrue(this.coordinator.promotePreview());
        assertEquals("other", this.coordinator.materialList().getSchematicId());
        assertEquals("other", this.session.inventory().currentSchematicId());
        assertTrue(this.sent.stream().anyMatch(packet ->
                packet instanceof net.syncmaterial.syncmaterial.network.MaterialListCloseC2SPacket close
                        && close.schematicId().equals("project")));
        assertTrue(this.sent.stream().anyMatch(packet ->
                packet instanceof net.syncmaterial.syncmaterial.network.WarehouseContainerRequestC2SPacket request
                        && request.schematicId().equals("project") && !request.subscribe()));
        assertTrue(this.sent.stream().anyMatch(packet ->
                packet instanceof net.syncmaterial.syncmaterial.network.WarehouseContainerRequestC2SPacket request
                        && request.schematicId().equals("other") && request.subscribe()));
    }

    @Test
    void deletingLegacyActiveProjectAlsoUnsubscribesPickup() {
        this.coordinator.acceptLegacyMaterialList("project", "Project", List.of(),
                false, false, "", List.of(), true);
        this.session.pickup().setActive(true);

        this.coordinator.deleted("project");

        assertTrue(this.sent.stream().anyMatch(packet ->
                packet instanceof net.syncmaterial.syncmaterial.network.WarehouseContainerRequestC2SPacket request
                        && request.schematicId().equals("project") && !request.subscribe()));
        this.info.verify(() -> fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.WARNING,
                activeProjectDeletedMessage("Project")));
    }

    @Test
    void lateLegacyActiveResponseDoesNotReplaceVisiblePreview() {
        this.coordinator.acceptLegacyMaterialList("project", "Project", List.of(),
                false, false, "", List.of(), true);
        SyncMaterialList active = this.coordinator.materialList();
        this.coordinator.requestMaterialList("other");
        this.coordinator.acceptLegacyMaterialList("other", "Other", List.of(),
                false, false, "", List.of(), true);
        GuiMaterialList preview = this.coordinator.previewScreen();

        this.coordinator.acceptLegacyMaterialList("project", "Project refreshed", List.of(),
                false, false, "", List.of(), true);

        assertSame(active, this.coordinator.materialList());
        assertSame(preview, this.coordinator.previewScreen());
        assertNull(this.coordinator.materialScreen());
        assertEquals("other", this.coordinator.previewMaterialList().getSchematicId());
    }

    @Test
    void deletingActiveProjectKeepsPreviewCandidate() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        deliverProgress("project", "Project", 1);
        this.coordinator.requestMaterialList("other");
        acceptOnlyOpen("other");
        deliverProgress("other", "Other", 2);
        SyncMaterialList preview = this.coordinator.previewMaterialList();

        this.coordinator.deleted("project");

        assertNull(this.coordinator.materialList());
        assertSame(preview, this.coordinator.previewMaterialList());
        assertTrue(preview.hasProjectProgress(), "活动项目删除不得清空预览的内容");
        assertTrue(this.session.projectView().previewStore().isPresent());
        this.info.verify(() -> fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.WARNING,
                activeProjectDeletedMessage("Project")));
    }

    @Test
    void deletingPreviewProjectExplainsItAndReturnsToActiveMaterialPage() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        deliverProgress("project", "Project", 1);
        SyncMaterialList active = this.coordinator.materialList();
        var activeScope = net.syncmaterial.syncmaterial.core.ProjectViewScope.project("project");
        var activeToken = this.session.projectView().viewToken(activeScope);
        this.coordinator.requestMaterialList("other");
        acceptOnlyOpen("other");
        deliverProgress("other", "Other", 2);
        assertNotNull(this.coordinator.previewMaterialList());
        var previewOpen = this.sent.stream()
                .filter(packet -> packet
                        instanceof net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket)
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action()
                        == net.syncmaterial.syncmaterial.core.ProjectViewAction.OPEN
                        && packet.scope().projectId().equals("other"))
                .reduce((first, second) -> second).orElseThrow();
        this.sent.clear();

        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.deleted(
                        net.syncmaterial.syncmaterial.core.ProjectViewScope.project("other"),
                        previewOpen.viewId(), previewOpen.generation()));

        assertNull(this.coordinator.previewMaterialList());
        assertNull(this.coordinator.previewScreen());
        assertTrue(this.session.projectView().previewStore().isEmpty(), "预览视图必须完成清理");
        assertNull(this.session.projectView().viewToken(
                net.syncmaterial.syncmaterial.core.ProjectViewScope.project("other")));
        assertSame(active, this.coordinator.materialList(), "预览项目删除不得转移活动项目");
        assertEquals("project", this.coordinator.materialList().getSchematicId());
        assertEquals(activeToken, this.session.projectView().viewToken(activeScope),
                "活动项目租约必须保持");
        GuiMaterialList restored = this.coordinator.materialScreen();
        assertNotNull(restored, "必须返回活动项目材料页");
        org.junit.jupiter.api.Assertions.assertFalse(restored.isPreviewMode());
        assertSame(active, restored.getMaterialList());
        this.info.verify(() -> fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.WARNING,
                fi.dy.masa.malilib.util.StringUtils.translate(
                        "syncmaterial.gui.result.preview_deleted_returned", "Other")));
        assertTrue(this.sent.stream()
                .filter(packet -> packet
                        instanceof net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket)
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .allMatch(packet -> packet.scope().projectId().equals("project")),
                "恢复活动材料页只能刷新活动项目自己的租约");
        assertTrue(this.sent.stream()
                .filter(packet -> packet
                        instanceof net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket)
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .noneMatch(packet -> packet.action()
                        == net.syncmaterial.syncmaterial.core.ProjectViewAction.OPEN),
                "删除预览项目不得顺手打开其他项目");
        assertTrue(this.sent.stream().noneMatch(packet -> packet
                instanceof net.syncmaterial.syncmaterial.network.MaterialStatsRequestC2SPacket));
    }

    @Test
    void directPreviewDeletionNotificationAlsoExplainsAndReturnsToActiveMaterialPage() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        deliverProgress("project", "Project", 1);
        SyncMaterialList active = this.coordinator.materialList();
        this.coordinator.requestMaterialList("other");
        acceptOnlyOpen("other");
        deliverProgress("other", "Other", 2);
        assertNotNull(this.coordinator.previewMaterialList());

        this.coordinator.deleted("other");

        assertNull(this.coordinator.previewMaterialList());
        assertNull(this.coordinator.previewScreen());
        assertTrue(this.session.projectView().previewStore().isEmpty(),
                "直接删除通知也必须清理本地预览视图");
        assertSame(active, this.coordinator.materialList());
        assertEquals("project", this.coordinator.materialScreen().getMaterialList().getSchematicId());
        this.info.verify(() -> fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.WARNING,
                fi.dy.masa.malilib.util.StringUtils.translate(
                        "syncmaterial.gui.result.preview_deleted_returned", "Other")));
    }

    @Test
    void deletingPreviewBeforeItsOpenAckReportsUnavailableAndReturnsToActiveMaterialPage() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        SyncMaterialList active = this.coordinator.materialList();
        this.coordinator.requestMaterialList("other");
        assertNull(this.coordinator.previewMaterialList(), "预览尚未确认");
        var pendingPreview = this.sent.stream()
                .filter(packet -> packet
                        instanceof net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket)
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action()
                        == net.syncmaterial.syncmaterial.core.ProjectViewAction.OPEN
                        && packet.scope().projectId().equals("other"))
                .reduce((first, second) -> second).orElseThrow();

        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.deleted(
                        net.syncmaterial.syncmaterial.core.ProjectViewScope.project("other"),
                        pendingPreview.viewId(), pendingPreview.generation()));

        assertNull(this.coordinator.previewMaterialList());
        assertNull(this.coordinator.previewScreen());
        assertSame(active, this.coordinator.materialList());
        assertEquals(active.getSchematicId(), this.coordinator.materialScreen().getMaterialList().getSchematicId());
        this.info.verify(() -> fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.ERROR,
                previewUnavailableMessage()));
    }

    @Test
    void closingPreviewFirstKeepsLaterDeletionSilentAndDoesNotReplaceActiveView() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        SyncMaterialList active = this.coordinator.materialList();
        this.coordinator.requestMaterialList("other");
        acceptOnlyOpen("other");
        this.coordinator.closePreview();
        assertNull(this.coordinator.previewMaterialList());
        GuiMaterialList restored = this.coordinator.materialScreen();
        assertNotNull(restored, "关闭预览已返回活动材料页");
        int constructed = this.screens.constructed().size();

        this.coordinator.deleted("other");

        assertSame(active, this.coordinator.materialList());
        assertSame(restored, this.coordinator.materialScreen(),
                "已关闭预览的迟到删除通知不得重开或替换活动材料页");
        assertEquals(constructed, this.screens.constructed().size());
        this.info.verifyNoInteractions();
    }

    @Test
    void deletingPreviewAfterItsActiveProjectWasDeletedOnlyExplainsTheDeletion() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        deliverProgress("project", "Project", 1);
        this.coordinator.requestMaterialList("other");
        acceptOnlyOpen("other");
        deliverProgress("other", "Other", 2);
        var previewOpen = this.sent.stream()
                .filter(packet -> packet
                        instanceof net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket)
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action()
                        == net.syncmaterial.syncmaterial.core.ProjectViewAction.OPEN
                        && packet.scope().projectId().equals("other"))
                .reduce((first, second) -> second).orElseThrow();
        this.coordinator.deleted("project");
        assertNull(this.coordinator.materialList());
        assertNotNull(this.coordinator.previewMaterialList(), "活动项目删除后仍保留预览候选");
        this.info.verify(() -> fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.WARNING,
                activeProjectDeletedMessage("Project")));

        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.deleted(
                        net.syncmaterial.syncmaterial.core.ProjectViewScope.project("other"),
                        previewOpen.viewId(), previewOpen.generation()));

        assertNull(this.coordinator.previewMaterialList());
        assertNull(this.coordinator.materialScreen(), "没有存活的活动材料页时不得凭空打开界面");
        this.info.verify(() -> fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.WARNING,
                fi.dy.masa.malilib.util.StringUtils.translate(
                        "syncmaterial.gui.result.preview_deleted", "Other")));
    }

    @Test
    void missingProjectOpenReportsMissingInsteadOfDeletion() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("missing");
        var open = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action()
                        == net.syncmaterial.syncmaterial.core.ProjectViewAction.OPEN
                        && packet.scope().projectId().equals("missing"))
                .reduce((first, second) -> second).orElseThrow();
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.opened(open.scope(),
                        open.requestId(), open.viewId(), open.generation(), java.util.UUID.randomUUID()));
        assertNotNull(this.coordinator.materialList());
        assertNotNull(this.coordinator.materialScreen());

        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.deleted(open.scope(),
                        open.viewId(), open.generation()));

        assertNull(this.coordinator.materialList());
        assertNull(this.coordinator.materialScreen());
        this.info.verify(() -> fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.ERROR,
                fi.dy.masa.malilib.util.StringUtils.translate(
                        "syncmaterial.gui.result.project_missing")));
        this.info.verifyNoMoreInteractions();
    }

    @Test
    void missingPreviewDeletionReportsUnavailableInsteadOfDeletedAndReturnsToActivePage() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        deliverProgress("project", "Project", 1);
        SyncMaterialList active = this.coordinator.materialList();
        this.coordinator.requestMaterialList("other");
        acceptOnlyOpen("other");
        var previewOpen = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action()
                        == net.syncmaterial.syncmaterial.core.ProjectViewAction.OPEN
                        && packet.scope().projectId().equals("other"))
                .reduce((first, second) -> second).orElseThrow();

        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.deleted(previewOpen.scope(),
                        previewOpen.viewId(), previewOpen.generation()));

        assertNull(this.coordinator.previewMaterialList());
        assertNull(this.coordinator.previewScreen());
        assertSame(active, this.coordinator.materialList());
        assertNotNull(this.coordinator.materialScreen());
        assertFalse(this.coordinator.materialScreen().isPreviewMode());
        assertSame(active, this.coordinator.materialScreen().getMaterialList());
        this.info.verify(() -> fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.ERROR,
                previewUnavailableMessage()));
        this.info.verifyNoMoreInteractions();
    }

    @Test
    void deletingLoadedActiveProjectClosesMaterialPageAndWarns() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        deliverProgress("project", "Project", 1);
        var open = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action()
                        == net.syncmaterial.syncmaterial.core.ProjectViewAction.OPEN
                        && packet.scope().projectId().equals("project"))
                .reduce((first, second) -> second).orElseThrow();
        assertNotNull(this.coordinator.materialScreen());

        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.deleted(open.scope(),
                        open.viewId(), open.generation()));

        assertNull(this.coordinator.materialList());
        assertNull(this.coordinator.materialScreen());
        this.info.verify(() -> fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.WARNING,
                activeProjectDeletedMessage("Project")));
        this.info.verifyNoMoreInteractions();
    }

    @Test
    void rescanThroughVisibleMaterialPageShowsOneMessage() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        GuiMaterialList screen = this.coordinator.materialScreen();
        long rescan = this.session.projectView().rescan("project", 0);
        var command = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action() == net.syncmaterial.syncmaterial.core.ProjectViewAction.RESCAN)
                .reduce((first, second) -> second).orElseThrow();
        assertEquals(rescan, command.requestId());

        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.operation(command.scope(),
                        command.requestId(), command.viewId(), command.generation(),
                        net.syncmaterial.syncmaterial.core.ProjectViewAction.RESCAN, true, true, "区域扫描完成"));

        verify(screen).onRescanResponse(true, "区域扫描完成");
        this.info.verifyNoInteractions();
    }

    @Test
    void rescanWithoutVisibleMaterialPageShowsSingleActionbarMessage() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        this.coordinator.closeMaterialScreen(this.coordinator.materialScreen());
        this.session.projectView().rescan("project", 0);
        var command = this.sent.stream()
                .map(net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action() == net.syncmaterial.syncmaterial.core.ProjectViewAction.RESCAN)
                .reduce((first, second) -> second).orElseThrow();

        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.operation(command.scope(),
                        command.requestId(), command.viewId(), command.generation(),
                        net.syncmaterial.syncmaterial.core.ProjectViewAction.RESCAN, true, true, "区域扫描完成"));

        this.info.verify(() -> fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.SUCCESS, "区域扫描完成"));
        this.info.verifyNoMoreInteractions();
    }

    @Test
    void closedProjectionUsesItsOwnSenderAndCannotWriteToAReplacement() {
        this.coordinator.acceptLegacyMaterialList("project", "Project", List.of(),
                false, false, "", List.of(), true);
        SyncMaterialList model = this.coordinator.materialList();
        ClientConnectionSession old = this.session;
        ClientConnectionSession replacement = ClientSessionManager.join(new Object(), this.sent::add);
        assertSame(replacement, ClientSessionManager.current().orElseThrow());

        int beforeOldSend = this.sent.size();
        model.requestCollaborationStatus();
        org.junit.jupiter.api.Assertions.assertEquals(beforeOldSend, this.sent.size(),
                "a closed projection cannot send into the replacement connection");
    }

    @Test
    void unavailableWarehouseWithdrawsRenderingWithoutClearingLastMaterialObservation() {
        this.session.handshake().response(5, "server", true);
        this.coordinator.requestMaterialList("project");
        acceptOnlyOpen("project");
        SyncMaterialList model = this.coordinator.materialList();
        model.setMaterialEntries(List.of(new net.syncmaterial.syncmaterial.api.MaterialEntry(
                11, new ItemStack(Items.STONE), 64)));
        net.syncmaterial.syncmaterial.client.gui.MaterialListEntry entry =
                model.getMaterialsAll().getFirst();
        entry.setWarehouseCount(16L);

        var scope = net.syncmaterial.syncmaterial.core.ProjectViewScope.project("project");
        var token = this.session.projectView().viewToken(scope);
        var observation = new net.syncmaterial.syncmaterial.core.ContainerObservation(
                new net.syncmaterial.syncmaterial.core.ContainerKey("minecraft:overworld", 1, 64, 1),
                Map.of("minecraft:stone", 16L), "");
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.warehouse(scope,
                        token.viewId(), token.generation(), 1, observation));
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.warehouseComplete(scope,
                        token.viewId(), token.generation(), 1));
        assertNotNull(this.session.rendering().projectWarehouseContainers("project"),
                "fresh completion must install the rendered pickup highlight");

        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.warehouseUnavailable(scope,
                        token.viewId(), token.generation(), 2));

        assertNull(this.session.rendering().projectWarehouseContainers("project"),
                "unavailable must withdraw the rendered highlight");
        assertEquals(16L, entry.getWarehouseCount(),
                "the warehouse channel must not clear the material page last observation");
        assertEquals(1, this.session.projectView().projectStore().orElseThrow().warehouse().size(),
                "the last container observation must stay retained for the next fresh completion");

        var recovered = new net.syncmaterial.syncmaterial.core.ContainerObservation(
                new net.syncmaterial.syncmaterial.core.ContainerKey("minecraft:overworld", 1, 64, 1),
                Map.of("minecraft:stone", 32L), "");
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.warehouse(scope,
                        token.viewId(), token.generation(), 3, recovered));
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.warehouseComplete(scope,
                        token.viewId(), token.generation(), 3));
        assertEquals(32L, this.session.projectView().projectStore().orElseThrow()
                .warehouse().getFirst().counts().getOrDefault("minecraft:stone", 0L));
        assertEquals(16L, entry.getWarehouseCount(),
                "material page counts change only through typed progress, not the warehouse channel");
    }
}
