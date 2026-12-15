package net.syncmaterial.syncmaterial.client.gui;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.core.InterestKind;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import fi.dy.masa.litematica.util.PositionUtils.Corner;
import fi.dy.masa.malilib.util.position.PositionUtils.CoordinateType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

/** The same coordinate-editing contract must hold through both real GUI entry points. */
class AreaCoordinateEditorTest {
    private static final ProjectViewScope OTHER = ProjectViewScope.project("other");

    private enum EditorKind { NORMAL, SUB_REGION }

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
    }

    @AfterEach
    void tearDown() {
        EditorResponseRouter.clear();
        current.close();
        ClientProtocolState.reset();
        net.syncmaterial.syncmaterial.client.session.ClientSessionManager.resetForTesting();
    }

    @ParameterizedTest
    @EnumSource(EditorKind.class)
    void invalidFenceDropsAutosaveAndClearsProtection(EditorKind kind) {
        session.openProject("project", InterestKind.AREA_CONFIG.bit());
        Fixture fixture = fixture(kind, 5);
        fixture.schedule();
        assertTrue(fixture.session().protects(5));
        int writesBefore = updates().size();

        switchToOtherProject();
        fixture.controller().flush();

        assertEquals(writesBefore, updates().size(), "失效围栏必须先丢弃，不能 flush 到新旧项目");
        assertEquals(EditorSaveTracker.State.UNCONFIRMED, fixture.tracker.state());
        assertFalse(fixture.session().hasPendingTargets(), "两种编辑器都必须清掉失效意图的保护目标");
        assertFalse(fixture.debouncer.hasPending());
    }

    @ParameterizedTest
    @EnumSource(EditorKind.class)
    void quietTicksAutosaveCapturedPayload(EditorKind kind) {
        session.openProject("project", InterestKind.AREA_CONFIG.bit());
        Fixture fixture = fixture(kind, 5);
        fixture.schedule();
        int writesBefore = updates().size();

        for (int tick = 0; tick < AreaCoordinateEditor.COORD_QUIET_TICKS - 1; tick++) {
            fixture.controller().tick();
        }
        assertEquals(writesBefore, updates().size(), "静默期未满不得提前发包");
        fixture.controller().tick();

        assertEquals(writesBefore + 1, updates().size(), "静默期满必须自动保存");
        assertEquals(0, updates().getLast().areaData().orElseThrow().x1());
        assertEquals(EditorSaveTracker.State.SAVING, fixture.tracker.state());
        assertTrue(fixture.session().protects(5), "SAVING 窗口仍须保护目标");
    }

    @ParameterizedTest
    @EnumSource(EditorKind.class)
    void buttonActionFlushesOldPayloadBeforeItsOwnUpdate(EditorKind kind) {
        session.openProject("project", InterestKind.AREA_CONFIG.bit());
        Fixture fixture = fixture(kind, 5);
        fixture.schedule();
        fixture.box.setPos1(new BlockPos(7, 0, 0));

        fixture.send(Corner.CORNER_1);

        List<ProjectViewCommandC2SPacket> updates = updates();
        assertEquals(2, updates.size(), "旧文本输入和按钮动作都应各发一次");
        assertEquals(0, updates.get(0).areaData().orElseThrow().x1(),
                "按钮动作必须先 flush 登记时刻的旧快照");
        assertEquals(7, updates.get(1).areaData().orElseThrow().x1(),
                "按钮自身的新坐标必须后于旧快照到达");
        assertEquals(EditorSaveTracker.State.SAVING, fixture.tracker.state());
    }

    @ParameterizedTest
    @EnumSource(EditorKind.class)
    void legacyPacketMapsZeroAreaIdToMinusOne(EditorKind kind) {
        ClientProtocolState.onHandshakeResponse(ProtocolVersion.SCOPED_PROJECT_VIEWS - 1, "old", true);
        Fixture fixture = fixture(kind, 0);
        try (MockedStatic<ClientPlayNetworking> network = mockStatic(ClientPlayNetworking.class)) {
            fixture.send(Corner.CORNER_1);

            ArgumentCaptor<StagingAreaConfigC2SPacket> packet =
                    ArgumentCaptor.forClass(StagingAreaConfigC2SPacket.class);
            network.verify(() -> ClientPlayNetworking.send(packet.capture()));
            assertEquals(-1, packet.getValue().areaId(), "legacy 的 0 目标必须统一映射为 -1");
            assertEquals("UPDATE", packet.getValue().action());
            assertEquals(EditorSaveTracker.State.UNCONFIRMED, fixture.tracker.state());
            assertFalse(fixture.session().hasPendingTargets(), "旧协议无 ACK，不得登记协议5 pending");
        }
    }

    @Test
    void normalKeepsOriginGuardAndSelectedBoxFallback() {
        session.openProject("project", InterestKind.AREA_CONFIG.bit());
        Fixture fixture = fixture(EditorKind.NORMAL, 5);
        fixture.selection.setExplicitOrigin(BlockPos.ZERO);
        assertTrue(fixture.updatePosition("9", Corner.NONE, CoordinateType.Y));
        fixture.move(3, Corner.NONE, CoordinateType.X);

        assertEquals(new BlockPos(3, 9, 0), fixture.selection.getEffectiveOrigin());
        assertEquals(new BlockPos(0, 0, 0), fixture.box.getPos1(), "原点编辑不得改动选中 Box");
        fixture.send(Corner.NONE);
        assertTrue(updates().isEmpty(), "Corner.NONE 不得触发备货区 UPDATE");

        fixture.send(Corner.CORNER_1);
        assertEquals(1, updates().size(), "Normal 无固定 Box 时必须回退到选中 Box");
        assertEquals("area", updates().getLast().areaData().orElseThrow().name());
    }

    private Fixture fixture(EditorKind kind, int serverId) {
        AreaSelection selection = new AreaSelection();
        Box box = new Box(new BlockPos(0, 0, 0), new BlockPos(1, 1, 1), "area");
        selection.addSubRegionBox(box, true);
        selection.setServerId("area", serverId);
        selection.setSelectedSubRegionBox("area");
        UpdateDebouncer debouncer = new UpdateDebouncer(AreaCoordinateEditor.COORD_QUIET_TICKS);
        EditorSaveTracker tracker = new EditorSaveTracker();
        Object editor;
        if (kind == EditorKind.NORMAL) {
            GuiStagingAreaEditorNormal normal = mock(GuiStagingAreaEditorNormal.class, CALLS_REAL_METHODS);
            setField(normal, "selection", selection);
            setField(normal, "schematicId", "project");
            setField(normal, "coordinateDebouncer", debouncer);
            setField(normal, "saveTracker", tracker);
            editor = normal;
        } else {
            GuiStagingAreaEditorSubRegion subRegion = mock(GuiStagingAreaEditorSubRegion.class, CALLS_REAL_METHODS);
            setField(subRegion, "selection", selection);
            setField(subRegion, "box", box);
            setField(subRegion, "schematicId", "project");
            setField(subRegion, "coordinateDebouncer", debouncer);
            setField(subRegion, "saveTracker", tracker);
            editor = subRegion;
        }
        return new Fixture(kind, editor, selection, box, debouncer, tracker);
    }

    private void switchToOtherProject() {
        session.openProject("other", InterestKind.AREA_CONFIG.bit());
        ProjectViewCommandC2SPacket command = (ProjectViewCommandC2SPacket) sent.getLast();
        session.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, command.requestId(),
                command.viewId(), command.generation(), UUID.randomUUID()));
    }

    private List<ProjectViewCommandC2SPacket> updates() {
        return sent.stream()
                .filter(ProjectViewCommandC2SPacket.class::isInstance)
                .map(ProjectViewCommandC2SPacket.class::cast)
                .filter(command -> "UPDATE".equals(command.areaAction()))
                .toList();
    }

    private record Fixture(EditorKind kind, Object editor, AreaSelection selection, Box box,
            UpdateDebouncer debouncer, EditorSaveTracker tracker) {
        AreaCoordinateEditor controller() {
            return (AreaCoordinateEditor) field(editor, "coordinateEditor");
        }

        AreaEditSession session() {
            return controller().session();
        }

        void schedule() {
            if (kind == EditorKind.NORMAL) {
                ((GuiStagingAreaEditorNormal) editor).scheduleCoordinateUpdate(Corner.CORNER_1);
            } else {
                ((GuiStagingAreaEditorSubRegion) editor).scheduleCoordinateUpdate(Corner.CORNER_1);
            }
        }

        void send(Corner corner) {
            if (kind == EditorKind.NORMAL) {
                ((GuiStagingAreaEditorNormal) editor).sendCoordinateUpdate(corner);
            } else {
                ((GuiStagingAreaEditorSubRegion) editor).sendCoordinateUpdate(corner);
            }
        }

        boolean updatePosition(String text, Corner corner, CoordinateType type) {
            if (kind == EditorKind.NORMAL) {
                return ((GuiStagingAreaEditorNormal) editor).updatePosition(text, corner, type);
            }
            return ((GuiStagingAreaEditorSubRegion) editor).updatePosition(text, corner, type);
        }

        void move(int amount, Corner corner, CoordinateType type) {
            if (kind == EditorKind.NORMAL) {
                ((GuiStagingAreaEditorNormal) editor).moveCoordinate(amount, corner, type);
            } else {
                ((GuiStagingAreaEditorSubRegion) editor).moveCoordinate(amount, corner, type);
            }
        }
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
}
