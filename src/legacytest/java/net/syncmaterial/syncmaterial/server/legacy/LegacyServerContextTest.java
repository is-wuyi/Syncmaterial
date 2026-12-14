package net.syncmaterial.syncmaterial.server.legacy;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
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
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.syncmaterial.syncmaterial.api.MaterialEntry;
import net.syncmaterial.syncmaterial.engine.LitematicaParser;
import net.syncmaterial.syncmaterial.network.ProtocolHandshake;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.network.StagingAreaConfigResponseS2CPacket;
import net.syncmaterial.syncmaterial.network.WarehouseAreaResponseS2CPacket;
import net.syncmaterial.syncmaterial.network.WarehouseContainerResponseS2CPacket;
import net.syncmaterial.syncmaterial.server.CollaborationManager;
import net.syncmaterial.syncmaterial.server.DatabaseQueryService;
import net.syncmaterial.syncmaterial.server.SchematicDatabase;
import net.syncmaterial.syncmaterial.server.StagingAreaManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

class LegacyServerContextTest {
    @TempDir Path temporary;
    private final List<Fixture> fixtures = new ArrayList<>();
    private final List<RealProjectionFixture> realFixtures = new ArrayList<>();

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        net.syncmaterial.syncmaterial.TestGameBootstrap.bindDataComponents();
    }

    @AfterEach
    void close() {
        fixtures.forEach(fixture -> LegacyServerRegistry.close(fixture.server));
        realFixtures.forEach(RealProjectionFixture::close);
    }

    @Test
    void ownsOnlyOriginalWorld() {
        Fixture a = fixture();
        Fixture b = fixture();
        assertTrue(a.owner.owns(a.world));
        assertFalse(a.owner.owns(b.world));
        assertFalse(a.owner.owns(null));
        a.owner.stop();
        assertFalse(a.owner.owns(a.world));
    }

    @Test
    void queuedTaskCannotRunAfterStopAndNewServer() {
        Fixture a = fixture();
        AtomicInteger effects = new AtomicInteger();
        a.owner.execute(effects::incrementAndGet);
        assertEquals(1, a.queued.size());
        LegacyServerRegistry.close(a.server);
        Fixture b = fixture();
        a.queued.forEach(Runnable::run);
        assertEquals(0, effects.get());
        assertTrue(b.owner.isCurrent());
        verifyNoInteractions(b.staging);
    }

    @Test
    void connectionReplacementRejectsQueuedPlayerTask() {
        Fixture fixture = fixture();
        AtomicInteger effects = new AtomicInteger();
        fixture.owner.execute(fixture.player, effects::incrementAndGet);
        fixture.player.connection = mock(ServerGamePacketListenerImpl.class);
        fixture.queued.forEach(Runnable::run);
        assertEquals(0, effects.get());
    }

    @Test
    void missingCurrentPlayerRejectsTaskBeforeQueue() {
        Fixture fixture = fixture();
        when(fixture.server.getPlayerList().getPlayer(fixture.player.getUUID())).thenReturn(null);
        fixture.owner.execute(fixture.player, () -> fail("disconnected player task ran"));
        assertTrue(fixture.queued.isEmpty());
    }

    @Test
    void dirtyTickCadenceIsPerContext() {
        Fixture a = fixture();
        Fixture b = fixture();
        for (int tick = 0; tick < 3; tick++) a.owner.tick();
        verify(a.staging, never()).processDirtyContainers();
        a.owner.tick();
        verify(a.staging).processDirtyContainers();
        for (int tick = 0; tick < 8; tick++) b.owner.tick();
        verify(b.staging, times(2)).processDirtyContainers();
        verify(a.staging, times(1)).processDirtyContainers();
    }

    @Test
    void stoppingAndClosingAreIdempotentAndDatabaseIsLast() {
        Fixture fixture = fixture();
        fixture.owner.stop();
        fixture.owner.stop();
        fixture.owner.close();
        fixture.owner.close();
        var order = inOrder(fixture.database, fixture.staging, fixture.parser);
        order.verify(fixture.database).seal();
        order.verify(fixture.staging).close();
        order.verify(fixture.parser).close();
        order.verify(fixture.database).close();
        verify(fixture.database, times(1)).seal();
        verify(fixture.database, times(1)).close();
        assertEquals(LegacyServerContext.State.CLOSED, fixture.owner.state());
    }

    @Test
    void cleanupFailureDoesNotSkipOtherResources() {
        Fixture fixture = fixture();
        doThrow(new IllegalStateException("staging failure")).when(fixture.staging).close();
        fixture.owner.close();
        verify(fixture.parser).close();
        verify(fixture.database).close();
        assertFalse(fixture.owner.isOpen());
    }

    @Test
    void uniqueCompatibilityContextFailsClosedWhenAmbiguous() {
        Fixture a = fixture();
        assertSame(a.owner, LegacyServerRegistry.onlyOpenContext());
        Fixture b = fixture();
        assertNull(LegacyServerRegistry.onlyOpenContext());
        a.owner.stop();
        assertSame(b.owner, LegacyServerRegistry.onlyOpenContext());
    }

    @Test
    void duplicateInstallClosesOnlyRejectedContext() {
        Fixture fixture = fixture();
        SchematicDatabase otherDb = mock(SchematicDatabase.class);
        LegacyServerContext duplicate = new LegacyServerContext(fixture.server,
                temporary.resolve("duplicate"), temporary, otherDb, mock(DatabaseQueryService.class),
                mock(LitematicaParser.class), mock(CollaborationManager.class),
                mock(StagingAreaManager.class), System::nanoTime);
        assertThrows(IllegalStateException.class, () -> LegacyServerRegistry.install(duplicate));
        assertSame(fixture.owner, LegacyServerRegistry.get(fixture.server));
        assertTrue(fixture.owner.isCurrent());
        verify(otherDb).close();
        verify(fixture.database, never()).close();
    }

    @Test
    void placementCacheIsIndependentAndClearedByStop() {
        Fixture a = fixture();
        Fixture b = fixture();
        a.owner.setPlacementName("same", "A");
        b.owner.setPlacementName("same", "B");
        assertEquals("A", a.owner.placementNames().get("same"));
        assertEquals("B", b.owner.placementNames().get("same"));
        assertThrows(UnsupportedOperationException.class, () -> a.owner.placementNames().put("extra", "no"));
        a.owner.stop();
        a.owner.setPlacementName("later", "invalid");
        assertTrue(a.owner.placementNames().isEmpty());
        assertEquals("B", b.owner.placementNames().get("same"));
    }

    @Test
    void failedInitializationClosesPartialDatabaseWithoutStartingParser() {
        SchematicDatabase database = mock(SchematicDatabase.class);
        doThrow(new IllegalStateException("initialize failed")).when(database).initialize();
        AtomicInteger created = new AtomicInteger();
        MinecraftServer server = mock(MinecraftServer.class);
        assertThrows(IllegalStateException.class, () -> LegacyServerContext.open(server, temporary, temporary,
                database, () -> {
                    created.incrementAndGet();
                    return mock(LitematicaParser.class);
                }));
        assertEquals(0, created.get());
        verify(database).close();
        assertNull(LegacyServerRegistry.get(server));
    }

    @Test
    void parserCreationFailureClosesDatabaseAndDoesNotInstallContext() {
        SchematicDatabase database = mock(SchematicDatabase.class);
        MinecraftServer server = mock(MinecraftServer.class);
        assertThrows(IllegalStateException.class, () -> LegacyServerContext.open(server, temporary, temporary,
                database, () -> { throw new IllegalStateException("parser failed"); }));
        verify(database).initialize();
        verify(database).close();
        assertNull(LegacyServerRegistry.get(server));
    }

    @Test
    void publicationChangedDuringWarehouseScanIsRejected() {
        Fixture fixture = fixture();
        java.util.concurrent.atomic.AtomicBoolean current = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(fixture.query.schematicExists("project")).thenReturn(true);
        when(fixture.staging.getStagingAreas("project")).thenReturn(List.of());
        when(fixture.staging.getWarehousesForSchematic("project")).thenReturn(List.of(
                new StagingAreaManager.Warehouse(1, "warehouse", "minecraft:overworld", 0, 0, 0, 0, 0, 0)));
        doAnswer(ignored -> {
            current.set(false);
            return null;
        }).when(fixture.staging).rescanWarehouseAndMarkChunks(1);
        fixture.owner.schematicChanged("project", current::get);
        fixture.queued.forEach(Runnable::run);
        verify(fixture.staging).rescanWarehouseAndMarkChunks(1);
        verify(fixture.staging, never()).broadcastUpdate(anyString());
        verify(fixture.collaboration, never()).getAllMaterialIds(anyString());
    }

    @Test
    void referenceReadFailureKeepsPickupUnionAndSkipsPublication() throws Exception {
        Fixture fixture = fixture();
        fixture.owner.subscriptions().subscribeWarehouses(fixture.player, "project", Set.of(1, 3));
        when(fixture.query.schematicExists("project")).thenReturn(true);
        when(fixture.staging.getStagingAreas("project")).thenReturn(List.of());
        when(fixture.staging.getWarehousesForSchematicStrict("project"))
                .thenThrow(new java.sql.SQLException("injected reference read failure"));

        fixture.owner.schematicChanged("project");
        fixture.queued.forEach(Runnable::run);

        assertEquals(Set.of(1, 3), fixture.owner.subscriptions().warehouseIds(fixture.player),
                "a transient read failure must not become an empty reference set");
        verify(fixture.staging).broadcastUpdate("project");
        verify(fixture.collaboration).getAllMaterialIds("project");
    }

    @Test
    void removalPredicateRejectsLateCacheAndSubscriptionMutation() {
        Fixture fixture = fixture();
        java.util.concurrent.atomic.AtomicBoolean current = new java.util.concurrent.atomic.AtomicBoolean(true);
        fixture.owner.setPlacementName("project", "current");
        fixture.owner.subscriptions().subscribeMaterials(fixture.player, "project");
        fixture.owner.schematicRemoved("project", current::get);
        current.set(false);
        fixture.queued.forEach(Runnable::run);
        assertEquals("current", fixture.owner.placementNames().get("project"));
        assertEquals(java.util.Set.of("project"), fixture.owner.subscriptions().projects(fixture.player));
        verify(fixture.staging, never()).forgetProject(anyString());
    }

    @Test
    void concurrentCloseReportsClosedOnlyAfterDatabaseRelease() throws Exception {
        Fixture fixture = fixture();
        java.util.concurrent.CountDownLatch closingDatabase = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseDatabase = new java.util.concurrent.CountDownLatch(1);
        doAnswer(ignored -> {
            closingDatabase.countDown();
            if (!releaseDatabase.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("database release blocked");
            return null;
        }).when(fixture.database).close();
        Thread first = new Thread(fixture.owner::close);
        Thread second = new Thread(fixture.owner::close);
        first.start();
        try {
            assertTrue(closingDatabase.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(LegacyServerContext.State.STOPPING, fixture.owner.state());
            assertFalse(fixture.owner.whenClosed().isDone());
            second.start();
            assertFalse(fixture.owner.whenClosed().isDone());
            releaseDatabase.countDown();
            fixture.owner.whenClosed().get(5, java.util.concurrent.TimeUnit.SECONDS);
            first.join(5000);
            second.join(5000);
            assertFalse(first.isAlive());
            assertFalse(second.isAlive());
            assertEquals(LegacyServerContext.State.CLOSED, fixture.owner.state());
            verify(fixture.database, times(1)).close();
        } finally {
            releaseDatabase.countDown();
            first.join(5000);
            if (second.getState() != Thread.State.NEW) second.join(5000);
        }
    }

    @Test
    void installingSameContextTwiceIsIdempotent() {
        Fixture fixture = fixture();
        LegacyServerRegistry.install(fixture.owner);
        assertSame(fixture.owner, LegacyServerRegistry.get(fixture.server));
        assertTrue(fixture.owner.isCurrent());
        verify(fixture.database, never()).seal();
        verify(fixture.database, never()).close();
    }

    /**
     * 删除一个非活动项目时，仍在引用其它项目的取货订阅者必须收到更新后的真实并集：
     * A 独占仓库消失，B 共享仓库保留，其它玩家材料清单的 referencedIds 同步更新。
     */
    @Test
    void deletionKeepsRemainingPickupUnionAndDropsDeletedReferences() throws Exception {
        RealProjectionFixture fixture = realFixture();
        fixture.owner.subscriptions().subscribeWarehouses(fixture.player, "project-a", Set.of(1, 3));
        fixture.owner.subscriptions().subscribeWarehouses(fixture.player, "project-b", Set.of(1, 2));
        fixture.owner.subscriptions().subscribeMaterials(fixture.player, "project-a");
        fixture.owner.subscriptions().subscribeMaterials(fixture.player, "project-b");

        fixture.deleteProject("project-a");

        assertEquals(Set.of(1, 2), fixture.owner.subscriptions().warehouseIds(fixture.player));
        assertEquals(Set.of("project-b"), fixture.owner.subscriptions().projects(fixture.player));

        var containers = fixture.packets(WarehouseContainerResponseS2CPacket.class);
        assertEquals(1, containers.size(), "只向受影响的取货订阅者发送一次刷新");
        assertEquals(Set.of("0,64,0", "16,64,16"), positions(containers.getFirst()));

        WarehouseAreaResponseS2CPacket areas = fixture.lastAreas();
        assertEquals(Set.of(1, 2, 3), areaIds(areas.warehouses()));
        assertEquals(Set.of(1, 2), Set.copyOf(areas.referencedIds()));
        assertEquals("project-a", fixture.packets(StagingAreaConfigResponseS2CPacket.class)
                .getFirst().schematicId());
    }

    /** 仅取货订阅、删除其唯一引用项目时必须收到空快照，而不是保留旧高亮。 */
    @Test
    void deletingLastPickupReferencePushesEmptySnapshot() throws Exception {
        RealProjectionFixture fixture = realFixture();
        fixture.owner.subscriptions().subscribeWarehouses(fixture.player, "project-a", Set.of(1, 3));

        fixture.deleteProject("project-a");

        assertTrue(fixture.owner.subscriptions().warehouseIds(fixture.player).isEmpty());
        assertTrue(fixture.owner.subscriptions().warehouseSubscribers().isEmpty());
        var containers = fixture.packets(WarehouseContainerResponseS2CPacket.class);
        assertEquals(1, containers.size());
        assertTrue(containers.getFirst().containers().isEmpty(), "最后一个引用移除必须发送空快照");
        assertTrue(fixture.packets(WarehouseAreaResponseS2CPacket.class).isEmpty(),
                "仅取货订阅没有材料清单 referencedIds，不应收到重复区域包");
    }

    /** 非活动项目只有材料清单订阅时也要清理旧 referencedIds，且不得误发取货容器。 */
    @Test
    void inactiveProjectDeletionClearsWireframeReferencesWithoutContainers() throws Exception {
        RealProjectionFixture fixture = realFixture();
        fixture.owner.subscriptions().subscribeMaterials(fixture.player, "project-a");

        fixture.deleteProject("project-a");

        assertTrue(fixture.owner.subscriptions().projects(fixture.player).isEmpty());
        assertTrue(fixture.packets(WarehouseContainerResponseS2CPacket.class).isEmpty(),
                "仅材料清单订阅没有取货并集，不应收到容器包");
        WarehouseAreaResponseS2CPacket areas = fixture.lastAreas();
        assertTrue(areas.referencedIds().isEmpty());
        assertEquals(Set.of(1, 2, 3), areaIds(areas.warehouses()));
    }

    @Test
    void deletionSkipsUnrelatedOnlinePlayerButKeepsDeletionNotice() throws Exception {
        RealProjectionFixture fixture = realFixture();
        fixture.owner.subscriptions().subscribeWarehouses(fixture.player, "project-a", Set.of(1, 3));
        fixture.owner.subscriptions().subscribeMaterials(fixture.player, "project-a");
        ServerPlayer observer = fixture.addObserver();

        fixture.deleteProject("project-a");

        assertTrue(fixture.packetsFor(observer, WarehouseContainerResponseS2CPacket.class).isEmpty());
        assertTrue(fixture.packetsFor(observer, WarehouseAreaResponseS2CPacket.class).isEmpty(),
                "仓库定义未变，无关玩家不应收到全员重播");
        var notices = fixture.packetsFor(observer, StagingAreaConfigResponseS2CPacket.class);
        assertEquals(1, notices.size());
        assertEquals("SCHEMATIC_DELETED", notices.getFirst().action());
        assertEquals("project-a", notices.getFirst().schematicId());
    }

    /** 普通仓库定义更新仍走既有发布路径：容器并集与引用列表都基于最新定义。 */
    @Test
    void ordinaryWarehouseDefinitionUpdateRepublishesContainersAndReferences() throws Exception {
        RealProjectionFixture fixture = realFixture();
        fixture.owner.subscriptions().subscribeWarehouses(fixture.player, "project-b", Set.of(1, 2));
        fixture.owner.subscriptions().subscribeMaterials(fixture.player, "project-b");

        fixture.owner.staging().updateWarehouse(2, "renamed", 16, 64, 16, 25, 69, 25);
        fixture.owner.warehouseProjection().publishContainers();
        fixture.owner.warehouseProjection().broadcastAreas();

        var containers = fixture.packets(WarehouseContainerResponseS2CPacket.class);
        assertEquals(1, containers.size());
        assertEquals(Set.of("0,64,0", "16,64,16"), positions(containers.getFirst()));

        WarehouseAreaResponseS2CPacket areas = fixture.lastAreas();
        StagingAreaConfigResponseS2CPacket.AreaInfo renamed = areas.warehouses().stream()
                .filter(info -> info.areaId() == 2).findFirst().orElseThrow();
        assertEquals("renamed", renamed.name());
        assertEquals(25, renamed.x2());
        assertEquals(Set.of(1, 2), Set.copyOf(areas.referencedIds()));
        assertTrue(fixture.packets(StagingAreaConfigResponseS2CPacket.class).isEmpty());
    }

    /**
     * 改 hash 重导入会删除旧 schematics 行并由外键级联清空该项目的仓库引用。
     * 取货订阅必须只保留仍在引用共享仓库的其它项目，不能把 A 的旧仓库再推一遍；
     * 线框 referencedIds 也必须与刷新后的引用集合一致。
     */
    @Test
    void changedHashReimportRefreshesPickupUnionAndWireframeReferences() throws Exception {
        RealProjectionFixture fixture = realFixture(true);
        fixture.owner.subscriptions().subscribeWarehouses(fixture.player, "project-a", Set.of(1, 3));
        fixture.owner.subscriptions().subscribeWarehouses(fixture.player, "project-b", Set.of(1, 2));
        fixture.owner.subscriptions().subscribeMaterials(fixture.player, "project-a");
        fixture.owner.subscriptions().subscribeMaterials(fixture.player, "project-b");
        ServerPlayer observer = fixture.addObserver();
        fixture.owner.subscriptions().subscribeWarehouses(observer, "project-b", Set.of(1, 2));
        fixture.owner.subscriptions().subscribeMaterials(observer, "project-b");

        fixture.reimportWithChangedHash("project-a");

        assertTrue(fixture.owner.staging().getWarehousesForSchematic("project-a").isEmpty(),
                "改 hash 重导入必须由外键级联清空旧仓库引用");
        assertEquals(Set.of(1, 2), fixture.owner.subscriptions().warehouseIds(fixture.player),
                "A 的旧引用应移除，B 的共享/独占仓库应保留");

        var containers = fixture.packetsFor(fixture.player, WarehouseContainerResponseS2CPacket.class);
        assertEquals(1, containers.size(), "引用刷新与普通内容推送不得向同一玩家重复发送并集");
        for (WarehouseContainerResponseS2CPacket packet : containers) {
            assertEquals(Set.of("0,64,0", "16,64,16"), positions(packet),
                    "任何一次发布都不得再带出 A 已失效的仓库 3");
        }
        var otherProjectContainers = fixture.packetsFor(observer, WarehouseContainerResponseS2CPacket.class);
        assertEquals(1, otherProjectContainers.size(), "共享仓库的其他项目订阅者仍需一次内容更新");
        assertEquals(Set.of("0,64,0", "16,64,16"), positions(otherProjectContainers.getFirst()));

        WarehouseAreaResponseS2CPacket areas = fixture.lastAreas();
        assertEquals(Set.of(1, 2, 3), areaIds(areas.warehouses()),
                "仓库定义本身未变，线框仍应包含全部全局仓库");
        assertEquals(Set.of(1, 2), Set.copyOf(areas.referencedIds()),
                "线框引用必须与刷新后的取货/材料引用集合一致");
    }

    /** 改 hash 重导入移除最后一个取货引用时，也必须收到空快照并清掉线框引用。 */
    @Test
    void changedHashReimportLastPickupReferencePushesEmptySnapshot() throws Exception {
        RealProjectionFixture fixture = realFixture(true);
        fixture.owner.subscriptions().subscribeWarehouses(fixture.player, "project-a", Set.of(1, 3));
        fixture.owner.subscriptions().subscribeMaterials(fixture.player, "project-a");

        fixture.reimportWithChangedHash("project-a");

        assertTrue(fixture.owner.subscriptions().warehouseIds(fixture.player).isEmpty());
        var containers = fixture.packets(WarehouseContainerResponseS2CPacket.class);
        assertEquals(1, containers.size(), "空并集只应发送刷新快照，普通脏发布跳过空并集");
        assertTrue(containers.getFirst().containers().isEmpty(),
                "最后一个引用移除必须发送空快照");

        WarehouseAreaResponseS2CPacket areas = fixture.lastAreas();
        assertTrue(areas.referencedIds().isEmpty(), "线框不得保留已失效的 referencedIds");
        assertEquals(Set.of(1, 2, 3), areaIds(areas.warehouses()));
    }

    @Test
    void changedHashForgetsOnlyDeletedGlobalMaterialIdsFromRealCollaborationCache() throws Exception {
        RealProjectionFixture fixture = realFixture(true);
        int oldA = fixture.seedMaterial("project-a", "minecraft:stone", 10);
        int oldB = fixture.seedMaterial("project-b", "minecraft:dirt", 20);
        assertNotEquals(oldA, oldB, "材料 ID 必须是跨项目全局分配");
        fixture.owner.collaboration().updatePlayerInventory("Player", "project-a", oldA, 17);
        fixture.owner.collaboration().updatePlayerInventory("Player", "project-b", oldB, 23);
        assertEquals(Map.of(oldA, 17, oldB, 23), fixture.cachedInventory("Player"));

        fixture.reimportWithChangedHash("project-a");

        assertEquals(Map.of(oldB, 23), fixture.cachedInventory("Player"),
                "真实提交后只清除 project-a 的旧全局 ID，其它项目派生背包保持不变");
    }

    private RealProjectionFixture realFixture() {
        return realFixture(false);
    }

    private RealProjectionFixture realFixture(boolean deferServerTasks) {
        RealProjectionFixture fixture = new RealProjectionFixture(deferServerTasks);
        realFixtures.add(fixture);
        return fixture;
    }

    private static Set<Integer> areaIds(List<StagingAreaConfigResponseS2CPacket.AreaInfo> areas) {
        return areas.stream().map(StagingAreaConfigResponseS2CPacket.AreaInfo::areaId)
                .collect(Collectors.toSet());
    }

    private static Set<String> positions(WarehouseContainerResponseS2CPacket packet) {
        return packet.containers().stream()
                .map(entry -> entry.posX() + "," + entry.posY() + "," + entry.posZ())
                .collect(Collectors.toSet());
    }

    /**
     * 真实 SQLite、LegacySchematicIngest、StagingAreaManager、LegacySubscriptions 与仓库投影
     * 夹具；只替换服务器、玩家和解析器。删除/改 hash 后的引用集合都来自真实外键级联。
     * 需要从真实摄取线程触发发布时，可把服务器任务排队到测试线程执行，既保留真实
     * ingest→schematicChanged 路径，也让静态网络 Mock 能捕获发布包。
     */
    private final class RealProjectionFixture {
        private final MinecraftServer server = mock(MinecraftServer.class);
        private final ServerLevel world = mock(ServerLevel.class);
        private final ServerPlayer player = mock(ServerPlayer.class);
        private final PlayerList playerList = mock(PlayerList.class);
        private final SchematicDatabase database = new SchematicDatabase();
        private final LitematicaParser parser = mock(LitematicaParser.class);
        private final boolean deferServerTasks;
        private final List<Runnable> queuedServerTasks = new CopyOnWriteArrayList<>();
        private final CountDownLatch serverTaskQueued = new CountDownLatch(1);
        private final List<CustomPacketPayload> packets = new ArrayList<>();
        private final List<ServerPlayer> recipients = new ArrayList<>();
        private final MockedStatic<ServerPlayNetworking> networking;
        private final LegacyServerContext owner;

        private RealProjectionFixture() {
            this(false);
        }

        private RealProjectionFixture(boolean deferServerTasks) {
            this.deferServerTasks = deferServerTasks;
            UUID playerId = UUID.randomUUID();
            when(player.getUUID()).thenReturn(playerId);
            when(player.getName()).thenReturn(Component.literal("Player"));
            when(player.level()).thenReturn(world);
            player.connection = mock(ServerGamePacketListenerImpl.class);
            when(world.getServer()).thenReturn(server);
            when(world.dimension()).thenReturn(Level.OVERWORLD);
            when(server.getPlayerList()).thenReturn(playerList);
            when(playerList.getPlayers()).thenReturn(List.of(player));
            when(playerList.getPlayer(playerId)).thenReturn(player);
            doAnswer(invocation -> {
                Runnable task = invocation.getArgument(0);
                if (deferServerTasks) {
                    queuedServerTasks.add(task);
                    serverTaskQueued.countDown();
                } else {
                    task.run();
                }
                return CompletableFuture.completedFuture(null);
            }).when(server).execute(any(Runnable.class));

            try {
                database.initialize(temporary.resolve("projection-" + UUID.randomUUID() + ".db").toString());
                database.executeUpdate("INSERT INTO schematics "
                                + "(id, name, file_path, uploaded_by, file_hash) VALUES (?, ?, ?, ?, ?)",
                        "project-a", "A", "a.litematic", "Old", "hash-a-1");
                database.executeUpdate("INSERT INTO schematics "
                                + "(id, name, file_path, uploaded_by, file_hash) VALUES (?, ?, ?, ?, ?)",
                        "project-b", "B", "b.litematic", "Old", "hash-b-1");
                seedWarehouse(1, "shared", 0, 0, 0, 9, 69, 9);
                seedWarehouse(2, "other", 16, 0, 16, 25, 69, 25);
                seedWarehouse(3, "deleted-only", 32, 0, 32, 41, 69, 41);
                seedReference("project-a", 1);
                seedReference("project-a", 3);
                seedReference("project-b", 1);
                seedReference("project-b", 2);
                seedContainer(1, 0, 64, 0, "minecraft:stone");
                seedContainer(2, 16, 64, 16, "minecraft:iron_ingot");
                seedContainer(3, 32, 64, 32, "minecraft:gold_ingot");
            } catch (SQLException error) {
                throw new AssertionError(error);
            }

            owner = new LegacyServerContext(server, temporary.resolve("world-" + UUID.randomUUID()), temporary,
                    database, new DatabaseQueryService(database), parser,
                    new CollaborationManager(database), new StagingAreaManager(database), System::nanoTime);
            LegacyServerRegistry.install(owner);
            owner.staging().loadWarehousesFromDb();
            assertTrue(ProtocolHandshake.recordHandshake(server, player, ProtocolVersion.CURRENT, "test"));

            networking = mockStatic(ServerPlayNetworking.class);
            networking.when(() -> ServerPlayNetworking.send(any(), any())).thenAnswer(invocation -> {
                recipients.add(invocation.getArgument(0));
                packets.add(invocation.getArgument(1));
                return null;
            });
        }

        private void seedWarehouse(int id, String name, int x1, int y1, int z1, int x2, int y2, int z2)
                throws SQLException {
            database.executeUpdate("INSERT INTO warehouses "
                            + "(id, name, world, x1, y1, z1, x2, y2, z2) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    id, name, "minecraft:overworld", x1, y1, z1, x2, y2, z2);
        }

        private void seedReference(String schematicId, int warehouseId) throws SQLException {
            database.executeUpdate("INSERT INTO schematic_warehouses (schematic_id, warehouse_id) "
                    + "VALUES (?, ?)", schematicId, warehouseId);
        }

        private void seedContainer(int warehouseId, int x, int y, int z, String itemId) throws SQLException {
            database.executeUpdate("INSERT INTO container_inventory "
                            + "(area_id, area_type, pos_x, pos_y, pos_z, item_id) "
                            + "VALUES (?, 'warehouse', ?, ?, ?, ?)",
                    warehouseId, x, y, z, itemId);
        }

        private int seedMaterial(String schematicId, String itemId, long count) throws SQLException {
            database.executeUpdate("INSERT INTO material_entries (schematic_id, item_id, count) VALUES (?, ?, ?)",
                    schematicId, itemId, count);
            try (var rows = database.executeQuery(
                    "SELECT id FROM material_entries WHERE schematic_id = ? AND item_id = ?", schematicId, itemId)) {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }

        @SuppressWarnings("unchecked")
        private Map<Integer, Integer> cachedInventory(String playerName) throws Exception {
            var field = CollaborationManager.class.getDeclaredField("playerInventories");
            field.setAccessible(true);
            var inventories = (Map<String, Map<Integer, Integer>>) field.get(owner.collaboration());
            return inventories.getOrDefault(playerName, Map.of());
        }

        /** 按 LegacySchematicIngest.deleteProjectRows 的生产顺序提交删除，再发布删除。 */
        private void deleteProject(String schematicId) throws SQLException {
            database.executeUpdate("DELETE FROM staging_area_inventory WHERE staging_area_id IN "
                    + "(SELECT id FROM staging_areas WHERE schematic_id = ?)", schematicId);
            database.executeUpdate("DELETE FROM staging_areas WHERE schematic_id = ?", schematicId);
            database.executeUpdate("DELETE FROM material_entries WHERE schematic_id = ?", schematicId);
            database.executeUpdate("DELETE FROM schematics WHERE id = ?", schematicId);
            assertTrue(owner.staging().getWarehousesForSchematic(schematicId).isEmpty(),
                    "删除 schematics 行后仓库引用必须由外键级联清空");
            owner.schematicRemoved(schematicId);
        }

        /**
         * 提交一次真实文件监听口径的 changed-hash 摄取，并在测试线程执行值守的服务器
         * 发布任务。数据库替换、外键级联和 {@code schematicChanged} 均由生产代码完成。
         */
        private void reimportWithChangedHash(String schematicId) {
            Path file;
            try {
                Path folder = Files.createDirectories(
                        temporary.resolve("reimport-" + UUID.randomUUID()));
                file = folder.resolve(schematicId + ".litematic");
                Files.writeString(file, "changed");
            } catch (Exception error) {
                throw new AssertionError(error);
            }
            when(parser.parseAsync(anyString())).thenReturn(CompletableFuture.completedFuture(List.of(
                    new MaterialEntry(0, new ItemStack(Items.STONE), 10))));
            LegacySchematicIngest.Job job = owner.ingest().submit(new LegacySchematicIngest.Metadata(
                    schematicId, "changed-" + schematicId, file, "hash-" + schematicId + "-2",
                    "Player", LegacySchematicIngest.Source.WATCHER, false));
            assertNotNull(job, "真实摄取必须接受当前上下文的 changed-hash 任务");
            try {
                job.completion().get(5, TimeUnit.SECONDS);
                assertTrue(serverTaskQueued.await(5, TimeUnit.SECONDS),
                        "摄取完成应触发 schematicChanged 并排队到服务器线程");
            } catch (Exception error) {
                throw new AssertionError(error);
            }
            List<Runnable> queued = List.copyOf(queuedServerTasks);
            queuedServerTasks.clear();
            queued.forEach(Runnable::run);
        }

        private ServerPlayer addObserver() {
            ServerPlayer observer = mock(ServerPlayer.class);
            UUID observerId = UUID.randomUUID();
            when(observer.getUUID()).thenReturn(observerId);
            when(observer.getName()).thenReturn(Component.literal("Observer"));
            when(observer.level()).thenReturn(world);
            observer.connection = mock(ServerGamePacketListenerImpl.class);
            when(playerList.getPlayer(observerId)).thenReturn(observer);
            when(playerList.getPlayers()).thenReturn(List.of(player, observer));
            assertTrue(ProtocolHandshake.recordHandshake(server, observer, ProtocolVersion.CURRENT, "test"));
            return observer;
        }

        private <T extends CustomPacketPayload> List<T> packetsFor(ServerPlayer recipient, Class<T> type) {
            List<T> result = new ArrayList<>();
            for (int index = 0; index < packets.size(); index++) {
                if (recipients.get(index) == recipient && type.isInstance(packets.get(index))) {
                    result.add(type.cast(packets.get(index)));
                }
            }
            return result;
        }

        private WarehouseAreaResponseS2CPacket lastAreas() {
            var areas = packets(WarehouseAreaResponseS2CPacket.class);
            assertFalse(areas.isEmpty(), "删除后必须向材料订阅者刷新 referencedIds");
            return areas.getLast();
        }

        private <T extends CustomPacketPayload> List<T> packets(Class<T> type) {
            return packets.stream().filter(type::isInstance).map(type::cast).toList();
        }

        private void close() {
            try {
                LegacyServerRegistry.close(server);
            } finally {
                networking.close();
            }
        }
    }

    private Fixture fixture() {
        Fixture fixture = new Fixture();
        fixtures.add(fixture);
        LegacyServerRegistry.install(fixture.owner);
        clearInvocations(fixture.staging, fixture.collaboration);
        return fixture;
    }

    private final class Fixture {
        private final MinecraftServer server = mock(MinecraftServer.class);
        private final ServerLevel world = mock(ServerLevel.class);
        private final ServerPlayer player = mock(ServerPlayer.class);
        private final SchematicDatabase database = mock(SchematicDatabase.class);
        private final DatabaseQueryService query = mock(DatabaseQueryService.class);
        private final LitematicaParser parser = mock(LitematicaParser.class);
        private final CollaborationManager collaboration = mock(CollaborationManager.class);
        private final StagingAreaManager staging = mock(StagingAreaManager.class);
        private final List<Runnable> queued = new ArrayList<>();
        private final AtomicLong clock = new AtomicLong();
        private final LegacyServerContext owner;

        private Fixture() {
            UUID id = UUID.randomUUID();
            when(world.getServer()).thenReturn(server);
            when(player.level()).thenReturn(world);
            when(player.getUUID()).thenReturn(id);
            when(player.getName()).thenReturn(Component.literal("Player"));
            player.connection = mock(ServerGamePacketListenerImpl.class);
            PlayerList players = mock(PlayerList.class);
            when(server.getPlayerList()).thenReturn(players);
            when(players.getPlayer(id)).thenReturn(player);
            when(players.getPlayers()).thenReturn(List.of(player));
            when(parser.parseAsync(anyString())).thenReturn(new CompletableFuture<>());
            when(staging.getAllWarehouses()).thenReturn(List.of());
            doAnswer(invocation -> {
                queued.add(invocation.getArgument(0));
                return null;
            }).when(server).execute(any(Runnable.class));
            owner = new LegacyServerContext(server, temporary.resolve(id.toString()), temporary,
                    database, query, parser, collaboration, staging, clock::get);
        }
    }
}
