package net.syncmaterial.syncmaterial.client.gui;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaDefinition;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.core.ProjectViewAction;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket;
import net.syncmaterial.syncmaterial.network.ProjectViewPackets;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.network.StagingAreaConfigC2SPacket;
import net.syncmaterial.syncmaterial.selection.AreaSelection;
import net.syncmaterial.syncmaterial.selection.Box;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import fi.dy.masa.litematica.util.PositionUtils.Corner;
import fi.dy.masa.malilib.util.position.PositionUtils.CoordinateType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

/** Parent/child editors must protect the same AreaSelection working copy. */
class AreaEditSessionTest {
    private static final ProjectViewScope PROJECT = ProjectViewScope.project("project");

    private final Object connection = new Object();
    private final List<CustomPacketPayload> sent = new ArrayList<>();
    private final AtomicLong requestIds = new AtomicLong(1);
    private ProjectViewClient session;
    private MockedStatic<ProjectViewClient> current;

    @BeforeEach
    void setUp() {
        net.syncmaterial.syncmaterial.client.session.ClientSessionManager.resetForTesting();
        net.syncmaterial.syncmaterial.client.session.ClientSessionManager.join(new Object());
        session = new ProjectViewClient(connection, 1, sent::add, requestIds::getAndIncrement, () -> true);
        current = mockStatic(ProjectViewClient.class);
        current.when(ProjectViewClient::current).thenReturn(Optional.of(session));
        ClientProtocolState.onHandshakeResponse(ProtocolVersion.CURRENT, "test", true);
        session.openProject("project", InterestKind.AREA_CONFIG.bit());
    }

    @AfterEach
    void tearDown() {
        EditorResponseRouter.clear();
        current.close();
        ClientProtocolState.reset();
        net.syncmaterial.syncmaterial.client.session.ClientSessionManager.resetForTesting();
    }

