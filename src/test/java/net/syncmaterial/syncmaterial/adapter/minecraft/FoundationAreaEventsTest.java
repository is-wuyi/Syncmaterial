package net.syncmaterial.syncmaterial.adapter.minecraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.syncmaterial.syncmaterial.TestGameBootstrap;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaInventoryView;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.core.ChunkKey;
import net.syncmaterial.syncmaterial.core.ContainerKey;
import net.syncmaterial.syncmaterial.core.ContainerObservation;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.server.area.AreaScanService;
import net.syncmaterial.syncmaterial.server.area.AreaSnapshotSource;
import net.syncmaterial.syncmaterial.server.area.ChunkScanCursor;
import net.syncmaterial.syncmaterial.server.area.ChunkScanFilter;
import net.syncmaterial.syncmaterial.server.area.ChunkScanSlice;
import net.syncmaterial.syncmaterial.server.area.ScanBudget;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;
import net.syncmaterial.syncmaterial.server.storage.AreaScanStore;
import net.syncmaterial.syncmaterial.server.storage.SqliteProjectStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

/**
 * Bridge/service boundary checks for real block-entity events. The scanner used here is
 * the production {@link AreaScanService} over the production SQLite store, so "inside an
 * area" is decided by the same exact {@link AreaBounds} predicate on both boundaries
 * instead of a mocked chunk-level approximation.
 */
class FoundationAreaEventsTest {
    private static final String WORLD = "minecraft:overworld";
    private static final String PROJECT = "project-a";
    private static final UUID RUNTIME = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
    private static final AreaBounds BOUNDS = new AreaBounds(0, 0, 0, 7, 10, 15);
    private static final ChunkKey CHUNK = new ChunkKey(WORLD, 0, 0);
    /** In chunk 0,0 and exactly on the inclusive maximum corner of {@link #BOUNDS}. */
    private static final BlockPos INSIDE = new BlockPos(7, 10, 15);
    /** Same chunk 0,0, one block past the area's x limit. */
    private static final BlockPos OUTSIDE = new BlockPos(9, 1, 1);

    @TempDir
    Path tempDir;

