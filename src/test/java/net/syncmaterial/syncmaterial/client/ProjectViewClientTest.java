package net.syncmaterial.syncmaterial.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.Bootstrap;
import net.syncmaterial.syncmaterial.core.CollaborationOutcome;
import net.syncmaterial.syncmaterial.core.ContainerKey;
import net.syncmaterial.syncmaterial.core.ContainerObservation;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.network.ProjectProgressFragmenter;
import net.syncmaterial.syncmaterial.core.ProjectProgressSnapshot;
import net.syncmaterial.syncmaterial.core.ProjectViewAction;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket;
import net.syncmaterial.syncmaterial.network.ProjectViewPackets;
import net.syncmaterial.syncmaterial.network.ProjectViewS2CPacket;
import net.syncmaterial.syncmaterial.client.session.ClientConnectionSession;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectViewClientTest {
    private static final ProjectViewScope PROJECT = ProjectViewScope.project("project");
    private static final ProjectViewScope OTHER = ProjectViewScope.project("other");

    private final Object connection = new Object();
    private final List<CustomPacketPayload> sent = new ArrayList<>();
    private final AtomicLong requestIds = new AtomicLong(1);
    private ProjectViewClient client;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp() {
        client = new ProjectViewClient(connection, 1, sent::add, requestIds::getAndIncrement, () -> true);
    }

    @Test
    void onlyMatchingOpenedAckNotifiesTheOriginalOpenRequest() {
        AtomicInteger opened = new AtomicInteger();
        client.setOpenedListener(packet -> opened.incrementAndGet());
        long request = client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket command = lastCommand();
        client.onPacket(new Object(), 1, ProjectViewPackets.opened(PROJECT, request,
                command.viewId(), command.generation(), UUID.randomUUID()));
        assertEquals(0, opened.get());

        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, request,
                command.viewId(), command.generation(), UUID.randomUUID()));
        assertEquals(1, opened.get());
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, request,
                command.viewId(), command.generation(), UUID.randomUUID()));
        assertEquals(1, opened.get(), "a repeated ack must not reopen the GUI");
    }

    @Test
    void directEditorActivatesProjectWithoutReopeningMaterialList() {
        AtomicInteger opened = new AtomicInteger();
        client.setOpenedListener(packet -> opened.incrementAndGet());
        client.openEditor("project");
        ProjectViewCommandC2SPacket open = sent.stream()
                .map(ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action() == ProjectViewAction.OPEN)
                .findFirst().orElseThrow();
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit(),
                client.desiredMask());
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit(),
                open.interestMask(), "the initial OPEN already carries the editor interest");

        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, open.requestId(),
                open.viewId(), open.generation(), UUID.randomUUID()));
        assertEquals(0, opened.get());
        long list = client.areaConfig(PROJECT, 0, "LIST", Optional.empty());
        assertTrue(list > 0);
        client.onPacket(connection, 1, ProjectViewPackets.configuration(PROJECT, list,
                open.viewId(), open.generation(), 1, ProjectViewAction.AREA_CONFIG, true, "",
                new ProjectViewS2CPacket.AreaConfigData("LIST", List.of())));
        assertTrue(client.projectStore().orElseThrow().configuration("LIST").isPresent());

        int before = sent.size();
        client.openEditor("project");
        assertEquals(before, sent.size(), "re-layout must not reopen the project or editor lease");
    }

    @Test
    void directEditorSwitchCarriesAreaConfigAndFirstListToTheNewProject() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket initial = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, initial.requestId(),
                initial.viewId(), initial.generation(), UUID.randomUUID()));
        client.openGui("project");

        client.openEditor("other");
        ProjectViewCommandC2SPacket candidate = lastCommand();
        assertEquals(ProjectViewAction.OPEN, candidate.action());
        assertEquals(OTHER, candidate.scope());
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit(),
                candidate.interestMask());
        assertEquals(PROJECT, client.projectStore().orElseThrow().scope(),
                "the live project stays authoritative until the editor switch is acknowledged");

        long list = client.areaConfig(OTHER, 0, "LIST", Optional.empty());
        assertTrue(list > 0, "the editor may ask for its first list against the pending view");
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, candidate.requestId(),
                candidate.viewId(), candidate.generation(), UUID.randomUUID()));

        assertEquals(OTHER, client.projectStore().orElseThrow().scope());
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit(),
                client.desiredMask());
        client.onPacket(connection, 1, ProjectViewPackets.configuration(OTHER, list,
                candidate.viewId(), candidate.generation(), 1, ProjectViewAction.AREA_CONFIG,
                true, "", new ProjectViewS2CPacket.AreaConfigData("LIST", List.of())));
        assertTrue(client.projectStore().orElseThrow().configuration("LIST").isPresent(),
                "the first LIST must land on the accepted editor view");
        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast).anyMatch(packet ->
                packet.action() == ProjectViewAction.CLOSE && packet.scope().equals(PROJECT)
                        && packet.viewId() == initial.viewId()
                        && packet.generation() == initial.generation()));

        client.setEditor("other", false);
        ProjectViewCommandC2SPacket closed = lastCommand();
        assertEquals(ProjectViewAction.SET_INTERESTS, closed.action());
        assertEquals(ProjectInterestLeases.BASE_MASK, closed.interestMask());
        assertEquals(ProjectInterestLeases.BASE_MASK, client.desiredMask(),
                "the old material GUI must not ride along with the editor switch");
    }

    @Test
    void failedEditorSwitchDropsThePendingAreaConfigIntent() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket initial = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, initial.requestId(),
                initial.viewId(), initial.generation(), UUID.randomUUID()));

        client.openEditor("other");
        ProjectViewCommandC2SPacket candidate = lastCommand();
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit(),
                candidate.interestMask());
        long list = client.areaConfig(OTHER, 0, "LIST", Optional.empty());
        List<ProjectViewClient.OperationTimeout> timeouts = new ArrayList<>();
        client.setOperationTimeoutListener(timeouts::add);

        client.onPacket(connection, 1, ProjectViewPackets.error(OTHER, candidate.requestId(),
                candidate.viewId(), candidate.generation(), ProjectViewAction.OPEN, "denied"));

        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertEquals(ProjectInterestLeases.BASE_MASK, client.desiredMask());
        assertTrue(client.viewToken(OTHER) == null);
        assertEquals(1, timeouts.size());
        assertEquals(list, timeouts.getFirst().requestId());

        int before = sent.size();
        client.setEditor("other", false);
        assertEquals(before, sent.size(), "a failed switch must not leave a retractable lease behind");
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, candidate.requestId(),
                candidate.viewId(), candidate.generation(), UUID.randomUUID()));
        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
    }

    @Test
    void failedSameScopeEditorRefreshRestoresLiveEditorLease() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket initial = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, initial.requestId(),
                initial.viewId(), initial.generation(), UUID.randomUUID()));
        long refresh = client.refreshProject("project");
        assertTrue(refresh > 0);
        client.openEditor("project");
        ProjectViewCommandC2SPacket pending = lastCommand();
        assertEquals(ProjectInterestLeases.BASE_MASK, client.desiredMask(),
                "the pending intent is not a live lease before OPENED");

        client.onPacket(connection, 1, ProjectViewPackets.error(PROJECT, refresh,
                pending.viewId(), pending.generation(), ProjectViewAction.OPEN, "denied"));

        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit(),
                client.desiredMask(), "the live project must keep receiving editor updates");
        ProjectViewCommandC2SPacket restored = lastCommand();
        assertEquals(ProjectViewAction.SET_INTERESTS, restored.action());
        assertEquals(initial.viewId(), restored.viewId());
        assertEquals(initial.generation(), restored.generation());
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit(), restored.interestMask());
        int before = sent.size();
        client.openEditor("project");
        assertEquals(before, sent.size(), "restoring the live lease must not start another switch");
    }

    @Test
    void closingTheEditorBeforeItsSwitchOpenedRetractsTheAdvertisedInterest() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket initial = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, initial.requestId(),
                initial.viewId(), initial.generation(), UUID.randomUUID()));

        client.openEditor("other");
        ProjectViewCommandC2SPacket candidate = lastCommand();
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit(),
                candidate.interestMask());
        int beforeClose = sent.size();
        client.setEditor("other", false);
        assertEquals(beforeClose, sent.size(), "a pending editor intent is local until OPENED");

        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, candidate.requestId(),
                candidate.viewId(), candidate.generation(), UUID.randomUUID()));

        assertEquals(OTHER, client.projectStore().orElseThrow().scope());
        assertEquals(ProjectInterestLeases.BASE_MASK, client.desiredMask());
        ProjectViewCommandC2SPacket reconciled = lastCommand();
        assertEquals(ProjectViewAction.SET_INTERESTS, reconciled.action());
        assertEquals(ProjectInterestLeases.BASE_MASK, reconciled.interestMask(),
                "the advertised bit must be removed once the editor intent was retracted");

        int afterOpen = sent.size();
        client.setEditor("other", false);
        assertEquals(afterOpen, sent.size());
    }

    @Test
    void aNewProjectIntentSupersedesAnUnopenedEditorSwitch() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket initial = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, initial.requestId(),
                initial.viewId(), initial.generation(), UUID.randomUUID()));

        client.openEditor("other");
        ProjectViewCommandC2SPacket abandoned = lastCommand();
        client.openProject("third", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket replacement = lastCommand();

        assertEquals(ProjectViewScope.project("third"), replacement.scope());
        assertFalse((replacement.interestMask() & InterestKind.AREA_CONFIG.bit()) != 0,
                "a non-editor OPEN must not inherit the abandoned editor intent");
        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast).anyMatch(packet ->
                packet.action() == ProjectViewAction.CLOSE && packet.scope().equals(OTHER)
                        && packet.viewId() == abandoned.viewId()
                        && packet.generation() == abandoned.generation()));

        client.onPacket(connection, 1, ProjectViewPackets.opened(ProjectViewScope.project("third"),
                replacement.requestId(), replacement.viewId(), replacement.generation(),
                UUID.randomUUID()));
        assertEquals(ProjectViewScope.project("third"), client.projectStore().orElseThrow().scope());
        assertEquals(ProjectInterestLeases.BASE_MASK, client.desiredMask(),
                "the abandoned editor intent must not follow the new project");
    }

    @Test
    void openingTheLiveProjectEditorSupersedesAnUnopenedSwitch() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket initial = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, initial.requestId(),
                initial.viewId(), initial.generation(), UUID.randomUUID()));

        client.openEditor("other");
        ProjectViewCommandC2SPacket abandoned = lastCommand();
        client.openEditor("project");
        ProjectViewCommandC2SPacket interests = lastCommand();

        assertEquals(ProjectViewAction.SET_INTERESTS, interests.action());
        assertEquals(PROJECT, interests.scope());
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit(),
                interests.interestMask());
        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast).anyMatch(packet ->
                packet.action() == ProjectViewAction.CLOSE && packet.scope().equals(OTHER)
                        && packet.viewId() == abandoned.viewId()
                        && packet.generation() == abandoned.generation()));
        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertTrue(client.viewToken(OTHER) == null);

        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, abandoned.requestId(),
                abandoned.viewId(), abandoned.generation(), UUID.randomUUID()));
        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit(),
                client.desiredMask());
    }

    @Test
    void editorIntentAttachesToAnAlreadyRequestedProjectSwitch() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket initial = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, initial.requestId(),
                initial.viewId(), initial.generation(), UUID.randomUUID()));

        client.openProject("other", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket candidate = lastCommand();
        assertFalse((candidate.interestMask() & InterestKind.AREA_CONFIG.bit()) != 0);
        int before = sent.size();
        client.openEditor("other");
        assertEquals(before, sent.size(), "an unopened switch is upgraded instead of duplicated");

        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, candidate.requestId(),
                candidate.viewId(), candidate.generation(), UUID.randomUUID()));

        assertTrue((client.desiredMask() & InterestKind.AREA_CONFIG.bit()) != 0);
        ProjectViewCommandC2SPacket interests = lastCommand();
        assertEquals(ProjectViewAction.SET_INTERESTS, interests.action());
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit(),
                interests.interestMask());
    }

    @Test
    void editorIntentAttachesToASameScopeRefreshUntilItsOpened() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket initial = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, initial.requestId(),
                initial.viewId(), initial.generation(), UUID.randomUUID()));

        long refresh = client.refreshProject("project");
        ProjectViewCommandC2SPacket open = lastCommand();
        assertEquals(ProjectViewAction.OPEN, open.action());
        assertFalse((open.interestMask() & InterestKind.AREA_CONFIG.bit()) != 0,
                "a plain refresh does not know about the editor yet");

        int before = sent.size();
        client.openEditor("project");
        assertEquals(before, sent.size(),
                "the intent belongs to the pending refresh, not a stale generation");

        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, refresh,
                open.viewId(), open.generation(), UUID.randomUUID()));

        assertTrue((client.desiredMask() & InterestKind.AREA_CONFIG.bit()) != 0);
        ProjectViewCommandC2SPacket synchronizedInterests = lastCommand();
        assertEquals(ProjectViewAction.SET_INTERESTS, synchronizedInterests.action());
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit(),
                synchronizedInterests.interestMask());

        client.setEditor("project", false);
        assertEquals(ProjectInterestLeases.BASE_MASK, client.desiredMask());
    }

    @Test
    void cancelingAnEditorSwitchLeavesNoResidualLeaseOrIntent() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket initial = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, initial.requestId(),
                initial.viewId(), initial.generation(), UUID.randomUUID()));

        client.openEditor("other");
        ProjectViewCommandC2SPacket candidate = lastCommand();
        client.closeProject(true);

        assertEquals(0, client.desiredMask());
        assertTrue(client.projectStore().isEmpty());
        assertTrue(client.viewToken(OTHER) == null);
        int before = sent.size();
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, candidate.requestId(),
                candidate.viewId(), candidate.generation(), UUID.randomUUID()));
        assertEquals(before, sent.size());
        assertEquals(0, client.desiredMask());
        assertTrue(client.projectStore().isEmpty());
    }

    @Test
    void disconnectDropsAPendingEditorIntentWithoutAreaConfigResidue() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket initial = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, initial.requestId(),
                initial.viewId(), initial.generation(), UUID.randomUUID()));

        client.openEditor("other");
        ProjectViewCommandC2SPacket candidate = lastCommand();
        client.close();

        assertEquals(0, client.desiredMask());
        assertTrue(client.projectStore().isEmpty());
        assertTrue(client.viewToken(OTHER) == null);
        int before = sent.size();
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, candidate.requestId(),
                candidate.viewId(), candidate.generation(), UUID.randomUUID()));
        assertEquals(before, sent.size());
        assertEquals(0, client.desiredMask());
    }

    @Test
    void completeProgressInstallsAndOldConnectionIsIgnored() {
        long request = client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket command = lastCommand();
        ProjectProgressSnapshot snapshot = snapshot(5);
        var fragments = ProjectProgressFragmenter.encode(snapshot);
        for (var fragment : fragments) {
            ProjectViewS2CPacket packet = ProjectViewPackets.progress(PROJECT, command.viewId(),
                    command.generation(), snapshot, UUID.randomUUID(), fragment);
            client.onPacket(new Object(), 1, packet);
            assertTrue(client.projectStore().orElseThrow().progress().isEmpty());
        }
        UUID snapshotId = UUID.randomUUID();
        for (var fragment : fragments) {
            client.onPacket(connection, 1, ProjectViewPackets.progress(PROJECT, command.viewId(),
                    command.generation(), snapshot, snapshotId, fragment));
        }
        assertEquals(snapshot, client.projectStore().orElseThrow().progress().orElseThrow());
        assertTrue(request > 0);
    }

    @Test
    void closingGuiKeepsBaseMaterialsAndTeamInterests() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        client.openGui("project");
        client.closeGui("project");

        ProjectViewCommandC2SPacket last = lastCommand();
        assertEquals(ProjectViewAction.SET_INTERESTS, last.action());
        assertEquals(ProjectInterestLeases.BASE_MASK, last.interestMask());
        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast)
                .noneMatch(packet -> packet.action() == ProjectViewAction.CLOSE));
        assertTrue(client.projectStore().isPresent());
    }

    @Test
    void switchingProjectKeepsTheOldScopeUntilTheNewOpenIsAcknowledged() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket oldOpen = lastCommand();
        long request = client.openProject("other", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket newOpen = lastCommand();

        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast).noneMatch(packet ->
                packet.action() == ProjectViewAction.CLOSE && packet.scope().equals(PROJECT)));

        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, request,
                newOpen.viewId(), newOpen.generation(), UUID.randomUUID()));

        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast).anyMatch(packet ->
                packet.action() == ProjectViewAction.CLOSE && packet.scope().equals(PROJECT)
                        && packet.viewId() == oldOpen.viewId()
                        && packet.generation() == oldOpen.generation()));
        assertEquals(OTHER, newOpen.scope());
        assertEquals(OTHER, client.projectStore().orElseThrow().scope());
        ProjectProgressSnapshot old = snapshot(8);
        for (var fragment : ProjectProgressFragmenter.encode(old)) {
            client.onPacket(connection, 1, ProjectViewPackets.progress(PROJECT, oldOpen.viewId(),
                    oldOpen.generation(), old, UUID.randomUUID(), fragment));
        }
        assertTrue(client.projectStore().orElseThrow().progress().isEmpty());
    }

    @Test
    void joinAckMustMatchRequestActionAndErrorEndsPending() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket open = lastCommand();
        AtomicInteger operations = new AtomicInteger();
        client.setOperationListener(packet -> operations.incrementAndGet());
        long request = client.join("project", 1,
                List.of(new ProjectViewCommandC2SPacket.InventoryCount(1, 32)));
        client.onPacket(connection, 1, ProjectViewPackets.operation(PROJECT, request, open.viewId(),
                open.generation(), outcome(CollaborationOutcome.Action.LEAVE)));
        assertEquals(0, operations.get());
        client.onPacket(connection, 1, ProjectViewPackets.operation(PROJECT, request, open.viewId(),
                open.generation(), outcome(CollaborationOutcome.Action.JOIN)));
        assertEquals(1, operations.get());

        long second = client.leave("project", 1);
        client.onPacket(connection, 1, ProjectViewPackets.error(PROJECT, second, open.viewId(),
                open.generation(), ProjectViewAction.LEAVE, "failed"));
        assertEquals(2, operations.get());
        client.onPacket(connection, 1, ProjectViewPackets.operation(PROJECT, second, open.viewId(),
                open.generation(), outcome(CollaborationOutcome.Action.LEAVE)));
        assertEquals(2, operations.get(), "the late result after ERROR must not complete twice");
    }

    @Test
    void dimensionChangeClosesOldGenerationAndRestoresConsumers() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket old = lastCommand();
        client.openGui("project");
        client.setPickup("project", true);

        client.dimensionChanged("project");

        ProjectViewCommandC2SPacket opened = sent.stream().map(ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action() == ProjectViewAction.OPEN)
                .reduce((first, second) -> second).orElseThrow();
        assertTrue(opened.generation() > old.generation());
        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast).noneMatch(packet ->
                packet.action() == ProjectViewAction.CLOSE
                        && packet.generation() == old.generation()),
                "a same-scope OPEN replaces the old generation; no redundant CLOSE is sent");
        assertEquals(ProjectInterestLeases.BASE_MASK | InterestKind.AREA_CONFIG.bit()
                | InterestKind.WAREHOUSE_CONTENTS.bit(), client.desiredMask());

        ProjectProgressSnapshot stale = snapshot(9);
        for (var fragment : ProjectProgressFragmenter.encode(stale)) {
            client.onPacket(connection, 1, ProjectViewPackets.progress(PROJECT, old.viewId(),
                    old.generation(), stale, UUID.randomUUID(), fragment));
        }
        assertTrue(client.projectStore().orElseThrow().progress().isEmpty());
    }

    @Test
    void dimensionChangeKeepsAnEditorIntentBoundToASameScopeRefresh() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket initial = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, initial.requestId(),
                initial.viewId(), initial.generation(), UUID.randomUUID()));
        client.refreshProject("project");
        ProjectViewCommandC2SPacket refresh = lastCommand();
        client.openEditor("project");

        client.dimensionChanged("project");

        assertTrue((client.desiredMask() & InterestKind.AREA_CONFIG.bit()) != 0,
                "the editor screen must survive a world change even before its refresh opened");
        ProjectViewCommandC2SPacket reopened = sent.stream().map(ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action() == ProjectViewAction.OPEN
                        && packet.scope().equals(PROJECT))
                .reduce((first, second) -> second).orElseThrow();
        assertTrue(reopened.generation() > refresh.generation());
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, reopened.requestId(),
                reopened.viewId(), reopened.generation(), UUID.randomUUID()));
        assertTrue((client.desiredMask() & InterestKind.AREA_CONFIG.bit()) != 0);
    }

    @Test
    void globalWarehouseLifecycleDoesNotCloseTheProjectView() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewClient.GlobalLease global = client.acquireGlobalWarehouse(InterestKind.AREA_CONFIG.bit());
        assertTrue(global != null);
        assertTrue(client.projectStore().isPresent());
        assertTrue(client.globalStore().isPresent());

        global.close();
        assertTrue(client.projectStore().isPresent());
        assertTrue(client.globalStore().isEmpty());
        assertEquals(ProjectViewScope.globalWarehouse(), lastCommand().scope());
        assertEquals(ProjectViewAction.CLOSE, lastCommand().action());
    }

    @Test
    void correlatedConfigurationCompletesTheEditorAndRejectsStaleRevision() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket open = lastCommand();
        AtomicInteger operations = new AtomicInteger();
        client.setOperationListener(packet -> operations.incrementAndGet());
        long request = client.areaConfig(PROJECT, 0, "LIST", Optional.empty());
        var config = new ProjectViewS2CPacket.AreaConfigData("LIST", List.of());
        client.onPacket(connection, 1, ProjectViewPackets.configuration(PROJECT, request,
                open.viewId(), open.generation(), 4, ProjectViewAction.AREA_CONFIG, true, "", config));

        assertEquals(0, operations.get(),
                "成功 LIST 只更新权威快照，不应触发操作回执（如\"操作已生效\"）");
        assertTrue(client.projectStore().orElseThrow().configuration("LIST").isPresent());
        client.onPacket(connection, 1, ProjectViewPackets.configuration(PROJECT, 0,
                open.viewId(), open.generation(), 3, ProjectViewAction.NONE, true, "", config));
        assertEquals(4, client.projectStore().orElseThrow().configurationSequence("LIST"));
        assertEquals(0, operations.get());
    }

    @Test
    void writeAckStillNotifiesOperationListenerWhileListDoesNot() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket open = lastCommand();
        AtomicInteger operations = new AtomicInteger();
        client.setOperationListener(packet -> operations.incrementAndGet());

        long list = client.areaConfig(PROJECT, 0, "LIST_WAREHOUSE_REFS", Optional.empty());
        client.onPacket(connection, 1, ProjectViewPackets.configuration(PROJECT, list,
                open.viewId(), open.generation(), 5, ProjectViewAction.AREA_CONFIG, true, "",
                new ProjectViewS2CPacket.AreaConfigData("LIST_WAREHOUSE_REFS", List.of())));
        assertEquals(0, operations.get(), "LIST 成功不弹操作回执");

        var data = new net.syncmaterial.syncmaterial.network.StagingAreaConfigC2SPacket.AreaData(
                "Area", 0, 64, 0, 2, 66, 2, Optional.empty());
        long update = client.areaConfig(PROJECT, 7, "UPDATE", Optional.of(data));
        client.onPacket(connection, 1, ProjectViewPackets.configuration(PROJECT, update,
                open.viewId(), open.generation(), 6, ProjectViewAction.AREA_CONFIG, true, "",
                new ProjectViewS2CPacket.AreaConfigData("LIST", List.of())));
        assertEquals(1, operations.get(), "写入成功仍保留操作回执");
    }

    @Test
    void pendingOperationCapacityFailsWithoutSendingAnotherWrite() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        for (int index = 0; index < 64; index++) {
            assertTrue(client.join("project", 1,
                    List.of(new ProjectViewCommandC2SPacket.InventoryCount(1, index))) > 0);
        }
        int before = sent.size();
        assertEquals(-1, client.join("project", 1,
                List.of(new ProjectViewCommandC2SPacket.InventoryCount(1, 65))));
        assertEquals(before, sent.size());
    }

    @Test
    void unansweredOperationTimesOutWithoutResendAndLateAckCannotClearNewPending() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket open = lastCommand();
        List<ProjectViewClient.OperationTimeout> timeouts = new ArrayList<>();
        AtomicInteger operations = new AtomicInteger();
        client.setOperationListener(packet -> operations.incrementAndGet());
        client.setOperationTimeoutListener(timeouts::add);

        long stale = client.join("project", 1, List.of());
        int sentBefore = sent.size();
        for (int tick = 0; tick < ProjectViewClient.OPERATION_TIMEOUT_TICKS; tick++) {
            client.tick();
        }
        assertEquals(1, timeouts.size());
        assertEquals(stale, timeouts.getFirst().requestId());
        assertEquals(ProjectViewAction.JOIN, timeouts.getFirst().action());
        assertEquals(1, timeouts.getFirst().materialId());
        assertEquals(sentBefore, sent.size(), "timeout must not replay the write");

        long fresh = client.join("project", 1, List.of());
        client.onPacket(connection, 1, ProjectViewPackets.operation(PROJECT, stale,
                open.viewId(), open.generation(), outcome(CollaborationOutcome.Action.JOIN)));
        assertEquals(0, operations.get(), "a late ack must not complete after its timeout");

        client.onPacket(connection, 1, ProjectViewPackets.operation(PROJECT, fresh,
                open.viewId(), open.generation(), outcome(CollaborationOutcome.Action.JOIN)));
        assertEquals(1, operations.get(), "the late ack must not clear the new pending operation");
    }

    @Test
    void supersededViewReportsCanceledOperationButFreshGenerationStaysPending() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket staleOpen = lastCommand();
        List<ProjectViewClient.OperationTimeout> timeouts = new ArrayList<>();
        AtomicInteger operations = new AtomicInteger();
        client.setOperationTimeoutListener(timeouts::add);
        client.setOperationListener(packet -> operations.incrementAndGet());

        long stale = client.join("project", 1, List.of());
        long switchRequest = client.openProject("other", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket freshOpen = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, switchRequest,
                freshOpen.viewId(), freshOpen.generation(), UUID.randomUUID()));

        assertEquals(1, timeouts.size());
        assertEquals(stale, timeouts.getFirst().requestId());
        assertEquals(ProjectViewAction.JOIN, timeouts.getFirst().action());

        long fresh = client.join("other", 1, List.of());
        client.onPacket(connection, 1, ProjectViewPackets.operation(PROJECT, stale,
                staleOpen.viewId(), staleOpen.generation(), outcome(CollaborationOutcome.Action.JOIN)));
        assertEquals(0, operations.get());
        client.onPacket(connection, 1, ProjectViewPackets.operation(OTHER, fresh,
                freshOpen.viewId(), freshOpen.generation(), outcome(CollaborationOutcome.Action.JOIN)));
        assertEquals(1, operations.get());
        assertEquals(1, timeouts.size(), "fresh generation pending must not be canceled by old view");
    }

    @Test
    void deletionClearsStateWithoutSendingARedundantClose() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket open = lastCommand();
        AtomicInteger deleted = new AtomicInteger();
        client.setDeletionListener(scope -> deleted.incrementAndGet());
        int before = sent.size();

        client.onPacket(connection, 1, ProjectViewPackets.deleted(PROJECT,
                open.viewId(), open.generation()));

        assertEquals(1, deleted.get());
        assertTrue(client.projectStore().isEmpty());
        assertEquals(before, sent.size());
    }

    @Test
    void oldServerDoesNotReceiveProtocolFiveCommands() {
        ProjectViewClient old = new ProjectViewClient(connection, 1, sent::add,
                requestIds::getAndIncrement, () -> false);
        assertEquals(-1, old.openProject("project", ProjectInterestLeases.BASE_MASK));
        assertTrue(sent.isEmpty());
    }

    @Test
    void failedSwitchKeepsTheLiveProjectAndIgnoresTheLateOpenedReceipt() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket first = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, first.requestId(),
                first.viewId(), first.generation(), UUID.randomUUID()));
        AtomicInteger errors = new AtomicInteger();
        client.setOperationListener(packet -> errors.incrementAndGet());

        long request = client.openProject("other", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket candidate = lastCommand();
        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast)
                .noneMatch(packet -> packet.action() == ProjectViewAction.CLOSE));

        client.onPacket(connection, 1, ProjectViewPackets.error(OTHER, request,
                candidate.viewId(), candidate.generation(), ProjectViewAction.OPEN, "not ready"));

        assertEquals(1, errors.get());
        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertTrue(client.join("project", 1, List.of()) > 0,
                "the live project must still accept operations after the failed switch");

        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, request,
                candidate.viewId(), candidate.generation(), UUID.randomUUID()));
        assertEquals(PROJECT, client.projectStore().orElseThrow().scope(),
                "an OPENED for a failed candidate must not install it");
    }

    @Test
    void localOpenSendFailureDoesNotDropTheLiveProject() {
        AtomicLong ids = new AtomicLong();
        List<CustomPacketPayload> packets = new ArrayList<>();
        ProjectViewClient failing = new ProjectViewClient(connection, 1, packets::add,
                () -> {
                    long next = ids.incrementAndGet();
                    return next == 1 ? next : -1;
                }, () -> true);
        failing.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket first = (ProjectViewCommandC2SPacket) packets.getLast();
        failing.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, first.requestId(),
                first.viewId(), first.generation(), UUID.randomUUID()));

        assertEquals(-1, failing.openProject("other", ProjectInterestLeases.BASE_MASK));
        assertEquals(PROJECT, failing.projectStore().orElseThrow().scope());
        assertTrue(packets.stream().map(ProjectViewCommandC2SPacket.class::cast)
                .noneMatch(packet -> packet.action() == ProjectViewAction.CLOSE));
    }

    @Test
    void failedInitialOpenLeavesNoZombieViewOrLeases() {
        long request = client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket open = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.error(PROJECT, request,
                open.viewId(), open.generation(), ProjectViewAction.OPEN, "not ready"));

        assertTrue(client.projectStore().isEmpty());
        assertEquals(0, client.desiredMask());
        assertEquals(-1, client.areaConfig(PROJECT, 0, "LIST", Optional.empty()));
        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast)
                .noneMatch(packet -> packet.action() == ProjectViewAction.CLOSE));
    }

    @Test
    void globalViewIsReferenceCountedAndClosesOnlyAfterTheLastConsumer() {
        ProjectViewClient.GlobalLease manager = client.acquireGlobalWarehouse(InterestKind.AREA_CONFIG.bit());
        assertTrue(manager != null);
        int opened = sent.size();
        ProjectViewClient.GlobalLease editor = client.acquireGlobalWarehouse(InterestKind.AREA_CONFIG.bit());
        assertTrue(editor != null);
        assertEquals(opened, sent.size(), "a second consumer must reuse the open global view");

        manager.close();
        assertEquals(opened, sent.size(), "releasing a child consumer must not close the global view");
        assertTrue(client.globalStore().isPresent());

        editor.close();
        assertTrue(client.globalStore().isEmpty());
        assertEquals(ProjectViewScope.globalWarehouse(), lastCommand().scope());
        assertEquals(ProjectViewAction.CLOSE, lastCommand().action());
    }

    @Test
    void freshGlobalLeaseOpensBeforeTheListRequest() {
        ProjectViewClient.GlobalLease lease = client.acquireGlobalWarehouse(InterestKind.AREA_CONFIG.bit());
        assertTrue(lease != null);
        assertTrue(client.areaConfig(ProjectViewScope.globalWarehouse(), 0, "LIST_WAREHOUSES",
                Optional.empty()) > 0);

        List<ProjectViewCommandC2SPacket> commands = sent.stream()
                .map(ProjectViewCommandC2SPacket.class::cast).toList();
        assertEquals(2, commands.size());
        assertEquals(ProjectViewAction.OPEN, commands.get(0).action());
        assertEquals(ProjectViewScope.globalWarehouse(), commands.get(0).scope());
        assertEquals(ProjectViewAction.AREA_CONFIG, commands.get(1).action());
        assertEquals(ProjectViewScope.globalWarehouse(), commands.get(1).scope());
        lease.close();
    }

    @Test
    void failedGlobalOpenKeepsTheLeaseAndRetryReopens() {
        ProjectViewClient.GlobalLease lease = client.acquireGlobalWarehouse(InterestKind.AREA_CONFIG.bit());
        assertTrue(lease != null);
        ProjectViewCommandC2SPacket failed = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.error(ProjectViewScope.globalWarehouse(),
                failed.requestId(), failed.viewId(), failed.generation(),
                ProjectViewAction.OPEN, "warehouse not ready"));

        assertTrue(client.globalStore().isEmpty());
        assertTrue(lease.isHeld());
        assertTrue(lease.retry());

        ProjectViewCommandC2SPacket retried = lastCommand();
        assertEquals(ProjectViewAction.OPEN, retried.action());
        assertEquals(ProjectViewScope.globalWarehouse(), retried.scope());
        assertTrue(retried.generation() > failed.generation());
        client.onPacket(connection, 1, ProjectViewPackets.opened(ProjectViewScope.globalWarehouse(),
                retried.requestId(), retried.viewId(), retried.generation(), UUID.randomUUID()));
        assertTrue(client.globalStore().isPresent());
        lease.close();
    }

    @Test
    void closingTheListSuppressesALateOpenedReceipt() {
        AtomicInteger opened = new AtomicInteger();
        client.setOpenedListener(packet -> opened.incrementAndGet());
        long request = client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket open = lastCommand();

        client.closeGui("project");
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, request,
                open.viewId(), open.generation(), UUID.randomUUID()));

        assertEquals(0, opened.get(), "a late OPENED must not reopen a dismissed material list");
    }

    @Test
    void refreshProjectNeverReopensTheGui() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket first = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, first.requestId(),
                first.viewId(), first.generation(), UUID.randomUUID()));
        AtomicInteger opened = new AtomicInteger();
        client.setOpenedListener(packet -> opened.incrementAndGet());

        long refresh = client.refreshProject("project");
        assertTrue(refresh > 0);
        ProjectViewCommandC2SPacket command = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, refresh,
                command.viewId(), command.generation(), UUID.randomUUID()));

        assertEquals(0, opened.get());
        assertTrue(client.projectStore().isPresent());
    }

    @Test
    void stateObserverRunsAfterPrimaryAndCanBeUnregistered() throws Exception {
        ProjectViewCommandC2SPacket initial = openProjectWithPickup();
        List<String> calls = new ArrayList<>();
        client.setStateListener(store -> calls.add("primary"));
        AutoCloseable registration = client.addStateObserver(store -> calls.add("observer"));

        unavailable(initial, 1);
        assertEquals(List.of("primary", "observer"), calls);

        registration.close();
        unavailable(initial, 2);
        assertEquals(List.of("primary", "observer", "primary"), calls,
                "a closed observer must not receive later connection states");
    }

    @Test
    void unavailableWarehouseRefreshesProjectAndStopsAfterFreshComplete() {
        ProjectViewCommandC2SPacket initial = openProjectWithPickup();
        unavailable(initial, 1);

        for (int tick = 0; tick < ProjectViewClient.WAREHOUSE_RETRY_INTERVAL_TICKS - 1; tick++) {
            client.tick();
        }
        assertEquals(1, countOpenCommands());
        client.tick();

        ProjectViewCommandC2SPacket refresh = lastCommand();
        assertEquals(ProjectViewAction.OPEN, refresh.action());
        assertEquals(PROJECT, refresh.scope());
        assertTrue(refresh.generation() > initial.generation());
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, refresh.requestId(),
                refresh.viewId(), refresh.generation(), UUID.randomUUID()));
        ContainerObservation observation = new ContainerObservation(
                new ContainerKey("minecraft:overworld", 1, 64, 1),
                java.util.Map.of("minecraft:stone", 16L), "");
        client.onPacket(connection, 1, ProjectViewPackets.warehouse(PROJECT, refresh.viewId(),
                refresh.generation(), 2, observation));
        client.onPacket(connection, 1, ProjectViewPackets.warehouseComplete(PROJECT,
                refresh.viewId(), refresh.generation(), 2));

        assertFalse(client.projectStore().orElseThrow().warehouseUnavailable());
        assertEquals(List.of(observation), client.projectStore().orElseThrow().warehouse());
        int afterRecovery = sent.size();
        for (int tick = 0; tick < ProjectViewClient.OPERATION_TIMEOUT_TICKS * 2; tick++) client.tick();
        assertEquals(afterRecovery, sent.size(), "fresh completion must stop all later retries");
    }

    @Test
    void failedWarehouseRefreshRetriesAndDisablingPickupCancelsIt() {
        ProjectViewCommandC2SPacket initial = openProjectWithPickup();
        unavailable(initial, 1);
        for (int tick = 0; tick < ProjectViewClient.WAREHOUSE_RETRY_INTERVAL_TICKS; tick++) {
            client.tick();
        }
        ProjectViewCommandC2SPacket failed = lastCommand();
        assertEquals(ProjectViewAction.OPEN, failed.action());
        int beforeError = sent.size();
        for (int tick = 0; tick < 10; tick++) client.tick();
        assertEquals(beforeError, sent.size(), "an in-flight refresh must not be duplicated");

        client.onPacket(connection, 1, ProjectViewPackets.error(PROJECT, failed.requestId(),
                failed.viewId(), failed.generation(), ProjectViewAction.OPEN, "not ready"));
        int afterError = sent.size();
        for (int tick = 0; tick < ProjectViewClient.WAREHOUSE_RETRY_INTERVAL_TICKS - 1; tick++) {
            client.tick();
        }
        assertEquals(afterError, sent.size());
        client.tick();
        assertEquals(ProjectViewAction.OPEN, lastCommand().action());
        assertTrue(lastCommand().requestId() != failed.requestId());

        client.setPickup("project", false);
        int afterDisable = sent.size();
        for (int tick = 0; tick < ProjectViewClient.OPERATION_TIMEOUT_TICKS * 2; tick++) client.tick();
        assertEquals(afterDisable, sent.size(), "disabled pickup must cancel every pending retry");
    }

    @Test
    void ordinaryGuiAndIdempotentCallsDoNotCancelWarehouseRetry() {
        ProjectViewCommandC2SPacket initial = openProjectWithPickup();
        unavailable(initial, 1);
        client.setPickup("project", true);
        client.openGui("project");
        client.closeGui("project");
        assertEquals(-1, client.refreshProject("other"));

        for (int tick = 0; tick < ProjectViewClient.WAREHOUSE_RETRY_INTERVAL_TICKS; tick++) {
            client.tick();
        }
        ProjectViewCommandC2SPacket refresh = lastCommand();
        assertEquals(ProjectViewAction.OPEN, refresh.action());
        assertEquals(refresh.requestId(), client.openProject("project", ProjectInterestLeases.BASE_MASK));
        int afterDuplicate = sent.size();
        for (int tick = 0; tick < 20; tick++) client.tick();
        assertEquals(afterDuplicate, sent.size(), "joining the same pending refresh must not duplicate it");
    }

    @Test
    void repeatedUnavailableDoesNotPostponeRetryAndDisconnectCancelsIt() {
        ProjectViewCommandC2SPacket initial = openProjectWithPickup();
        unavailable(initial, 1);
        for (int tick = 0; tick < 20; tick++) client.tick();
        client.onPacket(connection, 1, ProjectViewPackets.error(PROJECT, 0,
                initial.viewId(), initial.generation(), ProjectViewAction.NONE, "unrelated read failure"));
        unavailable(initial, 2);
        for (int tick = 0; tick < 19; tick++) client.tick();
        assertEquals(1, countOpenCommands(), "a repeated failure must not reset the delay");
        client.tick();
        assertEquals(2, countOpenCommands());

        client.close();
        int afterClose = sent.size();
        for (int tick = 0; tick < ProjectViewClient.OPERATION_TIMEOUT_TICKS * 2; tick++) client.tick();
        assertEquals(afterClose, sent.size(), "a disconnected client must never retry");
    }

    @Test
    void unansweredWarehouseRefreshTimesOutAndStartsOneLaterAttempt() {
        ProjectViewCommandC2SPacket initial = openProjectWithPickup();
        unavailable(initial, 1);
        for (int tick = 0; tick < ProjectViewClient.WAREHOUSE_RETRY_INTERVAL_TICKS; tick++) {
            client.tick();
        }
        ProjectViewCommandC2SPacket timedOut = lastCommand();
        for (int tick = 0; tick < ProjectViewClient.OPERATION_TIMEOUT_TICKS; tick++) client.tick();
        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast).anyMatch(packet ->
                packet.action() == ProjectViewAction.CLOSE && packet.viewId() == timedOut.viewId()
                        && packet.generation() == timedOut.generation()),
                "a timed-out refresh must close its abandoned candidate");

        int beforeRetry = sent.size();
        for (int tick = 0; tick < ProjectViewClient.WAREHOUSE_RETRY_INTERVAL_TICKS - 1; tick++) {
            client.tick();
        }
        assertEquals(beforeRetry, sent.size());
        client.tick();
        assertEquals(ProjectViewAction.OPEN, lastCommand().action());
        assertTrue(lastCommand().requestId() != timedOut.requestId());
    }

    private ProjectViewCommandC2SPacket openProjectWithPickup() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket open = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, open.requestId(),
                open.viewId(), open.generation(), UUID.randomUUID()));
        client.setPickup("project", true);
        return open;
    }

    private void unavailable(ProjectViewCommandC2SPacket open, long sequence) {
        client.onPacket(connection, 1, ProjectViewPackets.warehouseUnavailable(PROJECT,
                open.viewId(), open.generation(), sequence));
        assertTrue(client.projectStore().orElseThrow().warehouseUnavailable());
    }

    private long countOpenCommands() {
        return sent.stream().map(ProjectViewCommandC2SPacket.class::cast)
                .filter(packet -> packet.action() == ProjectViewAction.OPEN).count();
    }

    @Test
    void previewKeepsActiveConsumersUntilExplicitPromotion() {
        AtomicInteger activeChanges = new AtomicInteger();
        client.setActiveProjectListener(projectId -> activeChanges.incrementAndGet());
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket active = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, active.requestId(),
                active.viewId(), active.generation(), UUID.randomUUID()));
        client.openGui("project");
        client.setPickup("project", true);
        assertEquals(1, activeChanges.get());

        long request = client.openPreview("other", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket preview = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, request,
                preview.viewId(), preview.generation(), UUID.randomUUID()));

        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertEquals(OTHER, client.previewStore().orElseThrow().scope());
        assertEquals(1, activeChanges.get());
        assertEquals(-1, client.areaConfig(OTHER, 0, "LIST", Optional.empty()));
        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast)
                .noneMatch(packet -> packet.action() == ProjectViewAction.CLOSE));

        assertTrue(client.promotePreview());
        assertEquals(OTHER, client.projectStore().orElseThrow().scope());
        assertTrue(client.previewStore().isEmpty());
        assertEquals(2, activeChanges.get());
        assertTrue((client.desiredMask() & InterestKind.WAREHOUSE_CONTENTS.bit()) != 0);
        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast).anyMatch(packet ->
                packet.action() == ProjectViewAction.CLOSE && packet.scope().equals(PROJECT)
                        && packet.viewId() == active.viewId()
                        && packet.generation() == active.generation()));
    }

    @Test
    void closingPreviewClosesOnlyItsOwnGeneration() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket active = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, active.requestId(),
                active.viewId(), active.generation(), UUID.randomUUID()));
        long request = client.openPreview("other", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket preview = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, request,
                preview.viewId(), preview.generation(), UUID.randomUUID()));

        assertTrue(client.closePreview(true));

        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertTrue(client.previewStore().isEmpty());
        assertEquals(ProjectViewAction.CLOSE, lastCommand().action());
        assertEquals(OTHER, lastCommand().scope());
        assertEquals(preview.generation(), lastCommand().generation());
        assertTrue(sent.stream().map(ProjectViewCommandC2SPacket.class::cast).noneMatch(packet ->
                packet.action() == ProjectViewAction.CLOSE && packet.scope().equals(PROJECT)));
    }

    @Test
    void refreshingActiveProjectDoesNotCancelPreview() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket active = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, active.requestId(),
                active.viewId(), active.generation(), UUID.randomUUID()));
        long previewRequest = client.openPreview("other", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket preview = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, previewRequest,
                preview.viewId(), preview.generation(), UUID.randomUUID()));

        long refresh = client.refreshProject("project");
        ProjectViewCommandC2SPacket replacement = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, refresh,
                replacement.viewId(), replacement.generation(), UUID.randomUUID()));

        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertEquals(OTHER, client.previewStore().orElseThrow().scope());
    }

    @Test
    void directEditorClosesSameScopePreviewBeforeActivatingIt() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket active = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, active.requestId(),
                active.viewId(), active.generation(), UUID.randomUUID()));
        long previewRequest = client.openPreview("other", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket preview = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, previewRequest,
                preview.viewId(), preview.generation(), UUID.randomUUID()));

        client.openEditor("other");
        assertTrue(client.previewStore().isEmpty());
        ProjectViewCommandC2SPacket editor = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, editor.requestId(),
                editor.viewId(), editor.generation(), UUID.randomUUID()));

        assertEquals(OTHER, client.projectStore().orElseThrow().scope());
        assertTrue(client.areaConfig(OTHER, 0, "LIST", Optional.empty()) > 0);
    }

    @Test
    void promotionWaitsForAnInFlightActiveRefreshInsteadOfStealingIt() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket active = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, active.requestId(),
                active.viewId(), active.generation(), UUID.randomUUID()));
        long previewRequest = client.openPreview("other", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket preview = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, previewRequest,
                preview.viewId(), preview.generation(), UUID.randomUUID()));
        long refresh = client.refreshProject("project");
        ProjectViewCommandC2SPacket replacement = lastCommand();

        assertFalse(client.promotePreview());
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, refresh,
                replacement.viewId(), replacement.generation(), UUID.randomUUID()));

        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertEquals(OTHER, client.previewStore().orElseThrow().scope());
        assertTrue(client.promotePreview());
        assertEquals(OTHER, client.projectStore().orElseThrow().scope());
    }

    @Test
    void failedAndTimedOutPreviewsKeepActiveProjectAndRejectLateReceipts() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket active = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, active.requestId(),
                active.viewId(), active.generation(), UUID.randomUUID()));
        AtomicInteger failures = new AtomicInteger();
        client.setPreviewFailedListener(message -> failures.incrementAndGet());
        long failedRequest = client.openPreview("other", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket failed = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.error(OTHER, failedRequest,
                failed.viewId(), failed.generation(), ProjectViewAction.OPEN, "denied"));

        assertEquals(1, failures.get());
        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertTrue(client.previewStore().isEmpty());
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, failedRequest,
                failed.viewId(), failed.generation(), UUID.randomUUID()));
        assertTrue(client.previewStore().isEmpty());

        client.openPreview("other", ProjectInterestLeases.BASE_MASK);
        for (int tick = 0; tick < ProjectViewClient.OPERATION_TIMEOUT_TICKS; tick++) client.tick();
        assertEquals(2, failures.get());
        assertEquals(PROJECT, client.projectStore().orElseThrow().scope());
        assertTrue(client.previewProjectId().isEmpty());
    }

    @Test
    void deletingActiveProjectDoesNotDiscardConfirmedPreview() {
        client.openProject("project", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket active = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(PROJECT, active.requestId(),
                active.viewId(), active.generation(), UUID.randomUUID()));
        long request = client.openPreview("other", ProjectInterestLeases.BASE_MASK);
        ProjectViewCommandC2SPacket preview = lastCommand();
        client.onPacket(connection, 1, ProjectViewPackets.opened(OTHER, request,
                preview.viewId(), preview.generation(), UUID.randomUUID()));

        client.onPacket(connection, 1, ProjectViewPackets.deleted(PROJECT,
                active.viewId(), active.generation()));

        assertTrue(client.projectStore().isEmpty());
        assertEquals(OTHER, client.previewStore().orElseThrow().scope());
    }

    /**
     * 已删除的静态 join/discard/disconnect 入口在生产中没有调用方；当前视图只能来自
     * {@link ClientSessionManager} 持有的连接会话，重连后必须换成新会话的实例。
     */
    @Test
    void currentViewComesFromTheLiveConnectionSession() {
        ClientSessionManager.resetForTesting();
        try {
            assertTrue(ProjectViewClient.current().isEmpty(), "无会话时不得暴露可读写的当前视图");

            ClientConnectionSession first = ClientSessionManager.join(new Object(), payload -> {});
            assertSame(first.projectView(), ProjectViewClient.current().orElseThrow(),
                    "current 必须来自当前连接的会话");

            ClientConnectionSession replacement = ClientSessionManager.join(new Object(), payload -> {});
            assertSame(replacement.projectView(), ProjectViewClient.current().orElseThrow(),
                    "重连后 current 必须换成新会话的视图");
            assertNotSame(first.projectView(), ProjectViewClient.current().orElseThrow(),
                    "旧会话视图不得继续作为当前视图");
        } finally {
            ClientSessionManager.resetForTesting();
        }
    }

    private ProjectViewCommandC2SPacket lastCommand() {
        return (ProjectViewCommandC2SPacket) sent.getLast();
    }

    private static CollaborationOutcome outcome(CollaborationOutcome.Action action) {
        return new CollaborationOutcome(action, CollaborationOutcome.Status.APPLIED, "project", 1);
    }

    private static ProjectProgressSnapshot snapshot(long sequence) {
        return new ProjectProgressSnapshot("project", "Project", 1, 1, sequence,
                true, true, false, List.of(), List.of());
    }
}
