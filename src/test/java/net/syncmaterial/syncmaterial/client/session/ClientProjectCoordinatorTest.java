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
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.SyncMaterialList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

class ClientProjectCoordinatorTest {
    private final List<CustomPacketPayload> sent = new ArrayList<>();
    private MockedStatic<Minecraft> minecraft;
    private MockedStatic<fi.dy.masa.malilib.util.InfoUtils> info;
    private MockedConstruction<GuiMaterialList> screens;
    private ClientConnectionSession session;
    private ClientProjectCoordinator coordinator;

    @BeforeEach
    void setUp() {
        this.minecraft = mockStatic(Minecraft.class);
        this.minecraft.when(Minecraft::getInstance).thenReturn(mock(Minecraft.class));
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
        assertSame(model, this.session.materialList());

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
        this.coordinator.subscribeConfigurations(owner,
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
        this.coordinator.subscribeConfigurations(owner, open.scope(),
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
        var first = this.coordinator.subscribeConfigurations(owner, open.scope(),
                (action, areas) -> received.incrementAndGet(), false);
        var second = this.coordinator.subscribeConfigurations(owner, open.scope(),
                (action, areas) -> received.incrementAndGet(), false);
        assertSame(first, second);

        pushGlobalConfiguration(open, 1);
        pushGlobalConfiguration(open, 2);
        assertEquals(2, received.get(), "同一 owner/scope 不得随 initGui 累积重复回调");
        lease.close();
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
        var scope = net.syncmaterial.syncmaterial.core.ProjectViewScope.project(projectId);
        var token = this.session.projectView().viewToken(scope);
        var area = new net.syncmaterial.syncmaterial.core.AreaDefinition(1, projectId,
                net.syncmaterial.syncmaterial.core.AreaKind.STAGING_AREA, "area",
                "minecraft:overworld", new net.syncmaterial.syncmaterial.core.AreaBounds(
                        0, 64, 0, 2, 66, 2), sequence, 0);
        this.session.projectView().onPacket(this.session.connection(), this.session.token(),
                net.syncmaterial.syncmaterial.network.ProjectViewPackets.configuration(scope, 0,
                        token.viewId(), token.generation(), sequence,
                        net.syncmaterial.syncmaterial.core.ProjectViewAction.AREA_CONFIG, true, "",
                        new net.syncmaterial.syncmaterial.network.ProjectViewS2CPacket.AreaConfigData(
                                "LIST", List.of(area))));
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
        assertSame(active, this.session.materialList());
        assertNull(this.coordinator.materialScreen(), "预览屏替换可见界面，但不替换活动模型");
        assertEquals("other", this.coordinator.previewMaterialList().getSchematicId());
        org.junit.jupiter.api.Assertions.assertTrue(this.coordinator.previewScreen().isPreviewMode());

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

        this.coordinator.requestMaterialList("project");
        assertNotNull(this.coordinator.materialScreen());
        assertTrue((this.session.projectView().desiredMask()
                & net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit()) != 0,
                "回点活动项目必须恢复区域配置兴趣");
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
        assertSame(preview, this.session.materialList());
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
        this.coordinator.requestMaterialList("other");
        acceptOnlyOpen("other");
        SyncMaterialList preview = this.coordinator.previewMaterialList();

        this.coordinator.deleted("project");

        assertNull(this.coordinator.materialList());
        assertSame(preview, this.coordinator.previewMaterialList());
        assertTrue(this.session.projectView().previewStore().isPresent());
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
}
