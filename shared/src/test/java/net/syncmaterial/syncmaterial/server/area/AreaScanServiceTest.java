package net.syncmaterial.syncmaterial.server.area;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaCatalog;
import net.syncmaterial.syncmaterial.core.AreaDefinition;
import net.syncmaterial.syncmaterial.core.AreaInventoryView;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.core.ChunkKey;
import net.syncmaterial.syncmaterial.core.ContainerKey;
import net.syncmaterial.syncmaterial.core.ContainerObservation;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.ProjectSnapshot;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.server.storage.AreaScanStore;
import net.syncmaterial.syncmaterial.server.storage.SqliteProjectStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class AreaScanServiceTest {
    private static final String WORLD = "minecraft:overworld";
    private static final String NETHER = "minecraft:the_nether";
    private static final String PROJECT = "project-a";
    private static final UUID RUNTIME = UUID.fromString("00000000-0000-0000-0000-0000000000aa");

    @TempDir
    Path tempDir;

    @Test
    void overlappingAreasShareOneChunkReadAndApplyPerArea() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.backend.areas.add(area(2, PROJECT, 8, 31, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(10, 1, 1, "minecraft:stone", 5)));

        fixture.loaded(0, 0);
        fixture.runTicks(12);

        assertEquals(1, fixture.source.scanCalls, "overlapping areas must share one chunk read");
        assertEquals(2, fixture.backend.chunkApplies.size(), "each area gets its own coverage write");
        assertEquals(1, fixture.backend.chunkApplies.get(0).observations().size());
        assertEquals(1, fixture.backend.chunkApplies.get(1).observations().size());
    }

    @Test
    void incompleteChunkReadAbandonsTokensWithoutApplyingOrSpinning() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        fixture.source.scripted.put(chunk, new ArrayList<>(List.of(ChunkScanSlice.incomplete())));
        fixture.loaded(0, 0);

        fixture.runTicks(20);

        assertEquals(1, fixture.source.scanCalls, "an incomplete read must not be retried every tick");
        assertEquals(0, fixture.backend.chunkApplies.size(), "no partial or empty snapshot may commit");
        assertTrue(fixture.backend.abandoned > 0, "scan tokens must be abandoned so storage stays stale");
    }

    @Test
    void rescanReportsSourceFailureInsteadOfClaimingAllLoadedScanned() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        fixture.source.scripted.put(chunk, new ArrayList<>(List.of(
                ChunkScanSlice.incomplete(),
                ChunkScanSlice.incomplete())));
        fixture.loaded(0, 0);

        CompletableFuture<AreaScanService.RescanResult> future = fixture.service.rescan(PROJECT);
        fixture.runTicks(30);

        assertTrue(future.isDone());
        AreaScanService.RescanResult result = future.join();
        assertFalse(result.success(), "a failed source read must not report rescan success");
        assertTrue(result.message().contains("源读取失败"), result.message());
    }

    @Test
    void watermarkCompletionBroadcastsSettledProjectAfterPendingReasonClears() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.backend.deferRevision = true;
        fixture.loaded(0, 0);
        fixture.runTicks(15);

        assertTrue(fixture.broadcasts.contains(PROJECT), "the apply still broadcasts before the watermark settles");
        assertFalse(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)),
                "a pending watermark must keep the project not-current");

        fixture.broadcasts.clear();
        fixture.backend.completeRevisions();
        fixture.runTicks(5);

        assertTrue(fixture.broadcasts.contains(PROJECT),
                "the settled known=true state must be published after pending reasons clear");
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)));
    }

    @Test
    void dirtyRemovalIsOnlySubmittedToAreasThatContainIt() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 7, 0, 15));
        fixture.backend.areas.add(area(2, PROJECT, 8, 15, 0, 15));
        ContainerKey right = key(10, 1, 1);
        fixture.source.full.put(chunk(0, 0), List.of(
                observation(1, 1, 1, "minecraft:stone", 5),
                observation(10, 1, 1, "minecraft:dirt", 2)));
        fixture.loaded(0, 0);
        fixture.runTicks(15);
        assertEquals(2, fixture.backend.chunkApplies.size());
        fixture.resetCounters();

        fixture.service.containerRemoved(right);
        fixture.runTicks(15);

        assertEquals(2, fixture.backend.dirtyApplies.size(), "each overlapping area gets its own dirty token");
        AppliedDirty first = fixture.backend.dirtyApplies.stream()
                .filter(applied -> applied.token().areaId() == 1).findFirst().orElseThrow();
        AppliedDirty second = fixture.backend.dirtyApplies.stream()
                .filter(applied -> applied.token().areaId() == 2).findFirst().orElseThrow();
        assertTrue(first.removals().isEmpty(), "an out-of-bounds removal must not be sent to area 1");
        assertEquals(List.of(right), second.removals());
        assertEquals(0, fixture.source.scanCalls, "a filtered dirty removal must not force a full rescan");
    }

    @Test
    void emptyObservedChunkCommitsEmptyListNotUnknown() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.loaded(0, 0);
        fixture.runTicks(12);

        assertEquals(1, fixture.backend.chunkApplies.size());
        assertTrue(fixture.backend.chunkApplies.get(0).observations().isEmpty());
        assertTrue(fixture.backend.complete.contains(chunk(0, 0)));
    }

    @Test
    void selectedDirtyUpdateRunsAfterCoalescedInvalidationAndBroadcasts() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        fixture.resetCounters();

        ContainerKey key = key(1, 1, 1);
        fixture.source.selected.put(key, observation(1, 1, 1, "minecraft:stone", 9));
        fixture.service.containerChanged(key);
        fixture.service.containerChanged(key);

        assertEquals(1, fixture.backend.invalidated.size(), "one event burst, one fence bump");
        fixture.runTicks(12);
        assertEquals(1, fixture.backend.dirtyApplies.size());
        assertEquals(List.of(observation(1, 1, 1, "minecraft:stone", 9)),
                fixture.backend.dirtyApplies.get(0).upserts());
        assertTrue(fixture.broadcasts.contains(PROJECT));
        assertEquals(0, fixture.source.scanCalls, "selected dirty update must not rescan the chunk");
    }

    @Test
    void dirtyDuringCursorInvalidatesAndNeverCommitsOldSnapshot() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        fixture.source.full.put(chunk, List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        assertEquals(1, fixture.backend.chunkApplies.size(), "baseline must be COMPLETE before rescan");
        fixture.resetCounters();

        fixture.source.scripted.put(chunk, new ArrayList<>(List.of(
                new ChunkScanSlice(List.of(observation(1, 1, 1, "minecraft:stone", 5)),
                        ChunkScanCursor.of(List.of(key(1, 1, 1)), List.of()),
                        false, true, 1, 1))));
        fixture.source.full.put(chunk, List.of(observation(1, 1, 1, "minecraft:stone", 7)));
        fixture.service.rescan(PROJECT);
        for (int i = 0; i < 12 && fixture.source.scanCalls == 0; i++) {
            fixture.service.tick();
        }
        // The rescan has read a partial old snapshot (5) but has not applied it yet.
        assertEquals(1, fixture.source.scanCalls);

        fixture.source.selected.put(key(1, 1, 1), observation(1, 1, 1, "minecraft:stone", 8));
        fixture.service.containerChanged(key(1, 1, 1));
        fixture.runTicks(20);

        assertTrue(fixture.backend.abandoned > 0, "in-flight full-scan tokens must be abandoned");
        assertTrue(fixture.backend.chunkApplies.stream().noneMatch(a -> containsCount(a, "minecraft:stone", 5)),
                "the stale partial snapshot must never commit");
        boolean freshFull = fixture.backend.chunkApplies.stream()
                .anyMatch(a -> containsCount(a, "minecraft:stone", 7));
        boolean freshDirty = fixture.backend.dirtyApplies.stream()
                .anyMatch(a -> a.upserts().stream().anyMatch(o -> Long.valueOf(8).equals(o.counts().get("minecraft:stone"))));
        assertTrue(freshFull || freshDirty, "a newer full read or selected dirty update must win");
    }

    @Test
    void destroyedSourceIsRemovedOnlyWhileLoadedAndUnloadKeepsLastKnownRows() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        fixture.source.full.put(chunk, List.of(
                observation(1, 1, 1, "minecraft:stone", 5),
                observation(2, 1, 2, "minecraft:dirt", 2)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        fixture.resetCounters();

        ContainerKey removed = key(2, 1, 2);
        fixture.service.containerRemoved(removed);
        fixture.runTicks(12);
        assertEquals(1, fixture.backend.dirtyApplies.size());
        assertEquals(List.of(removed), fixture.backend.dirtyApplies.get(0).removals());

        fixture.resetCounters();
        fixture.service.chunkUnloaded(chunk);
        fixture.runTicks(12);
        assertTrue(fixture.backend.stales.isEmpty(), "unload must not stale last-known rows");
        assertTrue(fixture.backend.complete.contains(chunk), "the completed chunk stays fresh after unload");
        assertTrue(fixture.backend.chunkApplies.isEmpty(), "unload must not commit an empty chunk");
        assertTrue(fixture.backend.dirtyApplies.isEmpty(), "unload must preserve canonical last-known rows");
    }

    @Test
    void unloadedChunkNeverAppliesEmptyAndReloadRescans() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        fixture.source.full.put(chunk, List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        fixture.service.chunkUnloaded(chunk);
        fixture.runTicks(4);
        fixture.resetCounters();

        fixture.source.loaded.remove(chunk);
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        assertEquals(1, fixture.backend.stales.size() + fixture.backend.chunkApplies.size());
        assertTrue(fixture.backend.chunkApplies.isEmpty() || fixture.backend.chunkApplies.get(0).observations().size() == 1);
    }

    @Test
    void rescanWaitsForLoadedWorkAndReportsUnloadedChunks() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 31, 0, 15)); // two chunks
        fixture.backend.projects.add(PROJECT);
        ChunkKey loaded = chunk(0, 0);
        fixture.source.full.put(loaded, List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);

        CompletableFuture<AreaScanService.RescanResult> future = fixture.service.rescan(PROJECT);
        fixture.runTicks(2);
        assertFalse(future.isDone(), "rescan must not complete before the loaded chunk scan");

        fixture.runTicks(30);
        assertTrue(future.isDone());
        AreaScanService.RescanResult result = future.join();
        assertTrue(result.success());
        assertTrue(result.message().contains("1 个区块未加载"), result.message());
        assertTrue(fixture.backend.chunkApplies.size() >= 1);
    }

    @Test
    void rescanRejectsMissingProject() {
        Fixture fixture = new Fixture();
        fixture.runTicks(3);
        CompletableFuture<AreaScanService.RescanResult> future = fixture.service.rescan("missing");
        fixture.runTicks(6);
        assertTrue(future.isDone());
        AreaScanService.RescanResult result = future.join();
        assertFalse(result.success());
        assertTrue(result.message().contains("项目不存在"), result.message());
    }

    @Test
    void fenceRejectsOldViewAfterDirtyCommitAndPendingWork() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        ContainerKey key = key(1, 1, 1);
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(15);

        long committed = fixture.backend.revision;
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, view(true, committed)));

        fixture.source.selected.put(key, observation(1, 1, 1, "minecraft:stone", 6));
        fixture.service.containerChanged(key);
        assertFalse(fixture.service.isInventoryCurrent(PROJECT, view(true, committed)),
                "pending invalidation must block readiness immediately");
        fixture.runTicks(15);
        assertFalse(fixture.service.isInventoryCurrent(PROJECT, view(true, committed)),
                "an old committed revision is not current after a newer watermark");
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)));
        assertFalse(fixture.service.isInventoryCurrent(PROJECT, view(false, fixture.backend.revision)),
                "storage unknown must stay not-ready");
    }

    @Test
    void dimensionFenceIsolatesPendingReasonsButKeepsGlobalRevision() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, WORLD, 0, 15, 0, 15));
        fixture.backend.areas.add(area(2, PROJECT, NETHER, 0, 15, 0, 15));
        ChunkKey overworld = chunk(WORLD, 0, 0);
        ChunkKey nether = chunk(NETHER, 0, 0);
        fixture.source.loaded.add(overworld);
        fixture.source.loaded.add(nether);
        fixture.service.chunkLoaded(overworld);
        fixture.service.chunkLoaded(nether);
        fixture.runTicks(15);

        long settledRevision = fixture.backend.revision;
        AreaInventoryView settled = view(true, settledRevision);
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, settled));
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, settled, WORLD));
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, settled, NETHER));

        fixture.backend.failInvalidation = true;
        fixture.service.containerChanged(key(1, 1, 1));
        fixture.runTicks(6);

        assertFalse(fixture.service.isInventoryCurrent(PROJECT, settled),
                "the original full-project fence must still block on any dimension");
        assertFalse(fixture.service.isInventoryCurrent(PROJECT, settled, WORLD),
                "a pending overworld reason must block overworld pickup");
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, settled, NETHER),
                "the same pending reason must not block fresh nether pickup");

        fixture.backend.failInvalidation = false;
        fixture.advance(AreaScanService.AUTO_RETRY_NANOS);
        fixture.runTicks(12);
        tickUntil(fixture.service, () -> "overworld dirty retry settles", () -> !fixture.service.hasPendingWork());

        assertFalse(fixture.service.isInventoryCurrent(PROJECT, settled, NETHER),
                "a nether view sampled before the overworld commit must fail the global revision fence");
        AreaInventoryView latest = view(true, fixture.backend.revision);
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, latest, NETHER),
                "a newly sampled nether view becomes current once its own dimension has no pending reason");
    }

    @Test
    void budgetedCursorSpansTicksAndAccountsSlots() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        List<ContainerKey> keys = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            keys.add(key(i, 1, i));
        }
        fixture.source.scripted.put(chunk, new ArrayList<>(List.of(
                new ChunkScanSlice(List.of(), ChunkScanCursor.of(keys, List.of()), false, true, 0, 0),
                new ChunkScanSlice(List.of(), ChunkScanCursor.of(keys, List.of()), false, true, 0, 0),
                ChunkScanSlice.complete(List.of(), 8, 8))));
        fixture.loaded(0, 0);

        fixture.service.tick();
        fixture.service.tick();
        fixture.service.tick();
        assertEquals(1, fixture.source.scanCalls);
        fixture.runTicks(10);
        assertEquals(3, fixture.source.scanCalls);
        assertTrue(fixture.source.maxSlotsPerCall <= AreaScanService.MAX_SLOTS_PER_TICK);
        assertEquals(1, fixture.backend.chunkApplies.size());
    }

    @Test
    void pendingBlockEntityPositionsBecomeOpaqueObservations() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        ContainerObservation opaque = new ContainerObservation(key(3, 2, 3), Map.of(), "pending block entity");
        fixture.source.full.put(chunk, List.of(opaque));
        fixture.loaded(0, 0);
        fixture.runTicks(12);

        assertEquals(1, fixture.backend.chunkApplies.size());
        assertEquals("pending block entity",
                fixture.backend.chunkApplies.get(0).observations().get(0).warning());
    }

    @Test
    void delayedBeginTokensAreNotCancelledBeforeTheyArriveAndDirtyStillWins() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.backend.deferChunkBegins = true;
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 7)));
        fixture.loaded(0, 0);

        fixture.runTicks(6);
        assertEquals(1, fixture.backend.pendingBegins.size(), "begin callback is deliberately delayed");
        assertEquals(0, fixture.source.scanCalls);

        fixture.source.selected.put(key(1, 1, 1), observation(1, 1, 1, "minecraft:stone", 8));
        fixture.service.containerChanged(key(1, 1, 1));
        fixture.runTicks(2);
        assertTrue(fixture.backend.abandoned == 0,
                "an event during BEGINS must not cancel before the token future arrives");

        fixture.backend.completeChunkBegins();
        fixture.runTicks(30);
        assertTrue(fixture.backend.abandoned > 0, "the stale begin result is abandoned after the dirty event");
        boolean freshFull = fixture.backend.chunkApplies.stream()
                .anyMatch(a -> containsCount(a, "minecraft:stone", 7));
        boolean freshDirty = fixture.backend.dirtyApplies.stream()
                .anyMatch(a -> a.upserts().stream().anyMatch(o -> Long.valueOf(8).equals(o.counts().get("minecraft:stone"))));
        assertTrue(freshFull || freshDirty);
    }

    @Test
    void dirtyApplyWaitsForCoalescedInvalidationFence() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        fixture.resetCounters();

        fixture.backend.deferInvalidation = true;
        ContainerKey key = key(1, 1, 1);
        fixture.source.selected.put(key, observation(1, 1, 1, "minecraft:stone", 9));
        fixture.service.containerChanged(key);
        fixture.runTicks(8);
        assertEquals(1, fixture.backend.invalidationCalls, "one event burst opens one fence transaction");
        assertEquals(0, fixture.source.dirtyReads, "the dirty read must wait for the fence commit");
        assertEquals(0, fixture.backend.dirtyApplies.size());

        fixture.backend.completeInvalidations();
        fixture.runTicks(12);
        assertEquals(1, fixture.backend.dirtyApplies.size(), "the deferred event applies after the fence settles");
        assertTrue(fixture.broadcasts.contains(PROJECT));
    }

    @Test
    void closeDrainsQueuedDirtyBeginTokensAndAbandonsThem() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        fixture.resetCounters();

        fixture.backend.deferContainerBegins = true;
        ContainerKey key = key(1, 1, 1);
        fixture.source.selected.put(key, observation(1, 1, 1, "minecraft:stone", 9));
        fixture.service.containerChanged(key);
        fixture.runTicks(8);
        assertEquals(1, fixture.backend.pendingContainerBegins.size());

        fixture.backend.completeContainerBegins();
        fixture.service.close();
        assertEquals(1, fixture.backend.abandoned,
                "already queued begin callbacks must still abandon their tokens during close");
        assertFalse(fixture.service.isOpen());
        fixture.service.close();
        assertEquals(1, fixture.backend.abandoned, "close is idempotent");
    }

    @Test
    void closeAbandonsDirtyBeginTokensDeliveredAfterClose() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        fixture.resetCounters();

        fixture.backend.deferContainerBegins = true;
        ContainerKey key = key(1, 1, 1);
        fixture.source.selected.put(key, observation(1, 1, 1, "minecraft:stone", 9));
        fixture.service.containerChanged(key);
        fixture.runTicks(8);
        assertEquals(1, fixture.backend.pendingContainerBegins.size());

        fixture.service.close();
        fixture.backend.completeContainerBegins();
        assertEquals(1, fixture.backend.abandoned,
                "a begin token arriving after close must be abandoned, never applied");
        assertEquals(0, fixture.backend.dirtyApplies.size());
    }

    @Test
    void closeAbandonsScanBeginTokensDeliveredAfterClose() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.backend.deferChunkBegins = true;
        fixture.loaded(0, 0);
        fixture.runTicks(8);
        assertEquals(1, fixture.backend.pendingBegins.size());

        fixture.service.close();
        fixture.backend.completeChunkBegins();
        assertEquals(1, fixture.backend.abandoned,
                "a scan begin token arriving after close must be abandoned, never read");
        assertEquals(0, fixture.source.scanCalls);
    }

    @Test
    void rescanWithoutWorldSourceReportsFailure() {
        FakeBackend backend = new FakeBackend();
        backend.projects.add(PROJECT);
        backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        AreaScanService service = new AreaScanService(RUNTIME, ignored -> {
        }, backend);
        try {
            service.tick();
            service.tick();
            CompletableFuture<AreaScanService.RescanResult> future = service.rescan(PROJECT);
            for (int i = 0; i < 4; i++) {
                service.tick();
            }
            assertTrue(future.isDone());
            AreaScanService.RescanResult result = future.join();
            assertFalse(result.success());
            assertTrue(result.message().contains("不可用"), result.message());
        } finally {
            service.close();
        }
    }

    @Test
    void configRefreshCompletesOnlyAfterTickAppliesCatalog() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        CompletableFuture<Void> refresh = fixture.service.refreshConfiguration();
        assertFalse(refresh.isDone());
        fixture.service.tick();
        fixture.service.tick();
        assertTrue(refresh.isDone());
        assertTrue(fixture.service.configuration().isPresent());
        assertEquals(1, fixture.service.configuration().orElseThrow().areas().size());
    }

    @Test
    void closeCompletesRefreshAndRescanFutures() {
        Fixture fixture = new Fixture();
        fixture.backend.deferCatalog = true;
        CompletableFuture<Void> refresh = fixture.service.refreshConfiguration();
        CompletableFuture<AreaScanService.RescanResult> rescan = fixture.service.rescan(PROJECT);
        fixture.service.close();
        assertTrue(refresh.isCompletedExceptionally());
        assertTrue(rescan.isDone());
        assertFalse(rescan.join().success());
    }

    @Test
    void containerOutsideAreasDoesNotQueueWork() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        fixture.resetCounters();
        fixture.service.containerChanged(key(100, 5, 100));
        fixture.runTicks(6);
        assertEquals(0, fixture.backend.invalidated.size());
        assertEquals(0, fixture.backend.dirtyApplies.size());
    }

    @Test
    void sameChunkContainerEventsOutsideEveryAreaDoNotInvalidateOrScan() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 7, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        fixture.resetCounters();

        // Same chunk 0,0 as the area, but outside its exact x/y bounds.
        fixture.service.containerChanged(key(9, 1, 1));
        fixture.service.containerChanged(key(1, 11, 1));
        fixture.service.containerRemoved(key(9, 1, 1));
        fixture.runTicks(8);

        assertEquals(0, fixture.backend.invalidated.size(),
                "an out-of-area event must not fence the shared chunk coverage");
        assertEquals(0, fixture.backend.dirtyApplies.size(),
                "an out-of-area event must not open a dirty update");
        assertEquals(0, fixture.source.scanCalls,
                "an out-of-area event must not start a chunk read");
        assertTrue(fixture.broadcasts.isEmpty(), "no project may be notified for an out-of-area event");
        assertFalse(fixture.service.hasPendingWork(), "an ignored event must not leave pending work");
    }

    @Test
    void containerEventsOnInclusiveAreaBoundariesAreProcessedWhileOneBlockOutsideIsIgnored() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 7, 0, 14));
        fixture.source.full.put(chunk(0, 0), List.of(
                observation(0, 0, 0, "minecraft:stone", 5),
                observation(7, 10, 14, "minecraft:dirt", 2)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        fixture.resetCounters();

        // One block past each inclusive limit stays in chunk 0,0 but outside the area.
        fixture.service.containerChanged(key(8, 0, 0));
        fixture.service.containerChanged(key(0, 11, 0));
        fixture.service.containerChanged(key(0, 0, 15));
        fixture.runTicks(8);
        assertEquals(0, fixture.backend.invalidated.size());
        assertEquals(0, fixture.backend.dirtyApplies.size());
        assertEquals(0, fixture.source.scanCalls);

        // Both corners are inside: a position touching a bound is still a real event.
        fixture.source.selected.put(key(0, 0, 0), observation(0, 0, 0, "minecraft:stone", 6));
        fixture.source.selected.put(key(7, 10, 14), observation(7, 10, 14, "minecraft:dirt", 3));
        fixture.service.containerChanged(key(0, 0, 0));
        fixture.service.containerChanged(key(7, 10, 14));
        assertEquals(List.of(chunk(0, 0)), fixture.backend.invalidated,
                "one burst inside the area still coalesces to one fence bump");

        fixture.runTicks(12);
        assertEquals(1, fixture.backend.dirtyApplies.size());
        assertEquals(2, fixture.backend.dirtyApplies.get(0).upserts().size(),
                "both boundary containers must be updated");
        assertTrue(fixture.broadcasts.contains(PROJECT));
        assertEquals(0, fixture.source.scanCalls, "a readable boundary update must not rescan the chunk");
    }

    @Test
    void areaSpanningChunksKeepsInsideEventsPerChunkAndIgnoresOutOfBoundsPositions() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 8, 23, 0, 15));
        ChunkKey left = chunk(0, 0);
        ChunkKey right = chunk(1, 0);
        fixture.source.full.put(left, List.of(observation(10, 1, 1, "minecraft:stone", 5)));
        fixture.source.full.put(right, List.of(observation(16, 1, 1, "minecraft:dirt", 2)));
        fixture.loaded(0, 0);
        fixture.loaded(1, 0);
        fixture.runTicks(20);
        assertEquals(2, fixture.backend.chunkApplies.size(),
                "the chunk-boundary-spanning area must scan both chunks");
        fixture.resetCounters();

        // Chunk 0,0 has area coverage, but this x is still before the area starts.
        fixture.service.containerChanged(key(7, 1, 1));
        fixture.runTicks(8);
        assertEquals(0, fixture.backend.invalidated.size());
        assertEquals(0, fixture.backend.dirtyApplies.size());
        assertEquals(0, fixture.source.scanCalls);

        // The same area's other chunk gets a normal exact-position update.
        fixture.source.selected.put(key(16, 1, 1), observation(16, 1, 1, "minecraft:dirt", 4));
        fixture.service.containerChanged(key(16, 1, 1));
        assertEquals(List.of(right), fixture.backend.invalidated);
        fixture.runTicks(12);
        assertEquals(1, fixture.backend.dirtyApplies.size());
        assertEquals(4L, fixture.backend.dirtyApplies.get(0).upserts().get(0).counts().get("minecraft:dirt"));
        assertTrue(fixture.broadcasts.contains(PROJECT));
        assertEquals(0, fixture.source.scanCalls);
    }

    @Test
    void referencedWarehouseContainerEventsUseExactBoundsAndReachItsDirtyUpdate() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(warehouse(10, WORLD, 0, 0, 0, 7, 10, 15));
        fixture.backend.addWarehouseReference(PROJECT, 10);
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        fixture.resetCounters();

        fixture.service.containerChanged(key(9, 1, 1));
        fixture.runTicks(8);
        assertEquals(0, fixture.backend.invalidated.size(),
                "a same-chunk position outside the warehouse bounds must stay silent");

        fixture.source.selected.put(key(1, 1, 1), observation(1, 1, 1, "minecraft:stone", 7));
        fixture.service.containerChanged(key(1, 1, 1));
        assertEquals(List.of(chunk(0, 0)), fixture.backend.invalidated);
        fixture.runTicks(12);
        assertEquals(1, fixture.backend.dirtyApplies.size());
        assertEquals(10, fixture.backend.dirtyApplies.get(0).token().areaId(),
                "the referenced warehouse must receive its own dirty token");
        assertEquals(0, fixture.source.scanCalls);
    }

    @Test
    void containerEventsOnUnloadedChunksStayIgnoredAfterCoverageIsMarkedStale() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        fixture.source.full.put(chunk, List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        fixture.source.loaded.remove(chunk);
        fixture.service.chunkUnloaded(chunk);
        fixture.runTicks(8);
        assertTrue(fixture.backend.stales.isEmpty(), "unload must keep canonical complete rows fresh");
        assertTrue(fixture.backend.complete.contains(chunk));
        fixture.resetCounters();

        fixture.service.containerChanged(key(1, 1, 1));
        fixture.service.containerRemoved(key(1, 1, 1));
        fixture.runTicks(8);

        assertEquals(0, fixture.backend.invalidated.size());
        assertEquals(0, fixture.backend.dirtyApplies.size());
        assertEquals(0, fixture.source.scanCalls);
        assertEquals(0, fixture.backend.stales.size(),
                "an unloaded-chunk event must not touch coverage again");
    }

    @Test
    void unobservableInsideChangeFallsBackToFullScanWhileOutOfAreaUnknownStaysSilent() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 7, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        fixture.resetCounters();

        // Same chunk, outside the area: even a position the source cannot observe is no work.
        fixture.service.containerChanged(key(9, 1, 1));
        fixture.runTicks(8);
        assertEquals(0, fixture.backend.invalidated.size());
        assertEquals(0, fixture.source.scanCalls);

        // Inside the area the selected read cannot see the changed source. That is unknown,
        // so the scheduler must fall back to a full read instead of committing a removal.
        fixture.service.containerChanged(key(1, 1, 1));
        fixture.runTicks(15);
        assertTrue(fixture.source.scanCalls >= 1,
                "an unobservable inside change must rescan the chunk");
        assertTrue(fixture.backend.dirtyApplies.isEmpty(),
                "no selected update may commit a source it could not read");
        assertTrue(fixture.backend.chunkApplies.stream()
                        .flatMap(applied -> applied.observations().stream())
                        .anyMatch(observed -> observed.key().equals(key(1, 1, 1))),
                "the full read supplies the authoritative observation instead of a deletion");
    }

    @Test
    void catalogAdditionDuringActiveScanIsRescannedAfterTheInFlightScanCompletes() {
        Fixture fixture = new Fixture();
        fixture.backend.addArea(area(1, PROJECT, 0, 15, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        fixture.source.full.put(chunk, List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        assertEquals(1, fixture.backend.chunkApplies.size(), "baseline scan must complete first");
        fixture.resetCounters();

        fixture.source.scripted.put(chunk, new ArrayList<>(List.of(
                new ChunkScanSlice(List.of(), ChunkScanCursor.of(List.of(key(1, 1, 1)), List.of()),
                        false, true, 0, 0),
                ChunkScanSlice.complete(List.of(observation(1, 1, 1, "minecraft:stone", 5)), 1, 1))));
        CompletableFuture<AreaScanService.RescanResult> rescan = fixture.service.rescan(PROJECT);
        for (int i = 0; i < 20 && fixture.source.scanCalls == 0; i++) {
            fixture.service.tick();
        }
        assertEquals(1, fixture.source.scanCalls, "the rescan must be mid-read with a cursor");
        assertEquals(1, fixture.source.scripted.get(chunk).size(), "one slice must remain unread");

        // Adding an overlapping area is a new catalog request while the scan is in flight.
        // Its only token belongs to area 1, so the in-flight apply can never cover area 2.
        fixture.backend.addArea(area(2, PROJECT, 0, 15, 0, 15));
        CompletableFuture<Void> refresh = fixture.service.refreshConfiguration();
        for (int i = 0; i < 5 && !refresh.isDone(); i++) {
            fixture.service.tick();
        }
        assertTrue(refresh.isDone(), "the new catalog must be applied while the scan is active");
        fixture.runTicks(20);

        List<AppliedChunk> areaTwoApplies = fixture.backend.chunkApplies.stream()
                .filter(applied -> applied.token().areaId() == 2)
                .toList();
        assertEquals(1, areaTwoApplies.size(),
                () -> "the area added during the in-flight scan must receive one rescheduled coverage"
                        + " pass; filters=" + fixture.source.scanFilters);
        assertEquals(1, areaTwoApplies.get(0).observations().size());
        assertTrue(rescan.isDone());
        AreaScanService.RescanResult result = rescan.join();
        assertTrue(result.success(), result.message());
    }

    @Test
    void multipleCatalogRequestsDuringOneScanCoalesceToASingleFollowUpPassAndIdle() {
        Fixture fixture = new Fixture();
        fixture.backend.addArea(area(1, PROJECT, 0, 15, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        fixture.source.full.put(chunk, List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        assertEquals(1, fixture.backend.chunkApplies.size(), "baseline scan must complete first");
        fixture.resetCounters();

        // Two incomplete slices keep the scan mid-read across both catalog apply ticks.
        fixture.source.scripted.put(chunk, new ArrayList<>(List.of(
                new ChunkScanSlice(List.of(), ChunkScanCursor.of(List.of(key(1, 1, 1)), List.of()),
                        false, true, 0, 0),
                new ChunkScanSlice(List.of(), ChunkScanCursor.of(List.of(key(1, 1, 1)), List.of()),
                        false, true, 0, 0),
                ChunkScanSlice.complete(List.of(observation(1, 1, 1, "minecraft:stone", 5)), 1, 1))));
        CompletableFuture<AreaScanService.RescanResult> rescan = fixture.service.rescan(PROJECT);
        for (int i = 0; i < 20 && fixture.source.scanCalls == 0; i++) {
            fixture.service.tick();
        }
        assertEquals(1, fixture.source.scanCalls);
        assertEquals(2, fixture.source.scripted.get(chunk).size());

        fixture.backend.addArea(area(2, PROJECT, 0, 15, 0, 15));
        applyRefresh(fixture);
        assertEquals(2, fixture.source.scanCalls, "the scan must still be reading after the first request");

        fixture.backend.addArea(area(3, PROJECT, 0, 15, 0, 15));
        applyRefresh(fixture);

        tickUntil(fixture.service, () -> "the coalesced follow-up must finish and the scanner must idle",
                () -> !fixture.service.hasPendingWork());
        assertEquals(1, appliesFor(fixture, 2), "two requests in one scan must produce one area-2 pass");
        assertEquals(1, appliesFor(fixture, 3), "the second request must coalesce into the same pass");
        assertEquals(4, fixture.backend.chunkApplies.size(),
                "one first-scan area-1 pass plus one follow-up pass for areas 1/2/3");
        int callsAfterIdle = fixture.source.scanCalls;
        fixture.runTicks(5);
        assertEquals(callsAfterIdle, fixture.source.scanCalls, "an idle scanner must not start more scans");
        assertTrue(rescan.isDone());
        AreaScanService.RescanResult result = rescan.join();
        assertTrue(result.success(), result.message());
    }

    @Test
    void newRequestWhileEmptyBeginTokensArePendingSurvivesTheEmptyCompletion() {
        Fixture fixture = new Fixture();
        fixture.backend.addArea(area(1, PROJECT, 0, 15, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        fixture.source.full.put(chunk, List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(12);
        assertEquals(1, fixture.backend.chunkApplies.size(), "baseline scan must complete first");
        fixture.resetCounters();

        fixture.backend.deferChunkBegins = true;
        CompletableFuture<AreaScanService.RescanResult> rescan = fixture.service.rescan(PROJECT);
        for (int i = 0; i < 20 && fixture.backend.pendingBegins.isEmpty(); i++) {
            fixture.service.tick();
        }
        assertEquals(1, fixture.backend.pendingBegins.size(), "the scan must be stuck in async BEGINS");
        assertEquals(0, fixture.source.scanCalls);

        fixture.backend.addArea(area(2, PROJECT, 0, 15, 0, 15));
        applyRefresh(fixture);
        assertEquals(1, fixture.backend.pendingBegins.size(), "the new request must not cancel async begins");

        // Every begin returns empty: no tokens exist, so only the request sequence can
        // keep the new catalog work alive.
        fixture.backend.completeChunkBeginsMissing();
        fixture.runTicks(30);

        assertEquals(1, appliesFor(fixture, 2),
                "a request that arrived before the empty begin completion must still be scanned");
        assertEquals(1, appliesFor(fixture, 1));
        assertTrue(rescan.isDone());
        AreaScanService.RescanResult result = rescan.join();
        assertTrue(result.success(), result.message());
    }

    @Test
    void unreferencedWarehouseUnloadKeepsFreshCoverageAndReloadRefreshes() throws Exception {
        try (SqliteProjectStore store = SqliteProjectStore.open(tempDir.resolve("area-scan.sqlite"))) {
            store.ingest(new SchematicMetadata(PROJECT, "Project", Path.of("fixture.litematic"), "hash",
                            new PlayerIdentity(UUID.randomUUID(), "Owner")),
                    List.of(new MaterialCount("minecraft:stone", 128))).get(5, TimeUnit.SECONDS);
            AreaDefinition warehouse = store.addArea(null, AreaKind.WAREHOUSE,
                            new AreaSpec("Warehouse", WORLD, new AreaBounds(0, 0, 0, 15, 10, 15)))
                    .get(5, TimeUnit.SECONDS);
            store.addWarehouseReference(PROJECT, warehouse.id()).get(5, TimeUnit.SECONDS);

            FakeSource source = new FakeSource();
            ChunkKey chunk = chunk(0, 0);
            source.loaded.add(chunk);
            source.full.put(chunk, List.of(observation(1, 1, 1, "minecraft:stone", 5)));
            List<String> broadcasts = new ArrayList<>();
            try (AreaScanService service = new AreaScanService(RUNTIME, broadcasts::add, store)) {
                awaitCatalog(service, warehouse.id());
                service.attachSource(source);
                awaitCoverage(service, store, warehouse.id(), AreaScanStore.CoverageState.COMPLETE,
                        "the initial scan");
                assertTrue(inventory(store).known(), "the referenced warehouse must start known");

                // The warehouse stops being referenced while its chunk is still loaded.
                store.removeWarehouseReference(PROJECT, warehouse.id()).get(5, TimeUnit.SECONDS);
                awaitRefresh(service, store);
                for (int i = 0; i < 5; i++) {
                    service.tick();
                }
                assertTrue(service.configuration().orElseThrow().warehouseReferences().isEmpty(),
                        "the service must apply the reference removal before the unload");
                awaitCoverage(service, store, warehouse.id(), AreaScanStore.CoverageState.COMPLETE,
                        "the reference removal");

                // Unloading a chunk does not invalidate already validated rows: its contents
                // cannot change while the chunk is unloaded.
                source.loaded.remove(chunk);
                service.chunkUnloaded(chunk);
                assertEquals(AreaScanStore.CoverageState.COMPLETE,
                        store.areaScanStore().coverage(warehouse.id()).join().get(0).state(),
                        "unload must keep the validated coverage row complete");

                // Re-referencing while unloaded exposes the last validated data as fresh.
                store.addWarehouseReference(PROJECT, warehouse.id()).get(5, TimeUnit.SECONDS);
                awaitRefresh(service, store);
                tickUntil(service, () -> "re-referenced fresh warehouse stays known and current",
                        () -> {
                            AreaInventoryView view = inventory(store);
                            return view.known() && service.isInventoryCurrent(PROJECT, view)
                                    && !service.hasPendingWork();
                        });
                AreaInventoryView fresh = inventory(store);
                assertTrue(fresh.known(), "unload must not make a validated warehouse unknown");
                assertFalse(fresh.hasWarnings());
                assertEquals(5L, fresh.warehouse().getOrDefault("minecraft:stone", 0L));

                // Re-loading performs a fresh scan and replaces the last observation.
                source.loaded.add(chunk);
                source.full.put(chunk, List.of(observation(1, 1, 1, "minecraft:stone", 7)));
                service.chunkLoaded(chunk);
                tickUntil(service, () -> "reload scan refreshes the warehouse count", () -> {
                    AreaInventoryView view = inventory(store);
                    return view.known() && service.isInventoryCurrent(PROJECT, view)
                            && view.warehouse().getOrDefault("minecraft:stone", 0L) == 7L;
                });
            }
        }
    }
    @Test
    void unloadKeepsFreshCoverageAndRestartRequiresEveryChunkToRescan() throws Exception {
        try (SqliteProjectStore store = SqliteProjectStore.open(tempDir.resolve("cross-chunk-stale.sqlite"))) {
            store.ingest(new SchematicMetadata(PROJECT, "Project", Path.of("fixture.litematic"), "hash",
                            new PlayerIdentity(UUID.randomUUID(), "Owner")),
                    List.of(new MaterialCount("minecraft:stone", 128))).get(5, TimeUnit.SECONDS);
            AreaDefinition warehouse = store.addArea(null, AreaKind.WAREHOUSE,
                            new AreaSpec("Warehouse", WORLD, new AreaBounds(0, 0, 0, 31, 10, 15)))
                    .get(5, TimeUnit.SECONDS);
            store.addWarehouseReference(PROJECT, warehouse.id()).get(5, TimeUnit.SECONDS);
            ChunkKey first = chunk(0, 0);
            ChunkKey neighbor = chunk(1, 0);
            FakeSource source = new FakeSource();
            source.loaded.add(first);
            source.loaded.add(neighbor);
            source.full.put(first, List.of(observation(1, 1, 1, "minecraft:stone", 5)));
            source.full.put(neighbor, List.of(observation(17, 1, 1, "minecraft:stone", 7)));
            try (AreaScanService service = new AreaScanService(RUNTIME, ignored -> {}, store)) {
                awaitCatalog(service, warehouse.id());
                service.attachSource(source);
                awaitReady(service, store);
                assertEquals(12L, inventory(store).warehouse().get("minecraft:stone"));

                // Unloading one chunk while the area is fully fresh must keep both chunks
                // and the project inventory current, including the unloaded neighbor.
                source.loaded.remove(first);
                service.chunkUnloaded(first);
                for (int i = 0; i < 8; i++) {
                    service.tick();
                }
                var coverage = store.areaScanStore().coverage(warehouse.id()).join();
                assertTrue(coverage.size() == 2 && coverage.stream()
                                .allMatch(row -> row.state() == AreaScanStore.CoverageState.COMPLETE),
                        "unload must keep both validated chunk rows complete: " + coverage);
                AreaInventoryView afterUnload = inventory(store);
                assertTrue(afterUnload.known(), "unload must not mark the area stale or unknown");
                assertEquals(12L, afterUnload.warehouse().get("minecraft:stone"));
                assertTrue(service.isInventoryCurrent(PROJECT, afterUnload));
            }

            // A server restart stales every stored row. Loading only one chunk of a
            // multi-chunk area must leave the whole area stale until every chunk is rescanned.
            FakeSource restartSource = new FakeSource();
            restartSource.loaded.add(neighbor);
            restartSource.full.put(neighbor, List.of(observation(17, 1, 1, "minecraft:stone", 7)));
            try (AreaScanService restarted = new AreaScanService(RUNTIME, ignored -> {}, store)) {
                awaitCatalog(restarted, warehouse.id());
                restarted.attachSource(restartSource);
                tickUntil(restarted, () -> "neighbor must rescan while the missing chunk stays stale",
                        () -> {
                            var rows = store.areaScanStore().coverage(warehouse.id()).join();
                            return rows.size() == 2
                                    && rows.stream().anyMatch(row -> row.chunk().equals(neighbor)
                                            && row.state() == AreaScanStore.CoverageState.COMPLETE)
                                    && rows.stream().anyMatch(row -> row.chunk().equals(first)
                                            && row.state() == AreaScanStore.CoverageState.STALE)
                                    && !restarted.hasPendingWork();
                        });
                AreaInventoryView partial = inventory(store);
                assertFalse(partial.known(),
                        "a multi-chunk area is not fresh until every chunk has been revalidated");
                assertTrue(partial.hasWarnings());
                assertEquals(12L, partial.warehouse().get("minecraft:stone"),
                        "last-known counts stay visible while the area stays stale");
                assertFalse(restarted.isInventoryCurrent(PROJECT, partial));

                // Only after the missing chunk loads and scans does the whole area become fresh.
                restartSource.full.put(first, List.of(observation(1, 1, 1, "minecraft:stone", 9)));
                restartSource.loaded.add(first);
                restarted.chunkLoaded(first);
                tickUntil(restarted, () -> "both chunks must rescan before the area is fresh", () -> {
                    var rows = store.areaScanStore().coverage(warehouse.id()).join();
                    return rows.size() == 2 && rows.stream()
                            .allMatch(row -> row.state() == AreaScanStore.CoverageState.COMPLETE)
                            && inventory(store).warehouse().getOrDefault("minecraft:stone", 0L) == 16L
                            && restarted.isInventoryCurrent(PROJECT, inventory(store));
                });
            }
        }
    }
    @Test
    void catalogAutoRefreshFailureBacksOffByMonotonicTimeAndRecovers() {
        Fixture fixture = new Fixture(backend -> backend.failCatalog = true);
        fixture.runTicks(2);
        assertEquals(1, fixture.backend.catalogCalls,
                "the startup attempt must be the only frozen-time catalog call");
        assertEquals(1, fixture.failures.count(), "the first failure is reported once");
        assertFalse(fixture.service.configuration().isPresent());

        fixture.runTicks(200);
        assertEquals(1, fixture.backend.catalogCalls,
                "tick count must not drive automatic catalog retries");

        for (int i = 0; i < 5; i++) {
            fixture.advance(AreaScanService.AUTO_RETRY_NANOS);
            fixture.runTicks(2);
        }
        assertEquals(6, fixture.backend.catalogCalls, "one retry per explicit backoff window");
        assertEquals(1, fixture.failures.count(), "retries inside one log interval stay quiet");

        fixture.advance(AreaScanService.FAILURE_LOG_NANOS);
        fixture.runTicks(2);
        assertEquals(7, fixture.backend.catalogCalls, "a persistent failure stays retried");
        assertEquals(2, fixture.failures.count(), "a persistent failure is reported periodically");

        fixture.backend.failCatalog = false;
        fixture.advance(AreaScanService.AUTO_RETRY_NANOS);
        fixture.runTicks(4);
        assertTrue(fixture.service.configuration().isPresent(),
                "the next due automatic retry must apply the catalog");
    }

    @Test
    void explicitRefreshBypassesAutomaticBackoffAndKeepsFailuresBounded() {
        Fixture fixture = new Fixture(backend -> backend.failCatalog = true);
        fixture.runTicks(2);
        assertEquals(1, fixture.backend.catalogCalls);

        CompletableFuture<Void> explicit = fixture.service.refreshConfiguration();
        fixture.runTicks(2);
        assertTrue(explicit.isCompletedExceptionally());
        assertEquals(2, fixture.backend.catalogCalls,
                "an explicit refresh must attempt immediately instead of waiting for the backoff");

        fixture.runTicks(200);
        assertEquals(2, fixture.backend.catalogCalls,
                "one failed explicit refresh must not re-enable tick polling");
        assertEquals(1, fixture.failures.count(), "explicit failures share the bounded log slot");

        fixture.backend.failCatalog = false;
        CompletableFuture<Void> recovered = fixture.service.refreshConfiguration();
        fixture.runTicks(2);
        assertFalse(recovered.isCompletedExceptionally());
        assertTrue(fixture.service.configuration().isPresent(),
                "an explicit refresh must not wait for the automatic backoff window");
    }

    @Test
    void persistentSourceExceptionBacksOffKeepsChangesAndRecovers() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        fixture.source.full.put(chunk, List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.source.scanThrows = true;
        fixture.loaded(0, 0);

        fixture.runTicks(30);
        assertEquals(1, fixture.source.scanCalls, "a throwing source must not rescan every tick");
        assertTrue(fixture.backend.chunkApplies.isEmpty(),
                "a failed source read must never commit a snapshot");
        assertTrue(fixture.failures.count() >= 1 && fixture.failures.count() <= 2,
                () -> "source failure logs must be bounded: " + fixture.failures.messages);

        fixture.source.selected.put(key(1, 1, 1), observation(1, 1, 1, "minecraft:stone", 9));
        fixture.service.containerChanged(key(1, 1, 1));
        fixture.runTicks(30);
        int frozenCalls = fixture.source.scanCalls;
        fixture.runTicks(300);
        assertEquals(frozenCalls, fixture.source.scanCalls,
                "frozen time must not add automatic scan retries");
        assertTrue(fixture.service.hasPendingWork(), "the pending change keeps the chunk fenced");
        assertFalse(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)),
                "a failing scan must stay unknown instead of publishing old rows as current");
        assertTrue(fixture.backend.chunkApplies.isEmpty(), "no empty snapshot may be committed");

        fixture.source.scanThrows = false;
        fixture.source.full.put(chunk, List.of(observation(1, 1, 1, "minecraft:stone", 9)));
        fixture.advance(AreaScanService.AUTO_RETRY_NANOS);
        fixture.runTicks(60);

        assertFalse(fixture.backend.chunkApplies.isEmpty(),
                "recovery must commit the authoritative full read");
        AppliedChunk recovery = fixture.backend.chunkApplies.get(fixture.backend.chunkApplies.size() - 1);
        assertEquals(1, recovery.observations().size());
        assertEquals(9L, recovery.observations().get(0).counts().get("minecraft:stone"));
        tickUntil(fixture.service, () -> "the recovered scanner must settle",
                () -> !fixture.service.hasPendingWork());
    }

    @Test
    void storageBeginAndApplyFailuresBackOffWithoutCommitting() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(20);
        assertEquals(1, fixture.backend.chunkApplies.size(), "baseline scan must commit");
        fixture.backend.chunkApplies.clear();

        fixture.backend.failChunkBegins = true;
        CompletableFuture<AreaScanService.RescanResult> rescan = fixture.service.rescan(PROJECT);
        fixture.runTicks(30);
        int beginCalls = fixture.backend.chunkBeginCalls;
        assertTrue(beginCalls >= 1);
        fixture.runTicks(300);
        assertEquals(beginCalls, fixture.backend.chunkBeginCalls,
                "a failing begin token must not be requested every tick");
        assertFalse(rescan.isDone());
        assertTrue(fixture.backend.chunkApplies.isEmpty(), "no scan may apply without a token");

        // An explicit user refresh keeps its prompt attempt even while the backoff is armed.
        int explicitBeginCalls = fixture.backend.chunkBeginCalls;
        CompletableFuture<AreaScanService.RescanResult> explicitRescan = fixture.service.rescan(PROJECT);
        fixture.runTicks(4);
        assertTrue(fixture.backend.chunkBeginCalls > explicitBeginCalls,
                "an explicit rescan must attempt immediately despite the automatic backoff");
        assertFalse(explicitRescan.isDone());

        fixture.backend.failChunkBegins = false;
        fixture.backend.failChunkApply = true;
        fixture.advance(AreaScanService.AUTO_RETRY_NANOS);
        fixture.runTicks(30);
        int applyCalls = fixture.backend.chunkApplyCalls;
        assertTrue(applyCalls >= 1, "the due retry must reach the storage apply");
        fixture.runTicks(300);
        assertEquals(applyCalls, fixture.backend.chunkApplyCalls,
                "a failing apply must not be retried every tick");
        assertTrue(fixture.backend.chunkApplies.isEmpty(), "a rejected apply must never be recorded");
        assertTrue(fixture.failures.count() <= 4,
                () -> "failure logs must stay bounded: " + fixture.failures.messages);

        fixture.backend.failChunkApply = false;
        fixture.advance(AreaScanService.AUTO_RETRY_NANOS);
        fixture.runTicks(60);
        assertTrue(rescan.isDone() && rescan.join().success(),
                "recovery must complete the pending explicit rescan");
        assertEquals(1, fixture.backend.chunkApplies.size());
        assertFalse(fixture.backend.chunkApplies.get(0).observations().isEmpty(),
                "recovery must commit the real snapshot, never an empty one");
        tickUntil(fixture.service, () -> "the recovered scanner must settle",
                () -> !fixture.service.hasPendingWork());
    }

    @Test
    void invalidationFailureBacksOffAndKeepsPendingDirtyChanges() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(20);
        fixture.backend.chunkApplies.clear();

        fixture.backend.failInvalidation = true;
        fixture.source.selected.put(key(1, 1, 1), observation(1, 1, 1, "minecraft:stone", 9));
        fixture.service.containerChanged(key(1, 1, 1));
        fixture.runTicks(2);
        int invalidations = fixture.backend.invalidationCalls;
        assertEquals(1, invalidations);
        fixture.runTicks(300);
        assertEquals(1, fixture.backend.invalidationCalls,
                "a failed fence invalidation must not be retried every tick");
        assertTrue(fixture.backend.dirtyApplies.isEmpty());
        assertTrue(fixture.service.hasPendingWork());
        assertEquals(1, fixture.failures.count());

        fixture.advance(AreaScanService.AUTO_RETRY_NANOS);
        fixture.runTicks(4);
        assertTrue(fixture.backend.invalidationCalls > invalidations,
                "the backoff expiry must retry the fence");
        assertTrue(fixture.backend.dirtyApplies.isEmpty());

        fixture.backend.failInvalidation = false;
        fixture.advance(AreaScanService.AUTO_RETRY_NANOS);
        fixture.runTicks(30);
        assertEquals(1, fixture.backend.dirtyApplies.size(),
                "the preserved dirty change must apply after recovery");
        assertEquals(9L, fixture.backend.dirtyApplies.get(0).upserts().get(0).counts().get("minecraft:stone"));
        tickUntil(fixture.service, () -> "the recovered scanner must settle",
                () -> !fixture.service.hasPendingWork());
    }

    @Test
    void unloadDoesNotAttemptStaleMarkOrFenceFreshCoverage() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(20);
        ChunkKey chunk = chunk(0, 0);
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)));

        fixture.backend.failMarkStale = true;
        fixture.service.chunkUnloaded(chunk);
        fixture.runTicks(20);
        assertEquals(0, fixture.backend.markStaleCalls, "unload must not attempt a stale mark");
        assertTrue(fixture.backend.stales.isEmpty());
        assertFalse(fixture.service.hasPendingWork(), "unload must not leave a stale retry fence");
        assertTrue(fixture.backend.complete.contains(chunk), "the completed chunk stays fresh after unload");
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)));
    }

    @Test
    void reloadAfterUnloadRescansWithoutStaleMark() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(20);
        ChunkKey chunk = chunk(0, 0);

        fixture.backend.failMarkStale = true;
        fixture.service.chunkUnloaded(chunk);
        fixture.runTicks(20);
        assertFalse(fixture.service.hasPendingWork(), "unload must settle without stale retry");
        assertEquals(0, fixture.backend.markStaleCalls);

        fixture.resetCounters();
        fixture.source.full.put(chunk, List.of(observation(1, 1, 1, "minecraft:stone", 9)));
        fixture.source.loaded.add(chunk);
        fixture.service.chunkLoaded(chunk);
        fixture.runTicks(20);
        tickUntil(fixture.service, () -> "the reloaded chunk must settle through its full scan",
                () -> !fixture.service.hasPendingWork());
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)));
        assertTrue(fixture.backend.stales.isEmpty());
        assertEquals(0, fixture.backend.markStaleCalls);
        assertTrue(fixture.backend.chunkApplies.stream()
                .anyMatch(applied -> applied.observations().stream()
                        .anyMatch(observation -> Long.valueOf(9).equals(observation.counts().get("minecraft:stone")))));
    }

    @Test
    void chunkWatermarkReadFailureKeepsReasonAndRetriesWithBackoff() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.source.full.put(chunk(0, 0), List.of(observation(1, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(20);
        ChunkKey chunk = chunk(0, 0);
        long oldRevision = fixture.backend.revision;

        fixture.backend.failInventoryRevision = true;
        fixture.source.selected.put(key(1, 1, 1), observation(1, 1, 1, "minecraft:stone", 9));
        fixture.service.containerChanged(key(1, 1, 1));
        fixture.runTicks(12);
        assertTrue(fixture.service.hasPendingWork(),
                "a failed watermark read must keep the pending reason");
        assertFalse(fixture.service.isInventoryCurrent(PROJECT, view(true, oldRevision)),
                "the old revision must not pass after a failed watermark read");
        assertFalse(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)),
                "the stale reason must stay fenced until the watermark is read successfully");

        int frozenCalls = fixture.backend.inventoryRevisionCalls;
        fixture.runTicks(300);
        assertEquals(frozenCalls, fixture.backend.inventoryRevisionCalls,
                "a failed watermark read must not be retried every tick");

        fixture.backend.failInventoryRevision = false;
        fixture.advance(AreaScanService.AUTO_RETRY_NANOS);
        fixture.runTicks(8);
        tickUntil(fixture.service, () -> "the watermark retry must settle the chunk",
                () -> !fixture.service.hasPendingWork());
        assertFalse(fixture.service.isInventoryCurrent(PROJECT, view(true, oldRevision)),
                "an old revision must remain fenced after the watermark advances");
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)));
    }

    @Test
    void projectWatermarkReadFailureFencesAffectedProjectsUntilRetrySucceeds() {
        Fixture fixture = new Fixture();
        fixture.runTicks(4);
        assertFalse(fixture.service.hasPendingWork());

        fixture.backend.failInventoryRevision = true;
        fixture.backend.addArea(area(1, PROJECT, 0, 15, 0, 15));
        fixture.service.refreshConfiguration();
        fixture.runTicks(6);
        assertTrue(fixture.service.hasPendingWork(),
                "a failed project watermark read must keep the affected project pending");
        assertFalse(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)),
                "the affected project must not become current before the watermark is confirmed");

        int frozenCalls = fixture.backend.inventoryRevisionCalls;
        fixture.runTicks(300);
        assertEquals(frozenCalls, fixture.backend.inventoryRevisionCalls,
                "a failed project watermark must not spin on every tick");
        assertTrue(fixture.failures.count() >= 1, "the watermark failure must be reported");

        fixture.backend.failInventoryRevision = false;
        fixture.advance(AreaScanService.AUTO_RETRY_NANOS);
        fixture.runTicks(8);
        tickUntil(fixture.service, () -> "the project watermark retry must release its fence",
                () -> !fixture.service.hasPendingWork());
        assertTrue(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)));
        assertTrue(fixture.broadcasts.contains(PROJECT),
                "recovering from a failed watermark must republish the settled known state");
    }

    @Test
    void delayedProjectWatermarkPublishesSettledStateWithoutChunkOrFailure() {
        Fixture fixture = new Fixture();
        fixture.runTicks(4);
        assertFalse(fixture.service.hasPendingWork());

        fixture.backend.deferRevision = true;
        fixture.backend.projectName = "Renamed";
        fixture.service.refreshConfiguration();
        fixture.runTicks(6);
        assertTrue(fixture.broadcasts.contains(PROJECT),
                "the configuration apply still publishes before the project watermark settles");
        assertFalse(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)),
                "a normally delayed project watermark must fence views opened meanwhile");

        fixture.broadcasts.clear();
        fixture.backend.completeRevisions();
        fixture.runTicks(5);

        assertTrue(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)));
        assertTrue(fixture.broadcasts.contains(PROJECT),
                "ordinary delayed success must republish settled state even without chunks or failure");
    }

    @Test
    void partialDirtyApplyFailureKeepsSuccessfulAreaAndRecoversTheRest() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.backend.areas.add(area(2, PROJECT, 8, 23, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        fixture.source.full.put(chunk, List.of(
                observation(1, 1, 1, "minecraft:stone", 5),
                observation(10, 1, 1, "minecraft:dirt", 2)));
        fixture.loaded(0, 0);
        fixture.runTicks(20);
        assertEquals(2, fixture.backend.chunkApplies.size(), "both overlapping areas must scan");
        fixture.backend.chunkApplies.clear();

        fixture.backend.failDirtyApplyAreas.add(2);
        fixture.source.selected.put(key(10, 1, 1), observation(10, 1, 1, "minecraft:stone", 9));
        fixture.service.containerChanged(key(10, 1, 1));
        fixture.runTicks(30);

        assertEquals(1, fixture.backend.dirtyApplies.size(),
                "the healthy area must keep its committed dirty update");
        assertEquals(1, fixture.backend.dirtyApplies.get(0).token().areaId());
        assertEquals(9L, fixture.backend.dirtyApplies.get(0).upserts().get(0).counts().get("minecraft:stone"));
        assertTrue(fixture.service.hasPendingWork(),
                "a partially failed dirty apply must keep the failed area fenced");
        assertFalse(fixture.service.isInventoryCurrent(PROJECT, view(true, fixture.backend.revision)));

        int frozenScans = fixture.source.scanCalls;
        int frozenDirtyApplies = fixture.backend.dirtyApplies.size();
        fixture.runTicks(300);
        assertEquals(frozenScans, fixture.source.scanCalls,
                "a failed multi-area dirty apply must not rescan every tick");
        assertEquals(frozenDirtyApplies, fixture.backend.dirtyApplies.size(),
                "a failed multi-area dirty apply must not retry every tick");
        assertEquals(1, fixture.backend.dirtyApplies.size(),
                "the failed area must never receive a fake successful apply");

        fixture.backend.failDirtyApplyAreas.clear();
        fixture.source.full.put(chunk, List.of(
                observation(1, 1, 1, "minecraft:stone", 5),
                observation(10, 1, 1, "minecraft:stone", 9)));
        fixture.advance(AreaScanService.AUTO_RETRY_NANOS);
        fixture.runTicks(60);

        List<AppliedChunk> recoveryApplies = new ArrayList<>(fixture.backend.chunkApplies);
        assertFalse(recoveryApplies.isEmpty(), "the failed area must recover through a full read");
        assertTrue(recoveryApplies.stream().allMatch(applied -> !applied.observations().isEmpty()),
                "recovery must never publish an empty snapshot");
        assertTrue(recoveryApplies.stream()
                        .filter(applied -> applied.token().areaId() == 2)
                        .flatMap(applied -> applied.observations().stream())
                        .anyMatch(observed -> Long.valueOf(9).equals(observed.counts().get("minecraft:stone"))),
                "the failed area must receive the preserved dirty change");
        tickUntil(fixture.service, () -> "the recovered scanner must settle",
                () -> !fixture.service.hasPendingWork());
    }

    @Test
    void partialScanApplyFailureDoesNotPublishPartialStateAndRecovers() {
        Fixture fixture = new Fixture();
        fixture.backend.areas.add(area(1, PROJECT, 0, 15, 0, 15));
        fixture.backend.areas.add(area(2, PROJECT, 8, 23, 0, 15));
        ChunkKey chunk = chunk(0, 0);
        fixture.source.full.put(chunk, List.of(observation(10, 1, 1, "minecraft:stone", 5)));
        fixture.loaded(0, 0);
        fixture.runTicks(20);
        assertEquals(2, fixture.backend.chunkApplies.size());
        fixture.backend.chunkApplies.clear();

        fixture.source.full.put(chunk, List.of(observation(10, 1, 1, "minecraft:stone", 7)));
        fixture.backend.failChunkApplyAreas.add(2);
        CompletableFuture<AreaScanService.RescanResult> rescan = fixture.service.rescan(PROJECT);
        fixture.runTicks(30);

        assertEquals(1, fixture.backend.chunkApplies.size(),
                "only the successfully applied area may be recorded");
        assertEquals(1, fixture.backend.chunkApplies.get(0).token().areaId());
        assertFalse(fixture.backend.chunkApplies.get(0).observations().isEmpty());
        assertFalse(rescan.isDone());
        assertTrue(fixture.service.hasPendingWork());
        int applyCalls = fixture.backend.chunkApplyCalls;
        fixture.runTicks(300);
        assertEquals(applyCalls, fixture.backend.chunkApplyCalls,
                "a failed multi-area scan apply must not retry every tick");

        fixture.backend.failChunkApplyAreas.clear();
        fixture.advance(AreaScanService.AUTO_RETRY_NANOS);
        fixture.runTicks(60);
        assertTrue(rescan.isDone() && rescan.join().success(),
                "the explicit rescan must complete once both areas recover");
        assertTrue(fixture.backend.chunkApplies.stream().allMatch(applied -> !applied.observations().isEmpty()),
                "no partial or empty snapshot may be published");
        assertTrue(fixture.backend.chunkApplies.stream()
                        .filter(applied -> applied.token().areaId() == 1)
                        .anyMatch(applied -> containsCount(applied, "minecraft:stone", 7)),
                "the healthy area must reconcile to the new snapshot");
        assertTrue(fixture.backend.chunkApplies.stream()
                        .filter(applied -> applied.token().areaId() == 2)
                        .anyMatch(applied -> containsCount(applied, "minecraft:stone", 7)),
                "the failed area must recover to the same snapshot");
        tickUntil(fixture.service, () -> "the recovered scanner must settle",
                () -> !fixture.service.hasPendingWork());
    }

    private static void applyRefresh(Fixture fixture) {
        CompletableFuture<Void> refresh = fixture.service.refreshConfiguration();
        tickUntil(fixture.service, () -> "the catalog refresh must complete", refresh::isDone);
        refresh.join();
    }

    private static long appliesFor(Fixture fixture, int areaId) {
        return fixture.backend.chunkApplies.stream()
                .filter(applied -> applied.token().areaId() == areaId).count();
    }

    private static void awaitCatalog(AreaScanService service, int areaId) {
        tickUntil(service, () -> "the catalog must expose area " + areaId, () -> service.configuration()
                .flatMap(catalog -> catalog.findArea(areaId)).isPresent());
    }

    /**
     * Applies one explicit catalog refresh. The store read is drained first so the refresh
     * completion is already queued before the next tick; the catalog apply is then drained
     * before reconcile/processScan in that tick. That removes the window where a periodic
     * reconcile scan could start and then be cancelled by the reference change itself.
     */
    private static void awaitRefresh(AreaScanService service, SqliteProjectStore store) {
        CompletableFuture<Void> refresh = service.refreshConfiguration();
        store.areaCatalog().join();
        tickUntil(service, () -> "the explicit catalog refresh must complete", refresh::isDone);
        refresh.join();
    }

    private static void awaitCoverage(AreaScanService service, SqliteProjectStore store, int areaId,
                                      AreaScanStore.CoverageState expected, String phase) {
        tickUntil(service,
                () -> "coverage for area " + areaId + " must reach " + expected + " after " + phase
                        + " but is " + coverageStates(store, areaId),
                () -> {
                    List<AreaScanStore.ChunkCoverage> rows = store.areaScanStore().coverage(areaId).join();
                    return rows.size() == 1 && rows.get(0).state() == expected;
                });
    }

    private static String coverageStates(SqliteProjectStore store, int areaId) {
        return store.areaScanStore().coverage(areaId).join().stream()
                .map(row -> row.state().name()).toList().toString();
    }

    private static void awaitReady(AreaScanService service, SqliteProjectStore store) {
        tickUntil(service, () -> "the project inventory must become known and current", () -> {
            AreaInventoryView view = inventory(store);
            return view.known() && service.isInventoryCurrent(PROJECT, view);
        });
    }

    private static AreaInventoryView inventory(SqliteProjectStore store) {
        return store.snapshot(PROJECT).join().orElseThrow().inventory();
    }

    private static void tickUntil(AreaScanService service, Supplier<String> description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            if (condition.getAsBoolean()) {
                return;
            }
            service.tick();
        } while (System.nanoTime() < deadline);
        fail(description.get());
    }

    // ==================================================================

    /** Mutable monotonic clock so backoff can be driven without sleeping. */
    private static final class FakeClock implements LongSupplier {
        private long nanos;

        @Override
        public long getAsLong() {
            return nanos;
        }

        private void advance(long delta) {
            nanos += delta;
        }
    }

    /** Bounded-log sink; production wires this to the SLF4J warning logger. */
    private static final class RecordingFailures implements BiConsumer<String, Throwable> {
        private final List<String> messages = new ArrayList<>();

        @Override
        public void accept(String message, Throwable error) {
            messages.add(message);
        }

        private int count() {
            return messages.size();
        }
    }

    private static final class Fixture {
        private final FakeBackend backend = new FakeBackend();
        private final FakeSource source = new FakeSource();
        private final List<String> broadcasts = new ArrayList<>();
        private final FakeClock clock = new FakeClock();
        private final RecordingFailures failures = new RecordingFailures();
        private final AreaScanService service;

        private Fixture() {
            this(backend -> {
            });
        }

        private Fixture(Consumer<FakeBackend> backendSetup) {
            backendSetup.accept(backend);
            backend.projects.add(PROJECT);
            service = new AreaScanService(RUNTIME, broadcasts::add, backend, clock, failures);
            service.attachSource(source);
        }

        private void loaded(int chunkX, int chunkZ) {
            ChunkKey chunk = chunk(chunkX, chunkZ);
            source.loaded.add(chunk);
            service.chunkLoaded(chunk);
        }

        private void runTicks(int ticks) {
            for (int i = 0; i < ticks; i++) {
                service.tick();
            }
        }

        private void advance(long nanos) {
            clock.advance(nanos);
        }

        private void resetCounters() {
            backend.invalidated.clear();
            backend.dirtyApplies.clear();
            backend.stales.clear();
            backend.chunkApplies.clear();
            backend.abandoned = 0;
            source.scanCalls = 0;
            source.scanFilters.clear();
            source.dirtyReads = 0;
            broadcasts.clear();
        }
    }

    private static final class FakeBackend implements AreaScanBackend {
        private final List<AreaDefinition> areas = new ArrayList<>();
        private final Set<String> projects = new HashSet<>();
        private String projectName = "Project";
        private final List<AppliedChunk> chunkApplies = new ArrayList<>();
        private final List<AppliedDirty> dirtyApplies = new ArrayList<>();
        private final List<ChunkKey> invalidated = new ArrayList<>();
        private final List<ChunkKey> stales = new ArrayList<>();
        private final Set<ChunkKey> complete = new HashSet<>();
        private final Set<ChunkKey> dirtyState = new HashSet<>();
        private final Map<Long, ScanToken> tokens = new HashMap<>();
        private final Map<String, Set<Integer>> warehouseReferences = new HashMap<>();
        private long epoch;
        private long revision;
        private long catalogRevision;
        private long nextToken;
        private int abandoned;
        private boolean deferCatalog;
        private boolean deferChunkBegins;
        private boolean deferContainerBegins;
        private boolean deferInvalidation;
        private boolean deferRevision;
        private int invalidationCalls;
        private boolean failCatalog;
        private boolean failChunkBegins;
        private boolean failChunkApply;
        private boolean failDirtyBegins;
        private boolean failDirtyApply;
        private boolean failInvalidation;
        private boolean failMarkStale;
        private boolean failInventoryRevision;
        private final Set<Integer> failChunkBeginAreas = new HashSet<>();
        private final Set<Integer> failChunkApplyAreas = new HashSet<>();
        private final Set<Integer> failDirtyBeginAreas = new HashSet<>();
        private final Set<Integer> failDirtyApplyAreas = new HashSet<>();
        private int catalogCalls;
        private int chunkBeginCalls;
        private int chunkApplyCalls;
        private int dirtyBeginCalls;
        private int dirtyApplyCalls;
        private int markStaleCalls;
        private int inventoryRevisionCalls;
        private final List<CompletableFuture<Optional<ScanToken>>> pendingBegins = new ArrayList<>();
        private final List<ScanToken> pendingBeginTokens = new ArrayList<>();
        private final List<CompletableFuture<Optional<ScanToken>>> pendingContainerBegins = new ArrayList<>();
        private final List<ScanToken> pendingContainerTokens = new ArrayList<>();
        private final List<Runnable> pendingInvalidations = new ArrayList<>();
        private final List<CompletableFuture<Long>> pendingRevisions = new ArrayList<>();
        private CompletableFuture<AreaCatalog> deferredCatalog = new CompletableFuture<>();

        @Override
        public CompletableFuture<Long> beginEpoch() {
            return CompletableFuture.completedFuture(++epoch);
        }

        /**
         * Mirrors the production store's monotonic config revision. Tests that change the
         * area set mid-flight use this instead of mutating the list, so an old catalog that
         * completes later cannot roll the index back.
         */
        private void addArea(AreaDefinition area) {
            areas.add(area);
            catalogRevision++;
        }

        /** Registers a project reference so a warehouse area becomes project-visible. */
        private void addWarehouseReference(String projectId, int areaId) {
            warehouseReferences.computeIfAbsent(projectId, ignored -> new LinkedHashSet<>()).add(areaId);
            catalogRevision++;
        }

        @Override
        public CompletableFuture<AreaCatalog> areaCatalog() {
            catalogCalls++;
            if (failCatalog) {
                return simulatedFailure();
            }
            AreaCatalog catalog = new AreaCatalog(List.copyOf(areas), warehouseReferences,
                    Map.of(PROJECT, projectName), catalogRevision);
            if (deferCatalog) {
                return deferredCatalog;
            }
            return CompletableFuture.completedFuture(catalog);
        }

        @Override
        public CompletableFuture<Optional<ProjectSnapshot>> findProject(String projectId) {
            if (!projects.contains(projectId)) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            return CompletableFuture.completedFuture(Optional.of(new ProjectSnapshot(
                    projectId, "Project", "hash", new PlayerIdentity(null, "Owner"),
                    true, List.of(), List.of(), 0)));
        }

        @Override
        public CompletableFuture<Optional<ScanToken>> beginChunkScan(int areaId, long geometryRevision, ChunkKey chunk) {
            chunkBeginCalls++;
            if (failChunkBegins || failChunkBeginAreas.contains(areaId)) {
                return simulatedFailure();
            }
            AreaDefinition area = find(areaId);
            if (area == null || area.geometryRevision() != geometryRevision
                    || !area.world().equals(chunk.world())
                    || !area.bounds().containsChunk(chunk.x(), chunk.z())) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            ScanToken token = token(areaId, chunk, ++nextToken);
            tokens.put(token.generation(), token);
            revision++;
            if (!deferChunkBegins) {
                return CompletableFuture.completedFuture(Optional.of(token));
            }
            CompletableFuture<Optional<ScanToken>> pending = new CompletableFuture<>();
            pendingBegins.add(pending);
            pendingBeginTokens.add(token);
            return pending;
        }

        private void completeChunkBegins() {
            deferChunkBegins = false;
            List<CompletableFuture<Optional<ScanToken>>> futures = new ArrayList<>(pendingBegins);
            List<ScanToken> completed = new ArrayList<>(pendingBeginTokens);
            pendingBegins.clear();
            pendingBeginTokens.clear();
            for (int i = 0; i < futures.size(); i++) {
                futures.get(i).complete(Optional.of(completed.get(i)));
            }
        }

        /** Simulates every deferred begin resolving to "no token" (area/geometry gone). */
        private void completeChunkBeginsMissing() {
            deferChunkBegins = false;
            List<CompletableFuture<Optional<ScanToken>>> futures = new ArrayList<>(pendingBegins);
            pendingBegins.clear();
            pendingBeginTokens.clear();
            for (CompletableFuture<Optional<ScanToken>> future : futures) {
                future.complete(Optional.empty());
            }
        }

        @Override
        public CompletableFuture<Boolean> applyChunkScan(ScanToken token, List<ContainerObservation> observations) {
            chunkApplyCalls++;
            if (failChunkApply || failChunkApplyAreas.contains(token.areaId())) {
                return simulatedFailure();
            }
            if (!tokens.containsKey(token.generation())) {
                return CompletableFuture.completedFuture(false);
            }
            chunkApplies.add(new AppliedChunk(token, List.copyOf(observations)));
            complete.add(token.chunk());
            dirtyState.remove(token.chunk());
            revision++;
            return CompletableFuture.completedFuture(true);
        }

        @Override
        public CompletableFuture<Boolean> abandonChunkScan(ScanToken token) {
            abandoned++;
            return CompletableFuture.completedFuture(true);
        }

        @Override
        public CompletableFuture<Optional<ScanToken>> beginContainerUpdates(int areaId, long geometryRevision, ChunkKey chunk) {
            dirtyBeginCalls++;
            if (failDirtyBegins || failDirtyBeginAreas.contains(areaId)) {
                return simulatedFailure();
            }
            AreaDefinition area = find(areaId);
            if (area == null || area.geometryRevision() != geometryRevision
                    || !complete.contains(chunk) && !dirtyState.contains(chunk)) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            ScanToken token = token(areaId, chunk, ++nextToken);
            tokens.put(token.generation(), token);
            dirtyState.add(chunk);
            revision++;
            if (!deferContainerBegins) {
                return CompletableFuture.completedFuture(Optional.of(token));
            }
            CompletableFuture<Optional<ScanToken>> pending = new CompletableFuture<>();
            pendingContainerBegins.add(pending);
            pendingContainerTokens.add(token);
            return pending;
        }

        private void completeContainerBegins() {
            deferContainerBegins = false;
            List<CompletableFuture<Optional<ScanToken>>> futures = new ArrayList<>(pendingContainerBegins);
            List<ScanToken> completed = new ArrayList<>(pendingContainerTokens);
            pendingContainerBegins.clear();
            pendingContainerTokens.clear();
            for (int i = 0; i < futures.size(); i++) {
                futures.get(i).complete(Optional.of(completed.get(i)));
            }
        }

        @Override
        public CompletableFuture<Boolean> applyContainerUpdates(ScanToken token, List<ContainerObservation> upserts,
                                                                List<ContainerKey> removals) {
            dirtyApplyCalls++;
            if (failDirtyApply || failDirtyApplyAreas.contains(token.areaId())) {
                return simulatedFailure();
            }
            if (!tokens.containsKey(token.generation())) {
                return CompletableFuture.completedFuture(false);
            }
            dirtyApplies.add(new AppliedDirty(token, List.copyOf(upserts), List.copyOf(removals)));
            dirtyState.remove(token.chunk());
            complete.add(token.chunk());
            revision++;
            return CompletableFuture.completedFuture(true);
        }

        @Override
        public CompletableFuture<Integer> invalidateChunk(ChunkKey chunk) {
            invalidationCalls++;
            if (failInvalidation) {
                return simulatedFailure();
            }
            if (!deferInvalidation) {
                commitInvalidation(chunk);
                return CompletableFuture.completedFuture(1);
            }
            CompletableFuture<Integer> pending = new CompletableFuture<>();
            pendingInvalidations.add(() -> {
                commitInvalidation(chunk);
                pending.complete(1);
            });
            return pending;
        }

        private void commitInvalidation(ChunkKey chunk) {
            invalidated.add(chunk);
            if (complete.remove(chunk)) {
                dirtyState.add(chunk);
            }
            revision++;
        }

        private void completeInvalidations() {
            deferInvalidation = false;
            List<Runnable> actions = new ArrayList<>(pendingInvalidations);
            pendingInvalidations.clear();
            for (Runnable action : actions) {
                action.run();
            }
        }

        @Override
        public CompletableFuture<Integer> markChunkStale(ChunkKey chunk) {
            markStaleCalls++;
            if (failMarkStale) {
                return simulatedFailure();
            }
            stales.add(chunk);
            complete.remove(chunk);
            dirtyState.remove(chunk);
            revision++;
            return CompletableFuture.completedFuture(1);
        }

        @Override
        public CompletableFuture<Long> inventoryRevision() {
            inventoryRevisionCalls++;
            if (failInventoryRevision) {
                return simulatedFailure();
            }
            if (deferRevision) {
                CompletableFuture<Long> pending = new CompletableFuture<>();
                pendingRevisions.add(pending);
                return pending;
            }
            return CompletableFuture.completedFuture(revision);
        }

        private void completeRevisions() {
            deferRevision = false;
            List<CompletableFuture<Long>> futures = new ArrayList<>(pendingRevisions);
            pendingRevisions.clear();
            for (CompletableFuture<Long> future : futures) {
                future.complete(revision);
            }
        }

        private ScanToken token(int areaId, ChunkKey chunk, long generation) {
            AreaDefinition area = find(areaId);
            return new ScanToken(epoch, areaId, area.geometryRevision(), chunk,
                    generation, 0, 0, generation);
        }

        private AreaDefinition find(int areaId) {
            for (AreaDefinition area : areas) {
                if (area.id() == areaId) {
                    return area;
                }
            }
            return null;
        }

        private static <T> CompletableFuture<T> simulatedFailure() {
            return CompletableFuture.failedFuture(new IllegalStateException("simulated storage failure"));
        }
    }

    private record AppliedChunk(AreaScanBackend.ScanToken token, List<ContainerObservation> observations) {
    }

    private record AppliedDirty(AreaScanBackend.ScanToken token,
                                List<ContainerObservation> upserts,
                                List<ContainerKey> removals) {
    }

    private static final class FakeSource implements AreaSnapshotSource {
        private final Set<ChunkKey> loaded = new LinkedHashSet<>();
        private final Map<ChunkKey, List<ContainerObservation>> full = new HashMap<>();
        private final Map<ChunkKey, List<ChunkScanSlice>> scripted = new HashMap<>();
        private final Map<ContainerKey, ContainerObservation> selected = new HashMap<>();
        private final List<List<AreaBounds>> scanFilters = new ArrayList<>();
        private int scanCalls;
        private int dirtyReads;
        private int maxSlotsPerCall;
        private boolean scanThrows;

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public Set<ChunkKey> loadedChunks() {
            return Set.copyOf(loaded);
        }

        @Override
        public boolean isChunkLoaded(ChunkKey chunk) {
            return loaded.contains(chunk);
        }

        @Override
        public ChunkScanSlice scanChunk(ChunkKey chunk, ChunkScanFilter filter, ChunkScanCursor cursor,
                                        ScanBudget budget) {
            scanCalls++;
            scanFilters.add(filter.bounds());
            maxSlotsPerCall = Math.max(maxSlotsPerCall, budget.maxSlots());
            if (scanThrows) {
                throw new IllegalStateException("simulated source read failure");
            }
            List<ChunkScanSlice> slices = scripted.get(chunk);
            if (slices != null && !slices.isEmpty()) {
                return slices.remove(0);
            }
            List<ContainerObservation> observations = full.getOrDefault(chunk, List.of());
            return ChunkScanSlice.complete(observations, observations.size(), observations.size());
        }

        @Override
        public ContainerReadResult readContainers(ChunkKey chunk, ChunkScanFilter filter, Set<ContainerKey> keys,
                                                  ScanBudget budget) {
            dirtyReads++;
            maxSlotsPerCall = Math.max(maxSlotsPerCall, budget.maxSlots());
            List<ContainerObservation> observations = new ArrayList<>();
            for (ContainerKey key : keys) {
                ContainerObservation observation = selected.get(key);
                if (observation != null) {
                    observations.add(observation);
                }
            }
            return new ContainerReadResult(observations, true, false, observations.size(), observations.size());
        }
    }

    private static AreaDefinition area(int id, String project, int x1, int x2, int z1, int z2) {
        return area(id, project, WORLD, x1, x2, z1, z2);
    }

    private static AreaDefinition area(int id, String project, String world,
                                       int x1, int x2, int z1, int z2) {
        return new AreaDefinition(id, project, AreaKind.STAGING_AREA, "Area " + id, world,
                new AreaBounds(x1, 0, z1, x2, 10, z2), id, id);
    }

    private static AreaDefinition warehouse(int id, String world,
                                           int x1, int y1, int z1, int x2, int y2, int z2) {
        return new AreaDefinition(id, null, AreaKind.WAREHOUSE, "Warehouse " + id, world,
                new AreaBounds(x1, y1, z1, x2, y2, z2), id, id);
    }

    private static ChunkKey chunk(int x, int z) {
        return chunk(WORLD, x, z);
    }

    private static ChunkKey chunk(String world, int x, int z) {
        return new ChunkKey(world, x, z);
    }

    private static ContainerKey key(int x, int y, int z) {
        return new ContainerKey(WORLD, x, y, z);
    }

    private static ContainerObservation observation(int x, int y, int z, String item, long count) {
        return new ContainerObservation(key(x, y, z), Map.of(item, count), "");
    }

    private static AreaInventoryView view(boolean known, long revision) {
        return new AreaInventoryView(Map.of(), Map.of(), List.of(), known, false, revision);
    }

    private static boolean containsCount(AppliedChunk applied, String item, long count) {
        for (ContainerObservation observation : applied.observations()) {
            if (Long.valueOf(count).equals(observation.counts().get(item))) {
                return true;
            }
        }
        return false;
    }
}
