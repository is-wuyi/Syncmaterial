package net.syncmaterial.syncmaterial.network;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaCatalog;
import net.syncmaterial.syncmaterial.core.AreaDefinition;
import net.syncmaterial.syncmaterial.core.AreaInventoryView;
import net.syncmaterial.syncmaterial.core.AreaInventoryWarning;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.core.ClaimSnapshot;
import net.syncmaterial.syncmaterial.core.ContainerKey;
import net.syncmaterial.syncmaterial.core.ContainerObservation;
import net.syncmaterial.syncmaterial.core.CollaborationOutcome;
import net.syncmaterial.syncmaterial.core.MaterialSnapshot;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.ProjectSnapshot;
import net.syncmaterial.syncmaterial.core.ProjectState;
import net.syncmaterial.syncmaterial.server.area.AreaScanService;
import net.syncmaterial.syncmaterial.server.runtime.MaterialCatalogTracker;
import net.syncmaterial.syncmaterial.server.runtime.ProjectProgressRead;
import net.syncmaterial.syncmaterial.server.runtime.ProjectInterestRegistry;
import net.syncmaterial.syncmaterial.server.runtime.ProjectViewTracker;
import net.syncmaterial.syncmaterial.server.runtime.OnlineInventorySnapshot;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;
import net.syncmaterial.syncmaterial.server.runtime.CollaborationService;
import net.syncmaterial.syncmaterial.server.runtime.TeamManagementService;
import net.syncmaterial.syncmaterial.server.runtime.TeamRequestTracker;
import net.syncmaterial.syncmaterial.core.TeamState;
import net.syncmaterial.syncmaterial.server.storage.SqliteProjectStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FoundationNetworkAdapterTest {
    private static final String PROJECT = "foundation-network";
    private final UUID playerId = UUID.randomUUID();
    private final List<CustomPacketPayload> packets = new ArrayList<>();
    private final Map<CustomPacketPayload.Type<?>, ServerPlayNetworking.PlayPayloadHandler<?>> handlers = new HashMap<>();
    private MockedStatic<ServerPlayNetworking> networking;
    private MockedStatic<ServerRuntimeRegistry> registry;
    private ServerPlayer player;
    private MinecraftServer server;
    private ServerRuntime runtime;
    private SqliteProjectStore store;
    private TeamManagementService teams;
    private CollaborationService collaboration;
    private AreaScanService areas;
    private ProjectViewTracker views;
    private ProjectInterestRegistry interests;
    private ServerPlayNetworking.Context context;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        net.syncmaterial.syncmaterial.TestGameBootstrap.bindDataComponents();
    }

    @BeforeEach
    void setUp() {
        player = mock(ServerPlayer.class);
        player.connection = mock(ServerGamePacketListenerImpl.class);
        when(player.getUUID()).thenReturn(playerId);
        when(player.getName()).thenReturn(Component.literal("Player"));
        ServerLevel world = mock(ServerLevel.class);
        when(world.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        when(player.level()).thenReturn(world);
        server = mock(MinecraftServer.class);
        PlayerList players = mock(PlayerList.class);
        when(server.getPlayerList()).thenReturn(players);
        when(players.getPlayer(playerId)).thenReturn(player);
        when(players.getPlayers()).thenReturn(List.of(player));
        doAnswer(invocation -> {
            ((Runnable) invocation.getArgument(0)).run();
            return null;
        }).when(server).execute(any(Runnable.class));
        store = mock(SqliteProjectStore.class);
        runtime = mock(ServerRuntime.class);
        when(runtime.store()).thenReturn(store);
        teams = mock(TeamManagementService.class);
        when(runtime.teams()).thenReturn(teams);
        collaboration = mock(CollaborationService.class);
        when(runtime.collaboration()).thenReturn(collaboration);
        when(runtime.teamRequests()).thenReturn(new TeamRequestTracker());
        when(teams.reconcile(any(PlayerIdentity.class))).thenReturn(CompletableFuture.completedFuture(null));
        when(teams.state(PROJECT)).thenReturn(CompletableFuture.completedFuture(
                Optional.of(new TeamState(PROJECT, owner(), List.of(), true))));
        when(runtime.isOpen()).thenReturn(true);
        when(runtime.connection(playerId)).thenReturn(1L);
        interests = new ProjectInterestRegistry();
        views = new ProjectViewTracker(interests);
        when(runtime.views()).thenReturn(views);
        when(runtime.isMaterialSnapshotCurrent(any(ProjectSnapshot.class))).thenReturn(true);
        when(runtime.catalogs()).thenReturn(new MaterialCatalogTracker());
        when(runtime.subscribers(PROJECT)).thenReturn(Set.of(playerId));
        areas = mock(AreaScanService.class);
        when(runtime.areas()).thenReturn(areas);
        when(areas.refreshConfiguration()).thenReturn(CompletableFuture.completedFuture(null));
        when(areas.isInventoryCurrent(eq(PROJECT), any(AreaInventoryView.class))).thenReturn(true);
        catalog(List.of());
        context = mock(ServerPlayNetworking.Context.class);
        when(context.server()).thenReturn(server);
        when(context.player()).thenReturn(player);
        registry = mockStatic(ServerRuntimeRegistry.class);
        registry.when(() -> ServerRuntimeRegistry.get(server)).thenReturn(runtime);
        networking = mockStatic(ServerPlayNetworking.class);
        networking.when(() -> ServerPlayNetworking.registerGlobalReceiver(any(), any())).thenAnswer(invocation -> {
            handlers.put(invocation.getArgument(0), invocation.getArgument(1));
            return true;
        });
        networking.when(() -> ServerPlayNetworking.send(eq(player), any())).thenAnswer(invocation -> {
            packets.add(invocation.getArgument(1));
            return null;
        });
        when(world.getServer()).thenReturn(server);
        ProtocolHandshake.registerServer(server);
        ProtocolHandshake.recordHandshake(server, player, ProtocolVersion.CURRENT, "test");
        FoundationNetworkAdapter.register();
        snapshot("Original", "hash", 1, 64);
    }

    @AfterEach
    void tearDown() {
        FoundationNetworkAdapter.close(runtime);
        networking.close();
        registry.close();
        ProtocolHandshake.clear(server);
        views.close();
        interests.close();
    }

    @Test
    void protocolOneGetsNoNewPacketAndNoSpuriousFirstUpdateNotice() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        requestMaterials();
        assertTrue(packets.stream().anyMatch(MaterialStatsResponseS2CPacket.class::isInstance));
        assertTrue(packets.stream().noneMatch(MaterialCatalogUpdateS2CPacket.class::isInstance));
        clearInvocations(player);
        FoundationNetworkAdapter.broadcast(server, PROJECT);
        verify(player, never()).sendSystemMessage(any(Component.class));
        snapshot("Renamed", "hash", 1, 64);
        FoundationNetworkAdapter.broadcast(server, PROJECT);
        verify(player).sendSystemMessage(argThat(message -> message.getString().contains("重新打开")));
        assertTrue(packets.stream().noneMatch(MaterialCatalogUpdateS2CPacket.class::isInstance));
    }

    @Test
    void protocolTwoGetsInitialCatalogAndSameHashRenameInPlace() {
        ProtocolHandshake.recordHandshake(server, player, 2, "protocol-two");
        requestMaterials();
        var initial = packets.stream().filter(MaterialCatalogUpdateS2CPacket.class::isInstance)
                .map(MaterialCatalogUpdateS2CPacket.class::cast).findFirst().orElseThrow();
        assertEquals("Original", initial.schematicName());
        packets.clear();
        FoundationNetworkAdapter.broadcast(server, PROJECT);
        assertTrue(packets.stream().noneMatch(MaterialCatalogUpdateS2CPacket.class::isInstance));
        snapshot("Renamed", "hash", 1, 64);
        FoundationNetworkAdapter.broadcast(server, PROJECT);
        var update = packets.stream().filter(MaterialCatalogUpdateS2CPacket.class::isInstance)
                .map(MaterialCatalogUpdateS2CPacket.class::cast).findFirst().orElseThrow();
        assertEquals("Renamed", update.schematicName());
        assertTrue(update.revision() > initial.revision());
        assertTrue(packets.stream().noneMatch(MaterialStatsResponseS2CPacket.class::isInstance));
    }

    @Test
    void unknownMaterialFailsWholeRequestRatherThanDroppingRequirements() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        var project = new ProjectSnapshot(PROJECT, "Unknown", "hash", owner(), true, List.of(),
                List.of(new MaterialSnapshot(1, "missing:item", 64)), 1);
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(
                Optional.of(progressRead(new ProjectState(project, List.of())))));
        requestMaterials();
        assertTrue(packets.isEmpty());
        verify(runtime, never()).subscribe(any(), any());
        verify(player, times(1)).sendSystemMessage(argThat(message -> message.getString().contains("无法识别")));
    }

    @Test
    void missingProjectFailsWithoutPacketsOrSubscriptionAndExplainsUncertainty() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        requestMaterials();
        assertTrue(packets.isEmpty());
        verify(runtime, never()).subscribe(any(), any());
        verify(player, times(1)).sendSystemMessage(argThat(message ->
                message.getString().contains("项目不存在或尚未就绪")));
    }

    @Test
    void missingTeamStateUsesTheSameTruthfulFailureFeedback() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        when(teams.state(PROJECT)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        requestMaterials();
        assertTrue(packets.isEmpty());
        verify(runtime, never()).subscribe(any(), any());
        verify(player, times(1)).sendSystemMessage(argThat(message ->
                message.getString().contains("项目不存在或尚未就绪")));
    }

    @Test
    void unrepresentableMaterialCountFailsBeforeSubscribing() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        var project = new ProjectSnapshot(PROJECT, "Overflow", "hash", owner(), true, List.of(),
                List.of(new MaterialSnapshot(1, "minecraft:stone", (long) Integer.MAX_VALUE + 1)), 1);
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(
                Optional.of(progressRead(new ProjectState(project, List.of())))));
        requestMaterials();
        assertTrue(packets.isEmpty());
        verify(runtime, never()).subscribe(any(), any());
        verify(player, times(1)).sendSystemMessage(argThat(message ->
                message.getString().contains("超出旧客户端可表示范围")));
    }

    @Test
    void oldConnectionQueryCannotMarkReconnectedPlayersCatalogAsSent() {
        var pending = new CompletableFuture<Optional<ProjectProgressRead>>();
        when(runtime.readProgress(PROJECT)).thenReturn(pending);
        requestMaterials();
        when(runtime.connection(playerId)).thenReturn(2L);
        var project = new ProjectSnapshot(PROJECT, "Original", "hash", owner(), true, List.of(),
                List.of(new MaterialSnapshot(1, "minecraft:stone", 64)), 1);
        pending.complete(Optional.of(progressRead(new ProjectState(project, List.of()))));
        assertTrue(packets.isEmpty());
        assertTrue(runtime.catalogs().changed(playerId, 2L, project).isPresent());
        verify(runtime, never()).subscribe(any(), any());
    }

    @Test
    void staleSnapshotIsRejectedBeforeSendingOrSubscribing() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        when(runtime.isMaterialSnapshotCurrent(any(ProjectSnapshot.class))).thenReturn(false);
        requestMaterials();
        assertTrue(packets.isEmpty());
        verify(runtime, never()).subscribe(any(), any());
        verify(player, times(1)).sendSystemMessage(argThat(message -> message.getString().contains("统计已过期")));
    }

    @Test
    void materialIntentChangedBeforeServerDeliveryRejectsPreviouslyReadSnapshot() {
        List<Runnable> callbacks = new ArrayList<>();
        doAnswer(invocation -> {
            callbacks.add(invocation.getArgument(0));
            return null;
        }).when(server).execute(any(Runnable.class));
        requestMaterials();
        when(runtime.isMaterialSnapshotCurrent(any(ProjectSnapshot.class))).thenReturn(false);
        List.copyOf(callbacks).forEach(Runnable::run);
        assertTrue(packets.isEmpty());
        verify(runtime, never()).subscribe(any(), any());
        verify(player).sendSystemMessage(argThat(message -> message.getString().contains("统计已过期")));
    }

    @Test
    void staleSnapshotCannotPublishCatalogOrCollaborationStatus() {
        requestMaterials();
        packets.clear();
        when(runtime.isMaterialSnapshotCurrent(any(ProjectSnapshot.class))).thenReturn(false);
        FoundationNetworkAdapter.broadcast(server, PROJECT);
        assertTrue(packets.isEmpty());
    }

    @Test
    void rejectedAtomicJoinDoesNotReportInitialInventorySeparately() {
        when(collaboration.join(eq(PROJECT), eq(1), any(PlayerIdentity.class), anyMap()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("材料统计已过期")));
        receive(JoinCollaborationC2SPacket.ID, new JoinCollaborationC2SPacket(PROJECT, 1, Map.of(1, 32)));
        verify(store, never()).join(anyString(), anyInt(), any(PlayerIdentity.class));
        verify(runtime, never()).reportInventory(anyString(), anyInt(), any(PlayerIdentity.class), anyLong());
        verify(collaboration).join(eq(PROJECT), eq(1), any(PlayerIdentity.class), eq(Map.of(1, 32L)));
        verify(player).sendSystemMessage(any(Component.class));
        assertTrue(packets.isEmpty());
    }

    @Test
    void currentSnapshotJoinsAndReportsInitialInventoryInOneOperation() {
        when(collaboration.join(eq(PROJECT), eq(1), any(PlayerIdentity.class), anyMap()))
                .thenReturn(CompletableFuture.completedFuture(new CollaborationOutcome(
                        CollaborationOutcome.Action.JOIN, CollaborationOutcome.Status.APPLIED, PROJECT, 1)));
        receive(JoinCollaborationC2SPacket.ID, new JoinCollaborationC2SPacket(PROJECT, 1, Map.of(1, 32)));
        verify(collaboration).join(eq(PROJECT), eq(1), any(PlayerIdentity.class), eq(Map.of(1, 32L)));
        verify(store, never()).join(anyString(), anyInt(), any(PlayerIdentity.class));
        verify(runtime, never()).reportInventory(anyString(), anyInt(), any(PlayerIdentity.class), anyLong());
        verify(runtime, never()).requestBroadcast(PROJECT);
    }

    @Test
    void nameOnlyClaimAndObservedUuidClaimOnSameMaterialDoNotCrashStatus() {
        UUID online = UUID.randomUUID();
        var project = new ProjectSnapshot(PROJECT, "Original", "hash", owner(), true, List.of(),
                List.of(new MaterialSnapshot(1, "minecraft:stone", 64)), 1);
        var state = new ProjectState(project,
                List.of(new ClaimSnapshot(1, new PlayerIdentity(null, "Offline")),
                        new ClaimSnapshot(1, new PlayerIdentity(online, "Online"))),
                new AreaInventoryView(Map.of(), Map.of(), List.of(), true, false, 1));
        var observations = new OnlineInventorySnapshot(PROJECT, 0,
                Map.of(online, 1L), Map.of(1, Map.of(online, 4L)));
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(
                Optional.of(new ProjectProgressRead(state, observations, 1))));

        requestMaterials();

        var status = packets.stream().filter(CollaborationStatusS2CPacket.class::isInstance)
                .map(CollaborationStatusS2CPacket.class::cast).findFirst().orElseThrow();
        assertEquals(2, status.participants().size());
        assertEquals(0, status.participants().stream()
                .filter(participant -> participant.playerName().equals("Offline"))
                .findFirst().orElseThrow().count());
        assertEquals(4, status.participants().stream()
                .filter(participant -> participant.playerName().equals("Online"))
                .findFirst().orElseThrow().count());
        assertTrue(packets.stream().anyMatch(MaterialStatsResponseS2CPacket.class::isInstance));
        verify(player, never()).sendSystemMessage(any(Component.class));
    }

    @Test
    void closeDropsDeliveryStateExplicitlyRatherThanRelyingOnGarbageCollection() {
        var before = FoundationNetworkAdapter.delivery(runtime);
        FoundationNetworkAdapter.close(runtime);
        assertNotSame(before, FoundationNetworkAdapter.delivery(runtime));
    }

    @Test
    void areaListReturnsRealConfigurationAndClearableOverlapWarning() {
        var first = area(1, AreaKind.STAGING_AREA, "First", 0, 2);
        var second = area(2, AreaKind.STAGING_AREA, "Second", 1, 3);
        catalog(List.of(first, second));
        receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket(PROJECT, "LIST", -1, Optional.empty()));
        var response = packets.stream().filter(StagingAreaConfigResponseS2CPacket.class::isInstance)
                .map(StagingAreaConfigResponseS2CPacket.class::cast).findFirst().orElseThrow();
        assertTrue(response.success());
        assertEquals(2, response.areas().size());
        assertEquals(AreaOverlapStatus.MESSAGE_KEY, response.message());
        packets.clear();
        catalog(List.of(first));
        receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket(PROJECT, "LIST", -1, Optional.empty()));
        response = packets.stream().filter(StagingAreaConfigResponseS2CPacket.class::isInstance)
                .map(StagingAreaConfigResponseS2CPacket.class::cast).findFirst().orElseThrow();
        assertTrue(response.message().isEmpty());
    }

    @Test
    void realEffectiveTotalsAreSentInLegacyAndAuthoritativeViews() {
        inventory(new AreaInventoryView(Map.of("minecraft:stone", 32L), Map.of("minecraft:stone", 16L),
                List.of(), true, true, 1));
        requestMaterials();
        var status = packets.stream().filter(CollaborationStatusS2CPacket.class::isInstance)
                .map(CollaborationStatusS2CPacket.class::cast).findFirst().orElseThrow();
        assertEquals(32, status.stagingCount());
        assertEquals(16, status.warehouseCount());
        assertTrue(status.freshnessInfo().isEmpty());
        var authoritative = packets.stream().filter(AreaInventorySnapshotS2CPacket.class::isInstance)
                .map(AreaInventorySnapshotS2CPacket.class::cast).findFirst().orElseThrow();
        assertTrue(authoritative.known());
        assertEquals(List.of(new AreaInventorySnapshotS2CPacket.MaterialInventory(1, 32, 16)), authoritative.materials());
        var catalog = packets.stream().filter(MaterialCatalogUpdateS2CPacket.class::isInstance)
                .map(MaterialCatalogUpdateS2CPacket.class::cast).findFirst().orElseThrow();
        assertEquals(catalog.revision(), authoritative.catalogRevision());
        assertTrue(packets.indexOf(authoritative) > packets.indexOf(catalog));
    }

    @Test
    void protocolTwoNeverReceivesNewAreaPacketButTotalsStayDeduped() {
        ProtocolHandshake.recordHandshake(server, player, 2, "protocol-two");
        inventory(new AreaInventoryView(Map.of("minecraft:stone", 32L), Map.of("minecraft:stone", 0L),
                List.of(), true, true, 1));
        requestMaterials();
        assertTrue(packets.stream().noneMatch(AreaInventorySnapshotS2CPacket.class::isInstance));
        var status = packets.stream().filter(CollaborationStatusS2CPacket.class::isInstance)
                .map(CollaborationStatusS2CPacket.class::cast).findFirst().orElseThrow();
        assertEquals(32, status.stagingCount());
        assertEquals(0, status.warehouseCount());
        verify(player).sendSystemMessage(argThat(message -> message.getString().contains("更新客户端")));
    }

    @Test
    void pendingWorldChangeCannotPublishReadyFromOlderCommittedView() {
        inventory(new AreaInventoryView(Map.of("minecraft:stone", 64L), Map.of(), List.of(), true, false, 1));
        when(areas.isInventoryCurrent(eq(PROJECT), any(AreaInventoryView.class))).thenReturn(false);
        requestMaterials();
        var packet = packets.stream().filter(AreaInventorySnapshotS2CPacket.class::isInstance)
                .map(AreaInventorySnapshotS2CPacket.class::cast).findFirst().orElseThrow();
        assertFalse(packet.known());
        assertFalse(packet.freshnessInfo().isEmpty());
        assertEquals(64, packet.materials().get(0).stagingCount());
    }

    @Test
    void staleAreaRetainsCountsAndWarningsWithoutReadyClaim() {
        inventory(new AreaInventoryView(Map.of("minecraft:stone", 32L), Map.of(),
                List.of(new AreaInventoryWarning(AreaKind.STAGING_AREA, 1, "Area", "区块已卸载，库存可能过期")), false, false, 1));
        requestMaterials();
        var packet = packets.stream().filter(AreaInventorySnapshotS2CPacket.class::isInstance)
                .map(AreaInventorySnapshotS2CPacket.class::cast).findFirst().orElseThrow();
        assertFalse(packet.known());
        assertEquals(32, packet.materials().get(0).stagingCount());
        assertEquals("区块已卸载，库存可能过期", packet.freshnessInfo().get(0).status());
    }

    @Test
    void invalidOrCrossProjectAreaUpdateReportsFailureWithOriginalAction() {
        catalog(List.of(area(1, AreaKind.STAGING_AREA, "Only", 0, 2)));
        receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket(PROJECT, "UPDATE", 2,
                Optional.of(new StagingAreaConfigC2SPacket.AreaData("Wrong", 0, 0, 0, 1, 1, 1, Optional.empty()))));
        var packet = (StagingAreaConfigResponseS2CPacket) packets.get(0);
        assertFalse(packet.success());
        assertEquals("UPDATE", packet.action());
        verify(store, never()).updateArea(any(), any(), anyInt(), any(AreaSpec.class));
    }

    @Test
    void missingAreaDataDoesNotThrowOrReportSuccess() {
        receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket(PROJECT, "ADD", -1, Optional.empty()));
        var packet = (StagingAreaConfigResponseS2CPacket) packets.get(0);
        assertFalse(packet.success());
        assertEquals("ADD", packet.action());
        verify(store, never()).addArea(any(), any(), any(AreaSpec.class));
    }

    @Test
    void unknownProjectAreaListIsExplicitFailure() {
        when(store.areaCatalog()).thenReturn(CompletableFuture.completedFuture(new AreaCatalog(List.of(), Map.of(), Map.of(), 1)));
        receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket(PROJECT, "LIST", -1, Optional.empty()));
        assertFalse(((StagingAreaConfigResponseS2CPacket) packets.get(0)).success());
    }

    @Test
    void globalWarehouseListRemainsOpenWithoutProject() {
        catalog(List.of(area(1, AreaKind.WAREHOUSE, "Global", 0, 1)));
        receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket("", "LIST_WAREHOUSES", -1, Optional.empty()));
        var packet = packets.stream().filter(StagingAreaConfigResponseS2CPacket.class::isInstance)
                .map(StagingAreaConfigResponseS2CPacket.class::cast).findFirst().orElseThrow();
        assertTrue(packet.success());
        assertEquals(1, packet.areas().size());
        assertEquals("", packet.schematicId());
    }

    @Test
    void unhandshakedRequestsReceiveNoAreaOrInventoryPackets() {
        ProtocolHandshake.remove(player);
        requestMaterials();
        receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket("", "LIST_WAREHOUSES", -1, Optional.empty()));
        assertTrue(packets.isEmpty());
        verify(store, never()).snapshot(anyString());
        verify(store, never()).areaCatalog();
    }

    @Test
    void validAreaMutationUsesStoreAndRefreshesConfigurationWithoutOwnerGate() {
        var added = area(1, AreaKind.STAGING_AREA, "New", 0, 1);
        when(store.addArea(eq(PROJECT), eq(AreaKind.STAGING_AREA), any(AreaSpec.class)))
                .thenReturn(CompletableFuture.completedFuture(added));
        when(store.areaCatalog()).thenReturn(CompletableFuture.completedFuture(new AreaCatalog(List.of(), Map.of(), Map.of(PROJECT, "Original"), 1)))
                .thenReturn(CompletableFuture.completedFuture(new AreaCatalog(List.of(added), Map.of(), Map.of(PROJECT, "Original"), 2)));
        receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket(PROJECT, "ADD", -1,
                Optional.of(new StagingAreaConfigC2SPacket.AreaData("New", 0, 0, 0, 1, 2, 1,
                        Optional.of("minecraft:overworld")))));
        verify(store).addArea(eq(PROJECT), eq(AreaKind.STAGING_AREA), any(AreaSpec.class));
        verify(areas).refreshConfiguration();
        assertTrue(packets.stream().anyMatch(packet -> packet instanceof StagingAreaConfigResponseS2CPacket response
                && response.success() && response.action().equals("LIST") && response.areas().size() == 1));
        verify(runtime).requestBroadcast(PROJECT);
    }

    @Test
    void committedAreaChangeStillPublishesAfterTheInitiatorDisconnects() {
        var pending = new CompletableFuture<AreaDefinition>();
        var added = area(1, AreaKind.STAGING_AREA, "New", 0, 1);
        when(store.addArea(eq(PROJECT), eq(AreaKind.STAGING_AREA), any(AreaSpec.class))).thenReturn(pending);
        when(store.areaCatalog()).thenReturn(CompletableFuture.completedFuture(new AreaCatalog(List.of(), Map.of(), Map.of(PROJECT, "Original"), 1)))
                .thenReturn(CompletableFuture.completedFuture(new AreaCatalog(List.of(added), Map.of(), Map.of(PROJECT, "Original"), 2)));
        UUID observerId = UUID.randomUUID();
        ServerPlayer observer = mock(ServerPlayer.class);
        observer.connection = mock(ServerGamePacketListenerImpl.class);
        when(observer.getUUID()).thenReturn(observerId);
        when(observer.getName()).thenReturn(Component.literal("Observer"));
        ServerLevel playerLevel = player.level();
        when(observer.level()).thenReturn(playerLevel);
        when(runtime.connection(observerId)).thenReturn(2L);
        when(runtime.subscribers(PROJECT)).thenReturn(Set.of(observerId));
        when(server.getPlayerList().getPlayer(observerId)).thenReturn(observer);
        when(server.getPlayerList().getPlayers()).thenReturn(List.of(observer));
        ProtocolHandshake.recordHandshake(server, observer, ProtocolVersion.CURRENT, "test");
        try {
            receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket(PROJECT, "ADD", -1,
                    Optional.of(new StagingAreaConfigC2SPacket.AreaData("New", 0, 0, 0, 1, 2, 1,
                            Optional.of("minecraft:overworld")))));
            when(runtime.connection(playerId)).thenReturn(0L);
            when(server.getPlayerList().getPlayer(playerId)).thenReturn(null);
            ProtocolHandshake.remove(player);
            pending.complete(added);
            verify(runtime).requestBroadcast(PROJECT);
            networking.verify(() -> ServerPlayNetworking.send(eq(observer), argThat(packet ->
                    packet instanceof StagingAreaConfigResponseS2CPacket response && response.success()
                            && response.action().equals("LIST") && response.areas().size() == 1)));
            assertTrue(packets.isEmpty(), "the disconnected initiator must not receive its old response");
        } finally {
            ProtocolHandshake.remove(observer);
        }
    }

    @Test
    void executeContainsActionFailure() {
        assertDoesNotThrow(() -> FoundationNetworkAdapter.execute(server, runtime, () -> {
            throw new IllegalStateException("async failure");
        }));
    }

    @Test
    void rescanCompletesTruthfullyAndRequestsInventoryBroadcast() {
        when(areas.rescan(PROJECT)).thenReturn(CompletableFuture.completedFuture(
                new AreaScanService.RescanResult(true, "已刷新已加载区块；未加载部分保留缓存")));
        receive(RescanStagingAreaC2SPacket.ID, new RescanStagingAreaC2SPacket(PROJECT));
        var packet = (RescanStagingAreaResponseS2CPacket) packets.get(0);
        assertTrue(packet.success());
        assertTrue(packet.message().contains("未加载"));
        verify(areas).refreshConfiguration();
        verify(runtime).requestBroadcast(PROJECT);
    }

    @Test
    void rescanFailureDoesNotReportSuccess() {
        when(areas.rescan(PROJECT)).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("failed")));
        receive(RescanStagingAreaC2SPacket.ID, new RescanStagingAreaC2SPacket(PROJECT));
        assertFalse(((RescanStagingAreaResponseS2CPacket) packets.get(0)).success());
        verify(runtime, never()).requestBroadcast(PROJECT);
    }

    @Test
    void warehouseDetailsFilterDimensionAndDeduplicatePhysicalSources() {
        ServerLevel overworld = mock(ServerLevel.class);
        when(overworld.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        when(overworld.getServer()).thenReturn(server);
        when(player.level()).thenReturn(overworld);
        var key = new ContainerKey("minecraft:overworld", 1, 64, 1);
        when(store.warehouseContainersIfPresent(PROJECT, "minecraft:overworld"))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of(
                        new ContainerObservation(key, Map.of("minecraft:stone", 32L), ""),
                        new ContainerObservation(key, Map.of("minecraft:dirt", 16L), ""),
                        new ContainerObservation(new ContainerKey("minecraft:the_nether", 1, 64, 1), Map.of("minecraft:diamond", 8L), ""),
                        new ContainerObservation(new ContainerKey("minecraft:overworld", 2, 64, 2), Map.of(), "未打开的战利品容器")))));
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, true));
        var response = (WarehouseContainerResponseS2CPacket) packets.get(0);
        assertEquals(1, response.containers().size());
        assertEquals(Set.of("minecraft:stone", "minecraft:dirt"), Set.copyOf(response.containers().get(0).itemIds()));
        packets.clear();
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, false));
        assertTrue(((WarehouseContainerResponseS2CPacket) packets.get(0)).containers().isEmpty());
    }

    @Test
    void missingWarehouseProjectSendsInitialEmptySnapshotThenForgetsSubscription() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        String missing = "missing-project";
        when(store.warehouseContainersIfPresent(missing, "minecraft:overworld"))
                .thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(missing, true));

        var responses = packets.stream().filter(WarehouseContainerResponseS2CPacket.class::isInstance)
                .map(WarehouseContainerResponseS2CPacket.class::cast).toList();
        assertEquals(1, responses.size());
        assertTrue(responses.get(0).containers().isEmpty());
        assertFalse(FoundationNetworkAdapter.delivery(runtime).hasWarehouseSubscription(playerId, 1, missing));
    }

    @Test
    void missingWarehouseProjectDoesNotClearValidUnionAndIsForgotten() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        String missing = "missing-project";
        var observation = new ContainerObservation(new ContainerKey("minecraft:overworld", 3, 64, 3),
                Map.of("minecraft:stone", 32L), "");
        when(store.warehouseContainersIfPresent(PROJECT, "minecraft:overworld"))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of(observation))));
        when(store.warehouseContainersIfPresent(missing, "minecraft:overworld"))
                .thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, true));
        packets.clear();

        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(missing, true));

        var responses = packets.stream().filter(WarehouseContainerResponseS2CPacket.class::isInstance)
                .map(WarehouseContainerResponseS2CPacket.class::cast).toList();
        assertEquals(1, responses.size());
        assertEquals(1, responses.get(0).containers().size());
        assertEquals(3, responses.get(0).containers().get(0).posX());
        assertTrue(FoundationNetworkAdapter.delivery(runtime).hasWarehouseSubscription(playerId, 1, PROJECT));
        assertFalse(FoundationNetworkAdapter.delivery(runtime).hasWarehouseSubscription(playerId, 1, missing));
    }

    @Test
    void temporaryWarehouseReadFailureDoesNotUnsubscribeAnyProject() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        String failing = "temporarily-failing";
        when(store.warehouseContainersIfPresent(PROJECT, "minecraft:overworld"))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of())));
        when(store.warehouseContainersIfPresent(failing, "minecraft:overworld"))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("database unavailable")));
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, true));
        packets.clear();

        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(failing, true));

        var responses = packets.stream().filter(WarehouseContainerResponseS2CPacket.class::isInstance)
                .map(WarehouseContainerResponseS2CPacket.class::cast).toList();
        assertEquals(1, responses.size());
        assertTrue(responses.get(0).containers().isEmpty());
        assertTrue(FoundationNetworkAdapter.delivery(runtime).hasWarehouseSubscription(playerId, 1, PROJECT));
        assertTrue(FoundationNetworkAdapter.delivery(runtime).hasWarehouseSubscription(playerId, 1, failing));
    }

    @Test
    void deletingPickupOnlyProjectClearsSubscriptionAndPushesEmptySnapshot() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        when(runtime.subscribers(PROJECT)).thenReturn(Set.of());
        when(store.warehouseContainersIfPresent(PROJECT, "minecraft:overworld"))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of())));
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, true));
        packets.clear();
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));

        FoundationNetworkAdapter.broadcast(server, PROJECT);

        assertFalse(FoundationNetworkAdapter.delivery(runtime).hasWarehouseSubscription(playerId, 1, PROJECT));
        var responses = packets.stream().filter(WarehouseContainerResponseS2CPacket.class::isInstance)
                .map(WarehouseContainerResponseS2CPacket.class::cast).toList();
        assertEquals(1, responses.size());
        assertTrue(responses.get(0).containers().isEmpty());
    }

    @Test
    void lateDeletionCannotClearANewerPickupSubscription() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        when(runtime.subscribers(PROJECT)).thenReturn(Set.of());
        when(store.warehouseContainersIfPresent(PROJECT, "minecraft:overworld"))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of())));
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, true));
        var deletionRead = new CompletableFuture<Optional<ProjectProgressRead>>();
        when(runtime.readProgress(PROJECT)).thenReturn(deletionRead);
        FoundationNetworkAdapter.broadcast(server, PROJECT);
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, false));
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, true));
        packets.clear();

        deletionRead.complete(Optional.empty());

        assertTrue(FoundationNetworkAdapter.delivery(runtime).hasWarehouseSubscription(playerId, 1, PROJECT));
        assertTrue(packets.stream().noneMatch(WarehouseContainerResponseS2CPacket.class::isInstance));
    }

    @Test
    void warehouseReferenceAddPushesContainerSnapshotToExistingLegacySubscription() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        var warehouse = area(1, AreaKind.WAREHOUSE, "Global", 0, 4);
        var before = new AreaCatalog(List.of(warehouse), Map.of(), Map.of(PROJECT, "Original"), 1);
        var after = new AreaCatalog(List.of(warehouse), Map.of(PROJECT, Set.of(1)),
                Map.of(PROJECT, "Original"), 2);
        when(store.addWarehouseReference(PROJECT, 1)).thenReturn(CompletableFuture.completedFuture(true));
        when(store.areaCatalog()).thenReturn(CompletableFuture.completedFuture(before))
                .thenReturn(CompletableFuture.completedFuture(after));
        var observation = new ContainerObservation(new ContainerKey("minecraft:overworld", 1, 64, 1),
                Map.of("minecraft:stone", 32L), "");
        when(store.warehouseContainersIfPresent(PROJECT, "minecraft:overworld"))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of())))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of(observation))));
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, true));
        packets.clear();

        receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket(PROJECT, "ADD_WAREHOUSE_REF", 1,
                Optional.empty()));

        var pushed = packets.stream().filter(WarehouseContainerResponseS2CPacket.class::isInstance)
                .map(WarehouseContainerResponseS2CPacket.class::cast).toList();
        assertEquals(1, pushed.size());
        var entry = pushed.get(0).containers().get(0);
        assertEquals(1, entry.posX());
        assertEquals(64, entry.posY());
        assertEquals(1, entry.posZ());
        assertEquals(List.of("minecraft:stone"), entry.itemIds());
    }

    @Test
    void warehouseReferenceRemovalPushesEmptySnapshotWhileAnotherProjectStillReferencesIt() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        String other = "other-foundation";
        var warehouse = area(1, AreaKind.WAREHOUSE, "Global", 0, 4);
        var before = new AreaCatalog(List.of(warehouse), Map.of(PROJECT, Set.of(1), other, Set.of(1)),
                Map.of(PROJECT, "Original", other, "Other"), 1);
        var after = new AreaCatalog(List.of(warehouse), Map.of(other, Set.of(1)),
                Map.of(PROJECT, "Original", other, "Other"), 2);
        when(store.removeWarehouseReference(PROJECT, 1)).thenReturn(CompletableFuture.completedFuture(true));
        when(store.areaCatalog()).thenReturn(CompletableFuture.completedFuture(before))
                .thenReturn(CompletableFuture.completedFuture(after));
        when(store.warehouseContainersIfPresent(PROJECT, "minecraft:overworld"))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of(new ContainerObservation(
                        new ContainerKey("minecraft:overworld", 1, 64, 1),
                        Map.of("minecraft:stone", 32L), "")))))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of())));
        when(runtime.subscribers(other)).thenReturn(Set.of());
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, true));
        assertFalse(((WarehouseContainerResponseS2CPacket) packets.get(0)).containers().isEmpty());
        packets.clear();

        receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket(PROJECT, "REMOVE_WAREHOUSE_REF", 1,
                Optional.empty()));

        var pushed = packets.stream().filter(WarehouseContainerResponseS2CPacket.class::isInstance)
                .map(WarehouseContainerResponseS2CPacket.class::cast).toList();
        assertEquals(1, pushed.size());
        assertTrue(pushed.get(0).containers().isEmpty());
    }

    @Test
    void warehouseReferenceChangeInAnotherProjectDoesNotPushToProjectSubscriber() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        String other = "other-foundation";
        var warehouse = area(1, AreaKind.WAREHOUSE, "Global", 0, 4);
        var before = new AreaCatalog(List.of(warehouse), Map.of(),
                Map.of(PROJECT, "Original", other, "Other"), 1);
        var after = new AreaCatalog(List.of(warehouse), Map.of(other, Set.of(1)),
                Map.of(PROJECT, "Original", other, "Other"), 2);
        when(store.addWarehouseReference(other, 1)).thenReturn(CompletableFuture.completedFuture(true));
        when(store.areaCatalog()).thenReturn(CompletableFuture.completedFuture(before))
                .thenReturn(CompletableFuture.completedFuture(after));
        when(store.warehouseContainersIfPresent(anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of())));
        when(runtime.subscribers(other)).thenReturn(Set.of());
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, true));
        packets.clear();

        receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket(other, "ADD_WAREHOUSE_REF", 1,
                Optional.empty()));

        assertTrue(packets.stream().noneMatch(WarehouseContainerResponseS2CPacket.class::isInstance));
    }

    @Test
    void deletingSharedWarehousePushesOneCombinedSnapshotPerSubscribedPlayer() {
        ProtocolHandshake.recordHandshake(server, player, 1, "old-client");
        String other = "other-foundation";
        var warehouse = area(1, AreaKind.WAREHOUSE, "Global", 0, 4);
        var before = new AreaCatalog(List.of(warehouse), Map.of(PROJECT, Set.of(1), other, Set.of(1)),
                Map.of(PROJECT, "Original", other, "Other"), 1);
        var after = new AreaCatalog(List.of(), Map.of(),
                Map.of(PROJECT, "Original", other, "Other"), 2);
        when(store.removeArea(null, AreaKind.WAREHOUSE, 1)).thenReturn(CompletableFuture.completedFuture(true));
        when(store.areaCatalog()).thenReturn(CompletableFuture.completedFuture(before))
                .thenReturn(CompletableFuture.completedFuture(after));
        when(store.warehouseContainersIfPresent(anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of())));
        when(runtime.subscribers(other)).thenReturn(Set.of());
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, true));
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(other, true));
        packets.clear();

        receive(StagingAreaConfigC2SPacket.ID, new StagingAreaConfigC2SPacket("", "DELETE_WAREHOUSE", 1,
                Optional.empty()));

        var pushed = packets.stream().filter(WarehouseContainerResponseS2CPacket.class::isInstance).toList();
        assertEquals(1, pushed.size());
    }

    @Test
    void stagingMutationDoesNotBroadcastUnrelatedProject() {
        String other = "other-foundation";
        var added = area(1, AreaKind.STAGING_AREA, "New", 0, 1);
        var before = new AreaCatalog(List.of(), Map.of(), Map.of(PROJECT, "Original", other, "Other"), 1);
        var after = new AreaCatalog(List.of(added), Map.of(), Map.of(PROJECT, "Original", other, "Other"), 2);
        when(runtime.subscribers(PROJECT)).thenReturn(Set.of(playerId));
        when(runtime.subscribers(other)).thenReturn(Set.of(playerId));

        FoundationAreaNetworkAdapter.publishConfiguration(server, runtime, before, after);

        verify(runtime).requestBroadcast(PROJECT);
        verify(runtime, never()).requestBroadcast(other);
        assertTrue(packets.stream().anyMatch(packet -> packet instanceof StagingAreaConfigResponseS2CPacket response
                && response.action().equals("LIST") && response.schematicId().equals(PROJECT)));
        assertTrue(packets.stream().noneMatch(packet -> packet instanceof StagingAreaConfigResponseS2CPacket response
                && response.schematicId().equals(other)), "unrelated subscribers must not receive either project list");
        assertTrue(packets.stream().noneMatch(WarehouseAreaResponseS2CPacket.class::isInstance));
    }

    @Test
    void stagingRenameSkipsWarehousePacketAndContainerPush() {
        var before = new AreaCatalog(List.of(area(1, AreaKind.STAGING_AREA, "Before", 0, 1)), Map.of(), Map.of(PROJECT, "Original"), 1);
        var after = new AreaCatalog(List.of(area(1, AreaKind.STAGING_AREA, "After", 0, 1)), Map.of(), Map.of(PROJECT, "Original"), 2);
        FoundationNetworkAdapter.delivery(runtime).subscribeWarehouse(playerId, 1L, PROJECT, true);

        FoundationAreaNetworkAdapter.publishConfiguration(server, runtime, before, after);

        assertTrue(packets.stream().noneMatch(WarehouseAreaResponseS2CPacket.class::isInstance));
        assertTrue(packets.stream().noneMatch(WarehouseContainerResponseS2CPacket.class::isInstance));
        assertTrue(packets.stream().anyMatch(packet -> packet instanceof StagingAreaConfigResponseS2CPacket response
                && response.areas().stream().anyMatch(area -> area.name().equals("After"))));
    }

    @Test
    void stagingGeometryChangePushesPickupWithoutWarehouseDefinitionBroadcast() {
        var before = new AreaCatalog(List.of(area(1, AreaKind.STAGING_AREA, "Staging", 0, 1)),
                Map.of(), Map.of(PROJECT, "Original"), 1);
        var after = new AreaCatalog(List.of(area(1, AreaKind.STAGING_AREA, "Staging", 10, 11)),
                Map.of(), Map.of(PROJECT, "Original"), 2);
        when(store.warehouseContainersIfPresent(PROJECT, "minecraft:overworld"))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of())));
        FoundationNetworkAdapter.delivery(runtime).subscribeWarehouse(playerId, 1L, PROJECT, true);

        FoundationAreaNetworkAdapter.publishConfiguration(server, runtime, before, after);

        verify(runtime).requestBroadcast(PROJECT);
        assertEquals(1, packets.stream().filter(WarehouseContainerResponseS2CPacket.class::isInstance).count());
        assertTrue(packets.stream().noneMatch(WarehouseAreaResponseS2CPacket.class::isInstance));
    }

    @Test
    void warehouseRenameUpdatesConfigurationWithoutPickupPush() {
        var warehouse = area(1, AreaKind.WAREHOUSE, "Before", 0, 4);
        var renamed = new AreaDefinition(1, null, AreaKind.WAREHOUSE, "After", "minecraft:overworld",
                new AreaBounds(0, 0, 0, 4, 2, 4), 2, 1);
        var before = new AreaCatalog(List.of(warehouse), Map.of(PROJECT, Set.of(1)), Map.of(PROJECT, "Original"), 1);
        var after = new AreaCatalog(List.of(renamed), Map.of(PROJECT, Set.of(1)), Map.of(PROJECT, "Original"), 2);
        FoundationNetworkAdapter.delivery(runtime).subscribeWarehouse(playerId, 1L, PROJECT, true);

        FoundationAreaNetworkAdapter.publishConfiguration(server, runtime, before, after);

        verify(runtime).requestBroadcast(PROJECT);
        assertEquals(1, packets.stream().filter(WarehouseAreaResponseS2CPacket.class::isInstance).count());
        assertTrue(packets.stream().anyMatch(packet -> packet instanceof StagingAreaConfigResponseS2CPacket response
                && response.action().equals("LIST_WAREHOUSE_REFS") && response.schematicId().equals(PROJECT)));
        assertTrue(packets.stream().noneMatch(WarehouseContainerResponseS2CPacket.class::isInstance));
    }

    @Test
    void warehouseGeometryChangeScopesBroadcastToReferencingProjects() {
        String other = "other-foundation";
        String unrelated = "unrelated";
        Map<String, String> names = Map.of(PROJECT, "Original", other, "Other", unrelated, "Unrelated");
        var before = new AreaCatalog(List.of(area(1, AreaKind.WAREHOUSE, "Global", 0, 4)),
                Map.of(PROJECT, Set.of(1), other, Set.of(1)), names, 1);
        var after = new AreaCatalog(List.of(area(1, AreaKind.WAREHOUSE, "Global", 10, 14)),
                Map.of(PROJECT, Set.of(1), other, Set.of(1)), names, 2);
        when(runtime.subscribers(anyString())).thenReturn(Set.of(playerId));
        when(store.warehouseContainersIfPresent(anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of())));
        FoundationNetworkAdapter.delivery(runtime).subscribeWarehouse(playerId, 1L, PROJECT, true);
        FoundationNetworkAdapter.delivery(runtime).subscribeWarehouse(playerId, 1L, other, true);

        FoundationAreaNetworkAdapter.publishConfiguration(server, runtime, before, after);

        verify(runtime).requestBroadcast(PROJECT);
        verify(runtime).requestBroadcast(other);
        verify(runtime, never()).requestBroadcast(unrelated);
        assertTrue(packets.stream().noneMatch(packet -> packet instanceof StagingAreaConfigResponseS2CPacket response
                && response.schematicId().equals(unrelated)));
        assertEquals(1, packets.stream().filter(WarehouseAreaResponseS2CPacket.class::isInstance).count());
        assertEquals(1, packets.stream().filter(WarehouseContainerResponseS2CPacket.class::isInstance).count());
    }

    @Test
    void warehouseAddPublishesOnlyGlobalConfiguration() {
        var before = new AreaCatalog(List.of(), Map.of(), Map.of(), 1);
        var after = new AreaCatalog(List.of(area(1, AreaKind.WAREHOUSE, "Global", 0, 4)), Map.of(), Map.of(), 2);

        FoundationAreaNetworkAdapter.publishConfiguration(server, runtime, before, after);

        verify(runtime, never()).requestBroadcast(anyString());
        assertEquals(1, packets.stream().filter(WarehouseAreaResponseS2CPacket.class::isInstance).count());
        assertTrue(packets.stream().noneMatch(WarehouseContainerResponseS2CPacket.class::isInstance));
    }

    @Test
    void referenceAddPublishesOnlyThatProjectsSubscribers() {
        String other = "other-foundation";
        var warehouse = area(1, AreaKind.WAREHOUSE, "Global", 0, 4);
        var before = new AreaCatalog(List.of(warehouse), Map.of(), Map.of(PROJECT, "Original", other, "Other"), 1);
        var after = new AreaCatalog(List.of(warehouse), Map.of(other, Set.of(1)),
                Map.of(PROJECT, "Original", other, "Other"), 2);
        when(runtime.subscribers(PROJECT)).thenReturn(Set.of());
        when(runtime.subscribers(other)).thenReturn(Set.of(playerId));
        UUID observerId = UUID.randomUUID();
        ServerPlayer observer = mock(ServerPlayer.class);
        observer.connection = mock(ServerGamePacketListenerImpl.class);
        when(observer.getUUID()).thenReturn(observerId);
        when(observer.getName()).thenReturn(Component.literal("Observer"));
        ServerLevel observerWorld = mock(ServerLevel.class);
        when(observerWorld.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        when(observerWorld.getServer()).thenReturn(server);
        when(observer.level()).thenReturn(observerWorld);
        when(runtime.connection(observerId)).thenReturn(2L);
        when(server.getPlayerList().getPlayer(observerId)).thenReturn(observer);
        when(server.getPlayerList().getPlayers()).thenReturn(List.of(player, observer));
        assertTrue(ProtocolHandshake.recordHandshake(server, observer, ProtocolVersion.CURRENT, "test"));
        List<CustomPacketPayload> observerPackets = new ArrayList<>();
        networking.when(() -> ServerPlayNetworking.send(eq(observer), any())).thenAnswer(invocation -> {
            observerPackets.add(invocation.getArgument(1));
            return null;
        });

        FoundationAreaNetworkAdapter.publishConfiguration(server, runtime, before, after);

        verify(runtime).requestBroadcast(other);
        verify(runtime, never()).requestBroadcast(PROJECT);
        assertTrue(packets.stream().anyMatch(packet -> packet instanceof StagingAreaConfigResponseS2CPacket response
                && response.action().equals("LIST_WAREHOUSE_REFS") && response.schematicId().equals(other)));
        assertEquals(1, packets.stream().filter(WarehouseAreaResponseS2CPacket.class::isInstance).count());
        assertTrue(observerPackets.isEmpty(), "an online player without the affected subscription must receive nothing");
    }

    @Test
    void deletedProjectKeepsDeletionBroadcastAndSkipsLists() {
        var staging = area(1, AreaKind.STAGING_AREA, "Old", 0, 1);
        var warehouse = area(2, AreaKind.WAREHOUSE, "Global", 10, 14);
        var before = new AreaCatalog(List.of(staging, warehouse), Map.of(PROJECT, Set.of(2)),
                Map.of(PROJECT, "Original"), 1);
        var after = new AreaCatalog(List.of(warehouse), Map.of(), Map.of(), 2);
        when(store.warehouseContainersIfPresent(PROJECT, "minecraft:overworld"))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(List.of())));
        FoundationNetworkAdapter.delivery(runtime).subscribeWarehouse(playerId, 1L, PROJECT, true);

        FoundationAreaNetworkAdapter.publishConfiguration(server, runtime, before, after);

        verify(runtime).requestBroadcast(PROJECT);
        assertTrue(packets.isEmpty(), "deleted projects must not receive lists, warehouse definitions or pickup snapshots");
    }

    @Test
    void duplicateSemanticChangePublishesNothing() {
        var area = area(1, AreaKind.STAGING_AREA, "Same", 0, 1);
        var before = new AreaCatalog(List.of(area), Map.of(), Map.of(PROJECT, "Original"), 1);
        var after = new AreaCatalog(List.of(area), Map.of(), Map.of(PROJECT, "Original"), 2);

        FoundationAreaNetworkAdapter.publishConfiguration(server, runtime, before, after);

        verify(runtime, never()).requestBroadcast(anyString());
        assertTrue(packets.isEmpty());
    }

    @Test
    void warehouseResultFromPreviousDimensionIsNotDelivered() {
        ServerLevel overworld = mock(ServerLevel.class);
        when(overworld.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        when(overworld.getServer()).thenReturn(server);
        when(player.level()).thenReturn(overworld);
        var pending = new CompletableFuture<Optional<List<ContainerObservation>>>();
        when(store.warehouseContainersIfPresent(PROJECT, "minecraft:overworld")).thenReturn(pending);
        receive(WarehouseContainerRequestC2SPacket.ID, new WarehouseContainerRequestC2SPacket(PROJECT, true));
        ServerLevel nether = mock(ServerLevel.class);
        when(nether.dimension()).thenReturn(net.minecraft.world.level.Level.NETHER);
        when(nether.getServer()).thenReturn(server);
        when(player.level()).thenReturn(nether);
        pending.complete(Optional.of(List.of(new ContainerObservation(
                new ContainerKey("minecraft:overworld", 1, 64, 1), Map.of("minecraft:stone", 32L), ""))));
        assertTrue(packets.isEmpty());
    }

    @Test
    void asynchronousOlderStatusCannotReplaceNewerInventoryDelivery() {
        requestMaterials();
        packets.clear();
        var older = new CompletableFuture<Optional<ProjectProgressRead>>();
        when(runtime.readProgress(PROJECT)).thenReturn(older);
        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));
        inventory(new AreaInventoryView(Map.of("minecraft:stone", 48L), Map.of(), List.of(), true, false, 2));
        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));
        var project = new ProjectSnapshot(PROJECT, "Original", "hash", owner(), true, List.of(),
                List.of(new MaterialSnapshot(1, "minecraft:stone", 64)), 1);
        int delivered = packets.size();
        older.complete(Optional.of(progressRead(new ProjectState(project, List.of(),
                new AreaInventoryView(Map.of("minecraft:stone", 16L), Map.of(), List.of(), true, false, 1)))));
        assertEquals(delivered, packets.size());
        var latest = packets.stream().filter(AreaInventorySnapshotS2CPacket.class::isInstance)
                .map(AreaInventorySnapshotS2CPacket.class::cast).findFirst().orElseThrow();
        assertEquals(48, latest.materials().get(0).stagingCount());
    }

    @Test
    void closingProjectFencesInFlightStatusDelivery() {
        requestMaterials();
        packets.clear();
        var pending = new CompletableFuture<Optional<ProjectProgressRead>>();
        when(runtime.readProgress(PROJECT)).thenReturn(pending);
        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));
        receive(MaterialListCloseC2SPacket.ID, new MaterialListCloseC2SPacket(PROJECT));
        packets.clear();
        var project = new ProjectSnapshot(PROJECT, "Original", "hash", owner(), true, List.of(),
                List.of(new MaterialSnapshot(1, "minecraft:stone", 64)), 1);
        pending.complete(Optional.of(progressRead(new ProjectState(project, List.of(),
                new AreaInventoryView(Map.of("minecraft:stone", 64L), Map.of(), List.of(), true, false, 1)))));
        assertTrue(packets.isEmpty());
        verify(runtime).unsubscribe(playerId, PROJECT);
    }

    @Test
    void missingProjectQueryIsCappedAtEightAndRefreshesExistingWait() {
        when(runtime.readProgress(anyString())).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        for (int index = 0; index < 8; index++) {
            receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket("missing-" + index));
        }
        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket("missing-0"));
        assertEquals(8, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));

        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket("missing-overflow"));

        assertEquals(8, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
        verify(player).sendSystemMessage(argThat(message -> message.getString().contains("8 份上限")));
        verify(runtime, never()).unsubscribe(eq(playerId), anyString());
    }

    @Test
    void missingProjectWaitTimesOutWithRealMessageAndCleanup() {
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));
        FoundationNetworkAdapter.delivery(runtime).awaitMaterials(playerId, 1L, PROJECT, Long.MIN_VALUE);

        for (int tick = 0; tick < 20; tick++) FoundationNetworkAdapter.tick(server, runtime);

        assertEquals(0, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
        verify(runtime, never()).unsubscribe(playerId, PROJECT);
        verify(player).sendSystemMessage(argThat(message -> message.getString().contains("超过 30 秒")));
    }

    @Test
    void missingQueryCanRegisterWhileOpeningIsInFlight() {
        FoundationNetworkAdapter.delivery(runtime).beginProject(playerId, 1L, "opening", true);
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));

        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));

        assertEquals(1, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
    }

    @Test
    void broadcastPromotesPendingWaitWithoutTreatingAbsenceAsDeletion() {
        when(runtime.subscribers(PROJECT)).thenReturn(Set.of());
        FoundationNetworkAdapter.delivery(runtime).awaitMaterials(playerId, 1L, PROJECT, Long.MIN_VALUE);
        snapshot("Original", "hash", 1, 64);

        FoundationNetworkAdapter.broadcast(server, PROJECT);

        assertEquals(0, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
        verify(runtime, atLeastOnce()).subscribe(playerId, PROJECT);
        assertTrue(packets.stream().noneMatch(packet -> packet instanceof StagingAreaConfigResponseS2CPacket response
                && response.action().equals("SCHEMATIC_DELETED")));
    }

    @Test
    void closingMissingQueryCancelsItsInFlightWait() {
        var pending = new CompletableFuture<Optional<ProjectProgressRead>>();
        when(runtime.readProgress(PROJECT)).thenReturn(pending);
        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));
        receive(MaterialListCloseC2SPacket.ID, new MaterialListCloseC2SPacket(PROJECT));

        pending.complete(Optional.empty());

        assertEquals(0, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
    }

    @Test
    void disconnectingOneWaiterDoesNotDeleteAnotherWaitersProject() {
        String project = "missing-two-waiters";
        when(runtime.readProgress(project)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        UUID other = UUID.randomUUID();
        FoundationNetworkAdapter.delivery(runtime).awaitMaterials(playerId, 1L, project, 0L);
        FoundationNetworkAdapter.delivery(runtime).awaitMaterials(other, 2L, project, 0L);

        FoundationNetworkAdapter.onPlayerDisconnect(runtime, playerId);
        FoundationNetworkAdapter.broadcast(server, project);

        assertEquals(0, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
        assertEquals(1, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(other));
        assertTrue(packets.stream().noneMatch(packet -> packet instanceof StagingAreaConfigResponseS2CPacket response
                && response.action().equals("SCHEMATIC_DELETED")));
    }

    @Test
    void expiredWaitRechecksAfterOpeningFenceAndDeliversInsteadOfTimingOut() {
        var opening = FoundationNetworkAdapter.delivery(runtime).beginProject(playerId, 1L, "opening", true);
        FoundationNetworkAdapter.delivery(runtime).awaitMaterials(playerId, 1L, PROJECT, Long.MIN_VALUE);
        for (int tick = 0; tick < 20; tick++) FoundationNetworkAdapter.tick(server, runtime);
        assertEquals(1, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));

        FoundationNetworkAdapter.delivery(runtime).acceptProject(opening);
        for (int tick = 0; tick < 20; tick++) FoundationNetworkAdapter.tick(server, runtime);

        assertEquals(0, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
        verify(player, never()).sendSystemMessage(argThat(message -> message.getString().contains("超过 30 秒")));
    }

    @Test
    void oldConnectionExpiryCannotAffectReplacementConnection() {
        when(runtime.connection(playerId)).thenReturn(2L);
        FoundationNetworkAdapter.delivery(runtime).awaitMaterials(playerId, 1L, PROJECT, Long.MIN_VALUE);
        FoundationNetworkAdapter.delivery(runtime).awaitMaterials(playerId, 2L, PROJECT, System.nanoTime());

        for (int tick = 0; tick < 20; tick++) FoundationNetworkAdapter.tick(server, runtime);

        assertEquals(1, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
        verify(player, never()).sendSystemMessage(argThat(message -> message.getString().contains("超过 30 秒")));
    }

    @Test
    void missingProjectCloseAndDisconnectBothCancelWait() {
        when(runtime.readProgress(anyString())).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket("missing-close"));
        receive(MaterialListCloseC2SPacket.ID, new MaterialListCloseC2SPacket("missing-close"));
        assertEquals(0, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));

        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket("missing-disconnect"));
        FoundationNetworkAdapter.onPlayerDisconnect(runtime, playerId);
        assertEquals(0, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
    }

    @Test
    void materialReadFailureDoesNotCreateWait() {
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.failedFuture(
                new IllegalStateException("read failed")));

        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));

        assertEquals(0, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
        verify(runtime, never()).subscribe(playerId, PROJECT);
    }

    @Test
    void materialImportPromotesWaitIntoNormalSubscription() {
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));
        assertEquals(1, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
        snapshot("Original", "hash", 1, 64);

        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));

        assertEquals(0, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
        verify(runtime, atLeastOnce()).subscribe(playerId, PROJECT);
    }

    @Test
    void presentQueryRetriesAfterOpeningCompletes() {
        var opening = FoundationNetworkAdapter.delivery(runtime).beginProject(playerId, 1L, "opening", true);
        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));
        assertTrue(packets.stream().noneMatch(MaterialCatalogUpdateS2CPacket.class::isInstance));

        FoundationNetworkAdapter.delivery(runtime).acceptProject(opening);
        FoundationNetworkAdapter.tick(server, runtime);

        assertTrue(packets.stream().anyMatch(MaterialCatalogUpdateS2CPacket.class::isInstance));
    }

    @Test
    void olderRetryCannotCancelNewerWait() {
        var opening = FoundationNetworkAdapter.delivery(runtime).beginProject(playerId, 1L, "opening", true);
        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));
        FoundationNetworkAdapter.delivery(runtime).acceptProject(opening);

        FoundationNetworkAdapter.tick(server, runtime);

        assertEquals(1, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
    }

    @Test
    void presentQueryRetryDoesNotReviveClosedProject() {
        var opening = FoundationNetworkAdapter.delivery(runtime).beginProject(playerId, 1L, "opening", true);
        receive(QueryMaterialStatusC2SPacket.ID, new QueryMaterialStatusC2SPacket(PROJECT));
        receive(MaterialListCloseC2SPacket.ID, new MaterialListCloseC2SPacket(PROJECT));
        FoundationNetworkAdapter.delivery(runtime).acceptProject(opening);

        FoundationNetworkAdapter.tick(server, runtime);

        assertTrue(packets.stream().noneMatch(MaterialCatalogUpdateS2CPacket.class::isInstance));
        assertEquals(0, FoundationNetworkAdapter.delivery(runtime).pendingMaterialCount(playerId));
        verify(runtime, never()).subscribe(playerId, PROJECT);
    }

    @Test
    void deletionDoesNotWaitForAnUnrelatedOpening() {
        FoundationNetworkAdapter.delivery(runtime).beginProject(playerId, 1L, "opening", true);
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));

        FoundationNetworkAdapter.broadcast(server, PROJECT);

        assertTrue(packets.stream().anyMatch(packet -> packet instanceof StagingAreaConfigResponseS2CPacket response
                && response.action().equals("SCHEMATIC_DELETED")));
        verify(runtime).unsubscribe(playerId, PROJECT);
    }

    @Test
    void deletingProjectClearsSubscriptionAndCatalogBaseline() {
        requestMaterials();
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        FoundationNetworkAdapter.broadcast(server, PROJECT);
        assertTrue(packets.stream().anyMatch(packet -> packet instanceof StagingAreaConfigResponseS2CPacket response
                && response.action().equals("SCHEMATIC_DELETED")));
        verify(runtime).unsubscribe(playerId, PROJECT);
    }

    private void requestMaterials() {
        receive(MaterialStatsRequestC2SPacket.ID, new MaterialStatsRequestC2SPacket(PROJECT));
    }

    @SuppressWarnings("unchecked")
    private <T extends CustomPacketPayload> void receive(CustomPacketPayload.Type<T> type, T packet) {
        ((ServerPlayNetworking.PlayPayloadHandler<T>) handlers.get(type)).receive(packet, context);
    }

    private static ProjectProgressRead progressRead(ProjectState state) {
        return new ProjectProgressRead(state,
                new OnlineInventorySnapshot(state.project().id(), 0, Map.of(), Map.of()), 1);
    }

    private void snapshot(String name, String hash, long revision, long count) {
        var project = new ProjectSnapshot(PROJECT, name, hash, owner(), true, List.of(),
                List.of(new MaterialSnapshot(1, "minecraft:stone", count)), revision);
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(
                Optional.of(progressRead(new ProjectState(project, List.of())))));
    }

    private void inventory(AreaInventoryView inventory) {
        var project = new ProjectSnapshot(PROJECT, "Original", "hash", owner(), true, List.of(),
                List.of(new MaterialSnapshot(1, "minecraft:stone", 64)), 1);
        when(runtime.readProgress(PROJECT)).thenReturn(CompletableFuture.completedFuture(
                Optional.of(progressRead(new ProjectState(project, List.of(), inventory)))));
    }

    private void catalog(List<AreaDefinition> definitions) {
        when(store.areaCatalog()).thenReturn(CompletableFuture.completedFuture(
                new AreaCatalog(definitions, Map.of(), Map.of(PROJECT, "Original"), 1)));
    }

    private static AreaDefinition area(int id, AreaKind kind, String name, int first, int last) {
        return new AreaDefinition(id, kind == AreaKind.WAREHOUSE ? null : PROJECT, kind, name,
                "minecraft:overworld", new AreaBounds(first, 0, first, last, 2, last), 1, 1);
    }

    private PlayerIdentity owner() {
        return new PlayerIdentity(playerId, "Player");
    }
}