    private SqliteProjectStore store;
    private AreaScanService service;
    private FakeSource source;
    private int areaId;
    private MinecraftServer server;
    private ServerLevel level;
    private ServerChunkCache chunkSource;
    private LevelChunk chunk;
    private MockedStatic<ServerRuntimeRegistry> registry;
    private MockedStatic<McCompat> compat;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        TestGameBootstrap.bindDataComponents();
    }

    @BeforeEach
    void setUp() throws Exception {
        store = SqliteProjectStore.open(tempDir.resolve("bridge.sqlite"));
        store.ingest(new SchematicMetadata(PROJECT, "Project", Path.of("fixture.litematic"), "hash",
                        new PlayerIdentity(UUID.randomUUID(), "Owner")),
                List.of(new MaterialCount("minecraft:stone", 128))).get(5, TimeUnit.SECONDS);
        areaId = store.addArea(PROJECT, AreaKind.STAGING_AREA,
                new AreaSpec("Area", WORLD, BOUNDS)).get(5, TimeUnit.SECONDS).id();

        service = new AreaScanService(RUNTIME, ignored -> {
        }, store);
        source = new FakeSource();
        source.containers.put(new ContainerKey(WORLD, 1, 1, 1), observation(1, 1, 1, "minecraft:stone", 5));
        source.containers.put(new ContainerKey(WORLD, 7, 10, 15), observation(7, 10, 15, "minecraft:dirt", 2));
        service.attachSource(source);
        tickUntil("the area catalog must be applied", () -> service.configuration().isPresent());
        tickUntil("the initial chunk scan must settle",
                () -> coverageStateOrNull() == AreaScanStore.CoverageState.COMPLETE && !service.hasPendingWork());

        server = mock(MinecraftServer.class);
        level = mock(ServerLevel.class);
        chunkSource = mock(ServerChunkCache.class);
        chunk = mock(LevelChunk.class);
        when(level.getServer()).thenReturn(server);
        when(level.getChunkSource()).thenReturn(chunkSource);
        when(chunkSource.getChunkNow(0, 0)).thenReturn(chunk);
        when(chunk.getBlockEntities()).thenReturn(Map.<BlockPos, BlockEntity>of());
        when(chunk.getBlockEntitiesPos()).thenReturn(Set.of());
        when(server.getAllLevels()).thenReturn(List.of(level));

        ServerRuntime runtime = mock(ServerRuntime.class);
        when(runtime.areas()).thenReturn(service);
        registry = mockStatic(ServerRuntimeRegistry.class);
        registry.when(() -> ServerRuntimeRegistry.get(server)).thenReturn(runtime);
        compat = mockStatic(McCompat.class);
        compat.when(() -> McCompat.dimensionId(any())).thenReturn(WORLD);
    }

    @AfterEach
    void tearDown() {
        if (registry != null) {
            registry.close();
        }
        if (compat != null) {
            compat.close();
        }
        if (service != null) {
            service.close();
        }
        if (store != null) {
            store.close();
        }
        if (server != null) {
            FoundationAreaEvents.clear(server);
        }
    }

    @Test
    void sameChunkOutOfAreaChangeDoesNotInvalidateOrScan() {
        long revision = revision();

        // Both layers decide synchronously; an ignored event submits no storage work at all.
        FoundationAreaEvents.containerChanged(level, OUTSIDE);

        assertEquals(revision, revision(),
                "a same-chunk position outside every area must not fence the coverage row");
        assertEquals(AreaScanStore.CoverageState.COMPLETE, coverageStateOrNull());
        assertFalse(service.hasPendingWork(), "an ignored event must not start scan work");
    }

    @Test
    void sameChunkOutOfAreaRemovalSuspicionIsNeitherInvalidatedNorQueued() {
        long revision = revision();

        FoundationAreaEvents.containerRemovalSuspected(level, OUTSIDE);

        assertEquals(0, FoundationAreaEvents.pendingCount(server),
                "an out-of-area removal must not enter the bounded verification queue");
        assertEquals(revision, revision(),
                "an out-of-area removal suspicion must not fence the coverage row");
        assertEquals(AreaScanStore.CoverageState.COMPLETE, coverageStateOrNull());
        assertFalse(service.hasPendingWork());
    }

    @Test
    void insideAreaChangeUsesTheSameExactBoundsAsTheService() {
        ContainerKey key = new ContainerKey(WORLD, 7, 10, 15);
        long revision = revision();
        source.containers.put(key, observation(7, 10, 15, "minecraft:dirt", 4));

        FoundationAreaEvents.containerChanged(level, INSIDE);

        tickUntil("the inside change must commit a dirty update", () -> revision() > revision);
        tickUntil("the scanner must settle after the dirty update", () -> !service.hasPendingWork());
        assertEquals(AreaScanStore.CoverageState.COMPLETE, coverageStateOrNull());
        assertEquals(4L, staging().getOrDefault("minecraft:dirt", 0L),
                "the inclusive maximum corner belongs to the area and must be observable");
    }

    @Test
    void insideAreaRemovalSuspicionIsAppliedOnlyAfterItsDeferredVerification() {
        ContainerKey key = new ContainerKey(WORLD, 7, 10, 15);
        long revision = revision();

        FoundationAreaEvents.containerRemovalSuspected(level, INSIDE);
        assertEquals(1, FoundationAreaEvents.pendingCount(server));
        assertEquals(2L, staging().getOrDefault("minecraft:dirt", 0L),
                "the immediate fence must not delete the source before verification");

        source.containers.remove(key);
        FoundationAreaEvents.drain(server);
        FoundationAreaEvents.drain(server);
        assertEquals(0, FoundationAreaEvents.pendingCount(server));

        tickUntil("the verified removal must commit", () -> revision() > revision);
        tickUntil("the scanner must settle after the removal", () -> !service.hasPendingWork());
        assertEquals(AreaScanStore.CoverageState.COMPLETE, coverageStateOrNull());
        assertFalse(staging().containsKey("minecraft:dirt"),
                "a verified removal inside the area must delete the source");
    }

    @Test
    void pendingPositionRemovalIsTreatedAsUnknownInsteadOfDeletion() {
        stubPendingBlockEntity(INSIDE);

        FoundationAreaEvents.containerRemovalSuspected(level, INSIDE);
        FoundationAreaEvents.drain(server);
        FoundationAreaEvents.drain(server);
        assertEquals(0, FoundationAreaEvents.pendingCount(server));

        tickUntil("the unknown change must settle", () -> !service.hasPendingWork());
        assertEquals(AreaScanStore.CoverageState.COMPLETE, coverageStateOrNull());
        assertEquals(2L, staging().getOrDefault("minecraft:dirt", 0L),
                "a pending block entity is unknown and keeps the last-known source");
    }

    @Test
    void removedPositionThatNowHoldsAContainerIsTreatedAsChangeInsteadOfDeletion() {
        ChestBlockEntity replacement = new ChestBlockEntity(INSIDE, Blocks.CHEST.defaultBlockState());
        when(chunk.getBlockEntities()).thenReturn(Map.of(INSIDE, (BlockEntity) replacement));

        FoundationAreaEvents.containerRemovalSuspected(level, INSIDE);
        FoundationAreaEvents.drain(server);
        FoundationAreaEvents.drain(server);
        assertEquals(0, FoundationAreaEvents.pendingCount(server));

        tickUntil("the replacement change must settle", () -> !service.hasPendingWork());
        assertEquals(AreaScanStore.CoverageState.COMPLETE, coverageStateOrNull());
        assertEquals(2L, staging().getOrDefault("minecraft:dirt", 0L),
                "a live container at the same position must keep the source");
    }

    @Test
    void removalVerificationOnAnUnloadedChunkKeepsLastKnownRows() {
        when(chunkSource.getChunkNow(0, 0)).thenReturn(null);

        FoundationAreaEvents.containerRemovalSuspected(level, INSIDE);
        FoundationAreaEvents.drain(server);
        FoundationAreaEvents.drain(server);
        assertEquals(0, FoundationAreaEvents.pendingCount(server));

        tickUntil("the fence must settle", () -> !service.hasPendingWork());
        assertEquals(AreaScanStore.CoverageState.COMPLETE, coverageStateOrNull());
        assertEquals(2L, staging().getOrDefault("minecraft:dirt", 0L),
                "an unloaded chunk keeps the canonical rows instead of deleting them");
    }

    private long revision() {
        return store.areaScanStore().inventoryRevision().join();
    }

    private AreaScanStore.CoverageState coverageStateOrNull() {
        List<AreaScanStore.ChunkCoverage> rows = store.areaScanStore().coverage(areaId).join();
        return rows.size() == 1 ? rows.get(0).state() : null;
    }

    private Map<String, Long> staging() {
        AreaInventoryView inventory = store.snapshot(PROJECT).join().orElseThrow().inventory();
        return inventory.staging();
    }


    private void tickUntil(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            tickOnce();
        }
        fail(description);
    }

    /**
     * One production tick, throttled so the test does not spin millions of ticks while a
     * storage future is still in flight. The scanner's periodic reconcile interval is
     * tick-based; without the pause a fast loop would re-request a scan hundreds of times
     * per async round trip, which real servers (50 ms ticks) cannot do.
     */
    private void tickOnce() {
        service.tick();
        try {
            Thread.sleep(1);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            fail("interrupted while ticking the scanner");
        }
    }

    /**
     * Makes {@link MinecraftAreaSnapshotSource#pendingPositions} report one pending-NBT
     * position. The platform mixin is woven into the test classpath, so a mocked
     * {@code LevelChunk} implements the accessor interface and Mockito answers it with an
     * empty map; stub that accessor instead of the vanilla fallback when it is present.
     */
    @SuppressWarnings("unchecked")
    private void stubPendingBlockEntity(BlockPos pos) {
        try {
            Class<?> accessorOwner = Class.forName(
                    "net.syncmaterial.syncmaterial.mixin.ChunkAccessMixin");
            if (!accessorOwner.isInstance(chunk)) {
                when(chunk.getBlockEntitiesPos()).thenReturn(Set.of(pos));
                return;
            }
            java.lang.reflect.Method accessor =
                    accessorOwner.getMethod("syncmaterial$pendingBlockEntities");
            Map<BlockPos, net.minecraft.nbt.CompoundTag> pending =
                    (Map<BlockPos, net.minecraft.nbt.CompoundTag>) accessor.invoke(chunk);
            when(pending).thenReturn(Map.of(pos, mock(net.minecraft.nbt.CompoundTag.class)));
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("cannot stub the pending block-entity accessor", error);
        }
    }

    private static ContainerObservation observation(int x, int y, int z, String item, long count) {
        return new ContainerObservation(new ContainerKey(WORLD, x, y, z), Map.of(item, count), "");
    }

    /** Passive source over one loaded chunk; the same projection the platform source makes. */
    private static final class FakeSource implements AreaSnapshotSource {
        private final Map<ContainerKey, ContainerObservation> containers = new LinkedHashMap<>();

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public Set<ChunkKey> loadedChunks() {
            return Set.of(CHUNK);
        }

        @Override
        public boolean isChunkLoaded(ChunkKey chunk) {
            return CHUNK.equals(chunk);
        }

        @Override
        public ChunkScanSlice scanChunk(ChunkKey chunk, ChunkScanFilter filter, ChunkScanCursor cursor,
                                        ScanBudget budget) {
            if (!CHUNK.equals(chunk)) {
                return ChunkScanSlice.notLoaded();
            }
            List<ContainerObservation> observations = new ArrayList<>();
            for (ContainerObservation observation : containers.values()) {
                ContainerKey key = observation.key();
                if (filter.accepts(key.x(), key.y(), key.z())) {
                    observations.add(observation);
                }
            }
            return ChunkScanSlice.complete(observations, observations.size(), observations.size());
        }

        @Override
        public ContainerReadResult readContainers(ChunkKey chunk, ChunkScanFilter filter,
                                                Set<ContainerKey> keys, ScanBudget budget) {
            if (!CHUNK.equals(chunk)) {
                return ContainerReadResult.notLoaded();
            }
            List<ContainerObservation> observations = new ArrayList<>();
            for (ContainerKey key : keys) {
                ContainerObservation observation = containers.get(key);
                if (observation != null && filter.accepts(key.x(), key.y(), key.z())) {
                    observations.add(observation);
                }
            }
            return new ContainerReadResult(observations, true, false, observations.size(), observations.size());
        }
    }
}