    @Test
    void childEditSurvivesParentReplayUntilItsOwnAck() {
        AreaSelection selection = selectionWithAreas();
        Box sharedBox = selection.getSubRegionBox("区域A");
        GuiStagingAreaEditorNormal parent = mock(GuiStagingAreaEditorNormal.class, CALLS_REAL_METHODS);
        setField(parent, "selection", selection);
        setField(parent, "schematicId", "project");
        setField(parent, "saveTracker", new EditorSaveTracker());
        setField(parent, "coordinateDebouncer", new UpdateDebouncer(10));
        setField(parent, "areaWorlds", new java.util.HashMap<String, String>());
        parent.editSession();
        GuiStagingAreaEditorSubRegion child = mock(GuiStagingAreaEditorSubRegion.class, CALLS_REAL_METHODS);
        setField(child, "selection", selection);
        setField(child, "box", sharedBox);
        setField(child, "schematicId", "project");
        setField(child, "saveTracker", new EditorSaveTracker());
        setField(child, "coordinateDebouncer", new UpdateDebouncer(10));
        child.editSession();
        doNothing().when(parent).initGui();

        child.updatePosition("40", Corner.CORNER_1, CoordinateType.X);
        child.scheduleCoordinateUpdate(Corner.CORNER_1);
        parent.applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 100), area(2, "区域B", 200)));

        assertEquals(40, sharedBox.getPos1().getX(), "父回放不得覆盖子编辑器尚未落定的共享 Box");
        assertEquals(200, selection.getSubRegionBox("区域B").getPos1().getX(),
                "未编辑的多区域目标仍须及时接受权威更新");
        assertSame(field(parent, "saveTracker"), field(child, "saveTracker"),
                "父子必须使用同一个 ACK/自动保存 tracker");

        UpdateDebouncer debouncer = (UpdateDebouncer) field(child, "coordinateDebouncer");
        EditorSaveTracker tracker = (EditorSaveTracker) field(child, "saveTracker");
        debouncer.flushNow();
        parent.applyProjectViewConfiguration("LIST", List.of(area(1, "区域A", 100), area(2, "区域B", 200)));
        assertEquals(40, sharedBox.getPos1().getX(), "SAVING 窗口同样受父级共享会话保护");

        tracker.complete(tracker.requestId(), true);
        parent.applyProjectViewConfiguration("LIST", List.of(area(1, "区域A", 500), area(2, "区域B", 200)));
        assertEquals(500, sharedBox.getPos1().getX(), "该目标自己的 ACK 落定后才释放并应用权威值");
    }

    @Test
    void multipleChildTargetsReleaseIndependently() {
        AreaSelection selection = selectionWithAreas();
        Box boxA = selection.getSubRegionBox("区域A");
        Box boxB = selection.getSubRegionBox("区域B");
        GuiStagingAreaEditorNormal parent = newParent(selection);
        GuiStagingAreaEditorSubRegion childA = newChild(selection, boxA);
        GuiStagingAreaEditorSubRegion childB = newChild(selection, boxB);
        AreaEditSession shared = parent.editSession();
        doNothing().when(parent).initGui();

        childA.updatePosition("40", Corner.CORNER_1, CoordinateType.X);
        childA.scheduleCoordinateUpdate(Corner.CORNER_1);
        childB.updatePosition("60", Corner.CORNER_1, CoordinateType.X);
        childB.scheduleCoordinateUpdate(Corner.CORNER_1);
        assertSame(childA.editSession(), childB.editSession());
        assertTrue(shared.protects(1));
        assertTrue(shared.protects(2));

        parent.applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 100), area(2, "区域B", 200)));
        assertEquals(40, boxA.getPos1().getX(), "多目标 pending 不得只保留最后一个区域");
        assertEquals(60, boxB.getPos1().getX());

        ((UpdateDebouncer) field(childA, "coordinateDebouncer")).flushNow();
        assertFalse(shared.protects(1), "被新版本取代的 A 载荷失效后只释放 A");
        assertTrue(shared.protects(2), "A 失效不得误清 B 的保护");
        parent.applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 100), area(2, "区域B", 200)));
        assertEquals(100, boxA.getPos1().getX());
        assertEquals(60, boxB.getPos1().getX());

        EditorSaveTracker tracker = shared.tracker();
        ((UpdateDebouncer) field(childB, "coordinateDebouncer")).flushNow();
        tracker.complete(tracker.requestId(), true);
        parent.applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 100), area(2, "区域B", 500)));
        assertEquals(500, boxB.getPos1().getX());
        assertFalse(shared.hasPendingTargets());
    }

    @Test
    void inflightTargetsApplyInAckOrder() {
        InflightWrites writes = inflightWrites();

        assertFalse(ack(writes.commandA()), "旧 A ACK 不得改变最新 B 的 tracker 状态");
        writes.parent().applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 100), area(2, "区域B", 200)));
        assertEquals(100, writes.boxA().getPos1().getX(), "A 的真实 ACK 只释放 A");
        assertEquals(60, writes.boxB().getPos1().getX(), "B 仍在途时必须继续保护");

        assertTrue(ack(writes.commandB()));
        writes.parent().applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 300), area(2, "区域B", 500)));
        assertEquals(300, writes.boxA().getPos1().getX());
        assertEquals(500, writes.boxB().getPos1().getX());
        assertFalse(writes.shared().hasPendingTargets());
    }

    @Test
    void inflightTargetsApplyOutOfAckOrder() {
        InflightWrites writes = inflightWrites();

        assertTrue(ack(writes.commandB()));
        writes.parent().applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 100), area(2, "区域B", 200)));
        assertEquals(40, writes.boxA().getPos1().getX(), "B 先 ACK 不得全局清空 A");
        assertEquals(200, writes.boxB().getPos1().getX());

        assertFalse(ack(writes.commandA()), "乱序旧 A ACK 仍保持最新 tracker 的 false 语义");
        writes.parent().applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 300), area(2, "区域B", 500)));
        assertEquals(300, writes.boxA().getPos1().getX(), "A 的迟到真实 ACK 也必须释放 A");
        assertEquals(500, writes.boxB().getPos1().getX());
        assertFalse(writes.shared().hasPendingTargets());
    }

    @Test
    void failedAndTimedOutInflightTargetsStayProtected() {
        InflightWrites writes = inflightWrites();

        assertFalse(EditorResponseRouter.complete(ProjectViewPackets.error(PROJECT,
                writes.commandA().requestId(), writes.commandA().viewId(), writes.commandA().generation(),
                ProjectViewAction.AREA_CONFIG, "failed")));
        assertTrue(EditorResponseRouter.timeout(writes.commandB().requestId()));
        writes.parent().applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 100), area(2, "区域B", 200)));

        assertEquals(40, writes.boxA().getPos1().getX(), "失败 ACK 不得按成功释放 A");
        assertEquals(60, writes.boxB().getPos1().getX(), "超时不得按成功释放 B");
        assertTrue(writes.shared().protects(1));
        assertTrue(writes.shared().protects(2));
    }

    @Test
    void failedTargetReleasesAfterOtherTargetSuccess() {
        InflightWrites writes = inflightWrites();
        assertFalse(EditorResponseRouter.complete(ProjectViewPackets.error(PROJECT,
                writes.commandA().requestId(), writes.commandA().viewId(), writes.commandA().generation(),
                ProjectViewAction.AREA_CONFIG, "failed")));
        assertTrue(writes.shared().protects(1), "最新失败尚未有后续成功时仍保护 A");

        assertTrue(ack(writes.commandB()));
        writes.parent().applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 100), area(2, "区域B", 200)));

        assertEquals(100, writes.boxA().getPos1().getX(), "B 成功后释放此前失败的 A");
        assertEquals(200, writes.boxB().getPos1().getX());
        assertFalse(writes.shared().hasPendingTargets());
    }

    @Test
    void timedOutNewerTargetReleasesAfterOlderTargetSuccess() {
        InflightWrites writes = inflightWrites();
        assertTrue(EditorResponseRouter.timeout(writes.commandB().requestId()));
        assertTrue(writes.shared().protects(2), "B 超时本身不得伪装成功");

        assertFalse(ack(writes.commandA()), "旧 A 成功不改变 B 的最新 tracker 状态");
        writes.parent().applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 100), area(2, "区域B", 200)));

        assertEquals(100, writes.boxA().getPos1().getX());
        assertEquals(200, writes.boxB().getPos1().getX(),
                "B 先超时、A 后成功时按事件顺序释放，不得比较 version 大小");
        assertFalse(writes.shared().hasPendingTargets());
    }

    @Test
    void addProtectsNewBoxFromStaleListUntilAck() throws Exception {
        AreaSelection selection = selectionWithAreas();
        GuiStagingAreaEditorNormal parent = newParent(selection);
        doNothing().when(parent).initGui();
        Box added = new Box(new BlockPos(30, 0, 0), new BlockPos(31, 1, 1), "新区域");
        selection.addSubRegionBox(added, true);
        invokeWrite(parent, "ADD", 0, Optional.of(AreaCoordinateEditor.toAreaData(
                added.getName(), added.getPos1(), added.getPos2())));
        assertTrue(parent.editSession().protects(0));

        parent.applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 100), area(2, "区域B", 200)));
        assertSame(added, selection.getSubRegionBox("新区域"),
                "ADD 未 ACK 时全局 pending 窗口必须阻止陈旧 LIST 删除新 Box");

        assertTrue(ack(commandForAction("ADD")));
        parent.applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 100), area(2, "区域B", 200), area(9, "新区域", 300)));
        assertEquals(300, added.getPos1().getX(), "ADD ACK 后权威坐标正常落定");
        assertEquals(9, selection.getServerId("新区域"));
        assertFalse(parent.editSession().hasPendingTargets());
    }

    @Test
    void widgetRenameSharesParentProtectionUntilAck() throws Exception {
        AreaSelection selection = selectionWithAreas();
        Box original = selection.getSubRegionBox("区域A");
        GuiStagingAreaEditorNormal parent = newParent(selection);
        doNothing().when(parent).initGui();
        StagingAreaEntry entry = new StagingAreaEntry(0, "区域A", 0, 0, 0, 1, 1, 1,
                "minecraft:overworld");

        Class<?> renamerType = Class.forName(
                "net.syncmaterial.syncmaterial.client.gui.widgets.WidgetStagingAreaEntry$AreaRenamer");
        var constructor = renamerType.getDeclaredConstructor(StagingAreaEntry.class, StagingAreaEditorGui.class);
        constructor.setAccessible(true);
        Object renamer = constructor.newInstance(entry, parent);
        var setString = renamerType.getDeclaredMethod("setString", String.class);
        setString.setAccessible(true);
        assertEquals(true, setString.invoke(renamer, "改名A"));
        assertTrue(parent.editSession().protects(1), "Widget RENAME 必须登记父会话 pending");

        parent.applyProjectViewConfiguration("LIST", List.of(
                area(1, "区域A", 100), area(2, "区域B", 200)));
        assertEquals(0, original.getPos1().getX(), "RENAME 在途时陈旧 LIST 不得覆盖共享 Box");

        assertTrue(ack(commandForAction("RENAME")));
        parent.applyProjectViewConfiguration("LIST", List.of(
                area(1, "改名A", 500), area(2, "区域B", 200)));
        assertNull(selection.getSubRegionBox("区域A"));
        assertEquals(500, selection.getSubRegionBox("改名A").getPos1().getX());
        assertFalse(parent.editSession().hasPendingTargets());
    }

    @Test
    void requestFailureDiscardsMatchingPendingVersion() {
        AreaSelection selection = selectionWithAreas();
        GuiStagingAreaEditorNormal parent = newParent(selection);
        GuiStagingAreaEditorSubRegion child = newChild(selection, selection.getSubRegionBox("区域A"));
        AreaEditSession shared = parent.editSession();
        current.when(ProjectViewClient::current).thenReturn(Optional.empty());

        child.sendCoordinateUpdate(Corner.CORNER_1);

        long version = shared.tracker().version();
        assertFalse(shared.isRegistered(1, version),
                "request<=0/target=null 时必须清掉本次匹配版本，不得残留 INFLIGHT");
        assertEquals(EditorSaveTracker.State.UNCONFIRMED, shared.tracker().state());
    }

    @Test
    void routerRegistrationFailureDiscardsOnlyFailedTarget() {
        AreaSelection selection = selectionWithAreas();
        GuiStagingAreaEditorNormal parent = newParent(selection);
        GuiStagingAreaEditorSubRegion childA = newChild(selection, selection.getSubRegionBox("区域A"));
        GuiStagingAreaEditorSubRegion childB = newChild(selection, selection.getSubRegionBox("区域B"));
        AreaEditSession shared = parent.editSession();
        childA.sendCoordinateUpdate(Corner.CORNER_1);
        long versionA = shared.tracker().version();
        ProjectViewCommandC2SPacket commandA = commandForArea(1);
        requestIds.set(commandA.requestId());

        childB.sendCoordinateUpdate(Corner.CORNER_1);

        long versionB = shared.tracker().version();
        assertFalse(shared.isRegistered(2, versionB), "router 注册重复失败必须丢弃 B");
        assertTrue(shared.isRegistered(1, versionA), "B 注册失败不得清掉仍在途的 A");
        assertEquals(EditorSaveTracker.State.UNCONFIRMED, shared.tracker().state());
        assertEquals(1, EditorResponseRouter.pendingCount(), "路由中只保留原 A 请求");
    }

    @Test
    void closingParentSessionReleasesAndUnregistersSharedState() {
        AreaSelection selection = selectionWithAreas();
        GuiStagingAreaEditorNormal parent = newParent(selection);
        GuiStagingAreaEditorSubRegion child = newChild(selection, selection.getSubRegionBox("区域A"));
        child.scheduleCoordinateUpdate(Corner.CORNER_1);
        AreaEditSession shared = parent.editSession();

        assertSame(shared, child.editSession());
        assertFalse((boolean) field(child, "ownsEditSession"),
                "子编辑器 Back 不能拥有或销毁父会话");
        assertTrue(shared.hasPendingTargets());
        shared.close(selection, "project");

        assertFalse(shared.hasPendingTargets(), "父关闭必须释放全部区域保护");
        assertNull(AreaEditSession.shared(selection, "project"),
                "关闭后新子编辑器不得再捡到旧会话");
    }

    private record InflightWrites(GuiStagingAreaEditorNormal parent, Box boxA, Box boxB,
            ProjectViewCommandC2SPacket commandA, ProjectViewCommandC2SPacket commandB,
            AreaEditSession shared) { }

    private InflightWrites inflightWrites() {
        AreaSelection selection = selectionWithAreas();
        Box boxA = selection.getSubRegionBox("区域A");
        Box boxB = selection.getSubRegionBox("区域B");
        GuiStagingAreaEditorNormal parent = newParent(selection);
        GuiStagingAreaEditorSubRegion childA = newChild(selection, boxA);
        GuiStagingAreaEditorSubRegion childB = newChild(selection, boxB);
        doNothing().when(parent).initGui();

        childA.updatePosition("40", Corner.CORNER_1, CoordinateType.X);
        childA.sendCoordinateUpdate(Corner.CORNER_1);
        childB.updatePosition("60", Corner.CORNER_1, CoordinateType.X);
        childB.sendCoordinateUpdate(Corner.CORNER_1);
        ProjectViewCommandC2SPacket commandA = commandForArea(1);
        ProjectViewCommandC2SPacket commandB = commandForArea(2);
        assertEquals(2, EditorResponseRouter.pendingCount(), "A、B 必须都真实发送并注册到路由");
        assertTrue(parent.editSession().protects(1));
        assertTrue(parent.editSession().protects(2));
        return new InflightWrites(parent, boxA, boxB, commandA, commandB, parent.editSession());
    }

    private ProjectViewCommandC2SPacket commandForArea(int areaId) {
        return sent.stream().filter(ProjectViewCommandC2SPacket.class::isInstance)
                .map(ProjectViewCommandC2SPacket.class::cast)
                .filter(command -> "UPDATE".equals(command.areaAction()) && command.areaId() == areaId)
                .findFirst().orElseThrow();
    }

    private static boolean ack(ProjectViewCommandC2SPacket command) {
        return EditorResponseRouter.complete(ProjectViewPackets.operation(PROJECT, command.requestId(),
                command.viewId(), command.generation(), ProjectViewAction.AREA_CONFIG, true, true, ""));
    }

    private static long invokeWrite(GuiStagingAreaEditorNormal parent, String action, int areaId,
            Optional<StagingAreaConfigC2SPacket.AreaData> data) throws Exception {
        var method = GuiStagingAreaEditorNormal.class.getDeclaredMethod(
                "writeAreaConfig", String.class, int.class, Optional.class);
        method.setAccessible(true);
        return (long) method.invoke(parent, action, areaId, data);
    }

    private ProjectViewCommandC2SPacket commandForAction(String action) {
        return sent.stream().filter(ProjectViewCommandC2SPacket.class::isInstance)
                .map(ProjectViewCommandC2SPacket.class::cast)
                .filter(command -> action.equals(command.areaAction()))
                .findFirst().orElseThrow();
    }

    private static GuiStagingAreaEditorNormal newParent(AreaSelection selection) {
        GuiStagingAreaEditorNormal parent = mock(GuiStagingAreaEditorNormal.class, CALLS_REAL_METHODS);
        setField(parent, "selection", selection);
        setField(parent, "schematicId", "project");
        setField(parent, "saveTracker", new EditorSaveTracker());
        setField(parent, "coordinateDebouncer", new UpdateDebouncer(10));
        setField(parent, "areaWorlds", new java.util.HashMap<String, String>());
        parent.editSession();
        return parent;
    }

    private static GuiStagingAreaEditorSubRegion newChild(AreaSelection selection, Box box) {
        GuiStagingAreaEditorSubRegion child = mock(GuiStagingAreaEditorSubRegion.class, CALLS_REAL_METHODS);
        setField(child, "selection", selection);
        setField(child, "box", box);
        setField(child, "schematicId", "project");
        setField(child, "saveTracker", new EditorSaveTracker());
        setField(child, "coordinateDebouncer", new UpdateDebouncer(10));
        child.editSession();
        return child;
    }

    private static AreaSelection selectionWithAreas() {
        AreaSelection selection = new AreaSelection();
        selection.addSubRegionBox(new Box(new BlockPos(0, 0, 0), new BlockPos(1, 1, 1), "区域A"), true);
        selection.setServerId("区域A", 1);
        selection.addSubRegionBox(new Box(new BlockPos(20, 0, 0), new BlockPos(21, 1, 1), "区域B"), true);
        selection.setServerId("区域B", 2);
        selection.setSelectedSubRegionBox("区域A");
        return selection;
    }

    private static AreaDefinition area(int id, String name, int x) {
        return new AreaDefinition(id, "project", AreaKind.STAGING_AREA, name,
                "minecraft:overworld", new AreaBounds(x, 0, 0, x + 10, 10, 10), id + 10, 0);
    }

    private static Object field(Object target, String name) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (IllegalAccessException failure) {
                throw new AssertionError(failure);
            }
        }
        throw new AssertionError("missing field " + name);
    }

    private static void setField(Object target, String name, Object value) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (IllegalAccessException failure) {
                throw new AssertionError(failure);
            }
        }
        throw new AssertionError("missing field " + name);
    }
}
