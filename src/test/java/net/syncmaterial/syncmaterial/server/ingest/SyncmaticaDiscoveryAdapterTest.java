package net.syncmaterial.syncmaterial.server.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

class SyncmaticaDiscoveryAdapterTest {
    @TempDir Path temporary;

    private ServerRuntime runtime;
    private Path world;
    private Path config;
    private Path litematics;

    @BeforeEach
    void setUp() throws Exception {
        world = temporary.resolve("world");
        config = world.resolve("syncmatica");
        litematics = Files.createDirectories(temporary.resolve("game/syncmatics"));
        runtime = mock(ServerRuntime.class);
        when(runtime.isOpen()).thenReturn(true);
        when(runtime.worldRoot()).thenReturn(world);
        when(runtime.ingest(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(runtime.removeProject(anyString())).thenReturn(CompletableFuture.completedFuture(null));
    }

    @Test
    void bindsOnlyTheOwningWorldAndDetachesBeforeContextReplacement() {
        FakeManager manager = new FakeManager(litematics);
        AtomicReference<Object> current = new AtomicReference<>(context(true, config, manager));
        var adapter = new SyncmaticaDiscoveryAdapter(current::get);
        adapter.attach(runtime);
        adapter.register();
        adapter.register();
        assertEquals(1, manager.added.size());
        Object oldConsumer = manager.added.getFirst();

        FakeManager replacement = new FakeManager(litematics);
        current.set(context(true, config, replacement));
        adapter.register();
        assertEquals(List.of(oldConsumer), manager.removed);
        assertEquals(1, replacement.added.size());
        adapter.close();
        assertEquals(List.of(replacement.added.getFirst()), replacement.removed);
    }

    @Test
    void wrongWorldOrClientContextCannotSubscribe() {
        FakeManager wrongWorld = new FakeManager(litematics);
        FakeManager client = new FakeManager(litematics);
        AtomicReference<Object> current = new AtomicReference<>(
                context(true, temporary.resolve("other/syncmatica"), wrongWorld));
        var adapter = new SyncmaticaDiscoveryAdapter(current::get);
        adapter.attach(runtime);
        adapter.register();
        current.set(context(false, config, client));
        adapter.register();
        assertTrue(wrongWorld.added.isEmpty());
        assertTrue(client.added.isEmpty());
        adapter.close();
    }

    @Test
    void uploadUsesTheManagersActivePlacementInsteadOfTheLateEvent() throws Exception {
        FakeManager manager = new FakeManager(litematics);
        UUID id = UUID.randomUUID();
        UUID lateHash = UUID.randomUUID();
        UUID activeHash = UUID.randomUUID();
        FakePlacement late = new FakePlacement(id, lateHash, "Late name", "Late owner");
        FakePlacement active = new FakePlacement(id, activeHash, "Active name", "Active owner");
        Files.writeString(litematics.resolve(lateHash + ".litematic"), "late fixture");
        Files.writeString(litematics.resolve(activeHash + ".litematic"), "active fixture");
        manager.active.put(id, active);
        var context = context(true, config, manager);
        var adapter = new SyncmaticaDiscoveryAdapter(() -> context);
        adapter.attach(runtime);
        adapter.register();

        manager.added.getFirst().accept(late);

        ArgumentCaptor<SchematicMetadata> captor = ArgumentCaptor.forClass(SchematicMetadata.class);
        verify(runtime).ingest(captor.capture());
        SchematicMetadata metadata = captor.getValue();
        assertEquals(id.toString(), metadata.id());
        assertEquals(activeHash.toString(), metadata.hash());
        assertEquals(activeHash + ".litematic", metadata.file().getFileName().toString());
        assertEquals("Active name", metadata.name());
        assertEquals("Active owner", metadata.owner().name());
        assertEquals(1, manager.lookups);
    }

    @Test
    void liveSourceReplacementWithoutTickRejectsUploadAndRemoval() throws Exception {
        FakeManager manager = new FakeManager(litematics);
        UUID id = UUID.randomUUID();
        FakePlacement placement = new FakePlacement(id, id, "Uploaded", "Player0");
        Files.writeString(litematics.resolve(id + ".litematic"), "fixture");
        AtomicReference<Object> current = new AtomicReference<>(context(true, config, manager));
        var adapter = new SyncmaticaDiscoveryAdapter(current::get);
        adapter.attach(runtime);
        adapter.register();
        Consumer<Object> consumer = manager.added.getFirst();

        manager.active.put(id, placement);
        consumer.accept(placement);
        verify(runtime).ingest(any());

        manager.active.clear();
        consumer.accept(placement);
        verify(runtime).removeProject(id.toString());
        int lookupsAfterRemoval = manager.lookups;
        clearInvocations(runtime);

        // The world is replaced, but the periodic registration tick has not run yet.
        current.set(context(true, config, new FakeManager(litematics)));
        manager.active.put(id, placement);
        consumer.accept(placement);
        assertEquals(lookupsAfterRemoval, manager.lookups);
        manager.active.clear();
        consumer.accept(placement);
        assertEquals(lookupsAfterRemoval, manager.lookups);
        verify(runtime, never()).ingest(any());
        verify(runtime, never()).removeProject(anyString());
    }

    @Test
    void closeDuringMetadataReadRejectsThePendingUpload() throws Exception {
        FakeManager manager = new FakeManager(litematics);
        UUID id = UUID.randomUUID();
        Files.writeString(litematics.resolve(id + ".litematic"), "fixture");
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakePlacement active = new FakePlacement(id, id, "Uploaded", "Player0");
        active.onName = () -> {
            reading.countDown();
            await(release);
        };
        manager.active.put(id, active);
        var context = context(true, config, manager);
        var adapter = new SyncmaticaDiscoveryAdapter(() -> context);
        adapter.attach(runtime);
        adapter.register();
        Consumer<Object> consumer = manager.added.getFirst();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> pending = executor.submit(() -> consumer.accept(active));
            assertTrue(reading.await(5, TimeUnit.SECONDS), "metadata read did not start");
            adapter.close();
            release.countDown();
            pending.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        verify(runtime, never()).ingest(any());
        verify(runtime, never()).removeProject(anyString());
        assertEquals(List.of(consumer), manager.removed);
    }

    @Test
    void contextReplacementDuringMetadataReadRejectsThePendingUpload() throws Exception {
        FakeManager manager = new FakeManager(litematics);
        UUID id = UUID.randomUUID();
        Files.writeString(litematics.resolve(id + ".litematic"), "fixture");
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakePlacement active = new FakePlacement(id, id, "Uploaded", "Player0");
        active.onName = () -> {
            reading.countDown();
            await(release);
        };
        manager.active.put(id, active);
        FakeManager replacement = new FakeManager(litematics);
        AtomicReference<Object> current = new AtomicReference<>(context(true, config, manager));
        var adapter = new SyncmaticaDiscoveryAdapter(current::get);
        adapter.attach(runtime);
        adapter.register();
        Consumer<Object> consumer = manager.added.getFirst();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> pending = executor.submit(() -> consumer.accept(active));
            assertTrue(reading.await(5, TimeUnit.SECONDS), "metadata read did not start");
            current.set(context(true, config, replacement));
            adapter.register();
            release.countDown();
            pending.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        verify(runtime, never()).ingest(any());
        assertEquals(List.of(consumer), manager.removed);
        assertEquals(1, replacement.added.size());
        adapter.close();
    }

    @Test
    void sourceReplacementDuringMetadataReadRejectsThePendingUploadWithoutTick() throws Exception {
        FakeManager manager = new FakeManager(litematics);
        UUID id = UUID.randomUUID();
        Files.writeString(litematics.resolve(id + ".litematic"), "fixture");
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakePlacement active = new FakePlacement(id, id, "Uploaded", "Player0");
        active.onName = () -> {
            reading.countDown();
            await(release);
        };
        manager.active.put(id, active);
        AtomicReference<Object> current = new AtomicReference<>(context(true, config, manager));
        var adapter = new SyncmaticaDiscoveryAdapter(current::get);
        adapter.attach(runtime);
        adapter.register();
        Consumer<Object> consumer = manager.added.getFirst();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> pending = executor.submit(() -> consumer.accept(active));
            assertTrue(reading.await(5, TimeUnit.SECONDS), "metadata read did not start");
            // The live source changed, but no periodic register() tick has run yet.
            current.set(context(true, config, new FakeManager(litematics)));
            release.countDown();
            pending.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        verify(runtime, never()).ingest(any());
        verify(runtime, never()).removeProject(anyString());
        assertTrue(manager.removed.isEmpty());
        adapter.close();
    }

    @Test
    void closeDuringActiveLookupRejectsThePendingRemoval() throws Exception {
        FakeManager manager = new FakeManager(litematics);
        UUID id = UUID.randomUUID();
        FakePlacement event = new FakePlacement(id, id, "Uploaded", "Player0");
        CountDownLatch lookup = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        manager.onLookup = () -> {
            lookup.countDown();
            await(release);
        };
        var context = context(true, config, manager);
        var adapter = new SyncmaticaDiscoveryAdapter(() -> context);
        adapter.attach(runtime);
        adapter.register();
        Consumer<Object> consumer = manager.added.getFirst();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> pending = executor.submit(() -> consumer.accept(event));
            assertTrue(lookup.await(5, TimeUnit.SECONDS), "active lookup did not start");
            adapter.close();
            release.countDown();
            pending.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        verify(runtime, never()).ingest(any());
        verify(runtime, never()).removeProject(anyString());
    }

    @Test
    void activePlacementRemovalReachesTheRuntimeOnlyWhileRegistered() {
        FakeManager manager = new FakeManager(litematics);
        UUID id = UUID.randomUUID();
        FakePlacement placement = new FakePlacement(id, id, "Uploaded", "Player0");
        AtomicReference<Object> current = new AtomicReference<>(context(true, config, manager));
        var adapter = new SyncmaticaDiscoveryAdapter(current::get);
        adapter.attach(runtime);
        adapter.register();
        Consumer<Object> consumer = manager.added.getFirst();

        consumer.accept(placement);
        verify(runtime).removeProject(id.toString());

        adapter.close();
        clearInvocations(runtime);
        consumer.accept(placement);
        verify(runtime, never()).removeProject(anyString());
    }

    @Test
    void missingFileDoesNotIngestOrDelete() throws Exception {
        FakeManager manager = new FakeManager(litematics);
        UUID id = UUID.randomUUID();
        FakePlacement placement = new FakePlacement(id, id, "Uploaded", "Player0");
        manager.active.put(id, placement);
        var context = context(true, config, manager);
        var adapter = new SyncmaticaDiscoveryAdapter(() -> context);
        adapter.attach(runtime);
        adapter.register();
        manager.added.getFirst().accept(placement);
        verify(runtime, never()).ingest(any());
        verify(runtime, never()).removeProject(anyString());
        adapter.close();
    }

    @Test
    void persistentRegistrationFailureRetriesWithBoundedLogsAndRearmsAfterSuccess() {
        AtomicLong clock = new AtomicLong();
        List<String> warnings = new ArrayList<>();
        FakeManager manager = new FakeManager(litematics);
        manager.registrationFailure = new IllegalStateException("registration unavailable");
        AtomicReference<Object> current = new AtomicReference<>(context(true, config, manager));
        var adapter = registrationAdapter(current, clock, warnings);
        adapter.attach(runtime);

        adapter.register();
        adapter.register();
        assertEquals(2, manager.addAttempts, "throttling must not stop real registration retries");
        assertEquals(1, warnings.size());

        clock.addAndGet(Duration.ofSeconds(29).toNanos());
        adapter.register();
        assertEquals(3, manager.addAttempts);
        assertEquals(1, warnings.size());
        clock.addAndGet(Duration.ofSeconds(1).toNanos());
        adapter.register();
        assertEquals(4, manager.addAttempts);
        assertEquals(2, warnings.size());

        manager.registrationFailure = null;
        adapter.register();
        assertEquals(1, manager.added.size());

        FakeManager failingAgain = new FakeManager(litematics);
        failingAgain.registrationFailure = new IllegalStateException("registration failed again");
        current.set(context(true, config, failingAgain));
        adapter.register();
        assertEquals(3, warnings.size(), "success and a later registration failure must re-arm logging");
        assertEquals(1, failingAgain.addAttempts);
        adapter.close();
    }

    @Test
    void candidateReplacementRearmsRegistrationFailureLoggingImmediately() {
        AtomicLong clock = new AtomicLong();
        List<String> warnings = new ArrayList<>();
        FakeManager first = new FakeManager(litematics);
        FakeManager second = new FakeManager(litematics);
        first.registrationFailure = new IllegalStateException("first failed");
        second.registrationFailure = new IllegalStateException("second failed");
        Object firstContext = context(true, config, first);
        Object secondContext = context(true, config, second);
        AtomicReference<Object> current = new AtomicReference<>(firstContext);
        var adapter = registrationAdapter(current, clock, warnings);
        adapter.attach(runtime);

        adapter.register();
        adapter.register();
        assertEquals(1, warnings.size());
        current.set(secondContext);
        adapter.register();
        assertEquals(2, warnings.size(), "a new candidate must not inherit the old candidate's log window");
        current.set(firstContext);
        adapter.register();
        assertEquals(3, warnings.size(), "changing back is also a candidate change");
        assertEquals(3, first.addAttempts);
        assertEquals(1, second.addAttempts);
        adapter.close();
    }

    @Test
    void overlongManagerMetadataIsRejectedBeforeIngest() throws Exception {
        UUID nameId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        FakePlacement longName = new FakePlacement(nameId, nameId, "n".repeat(257), "Player0");
        FakePlacement longOwner = new FakePlacement(ownerId, ownerId, "Uploaded", "o".repeat(257));
        Files.writeString(litematics.resolve(nameId + ".litematic"), "fixture");
        Files.writeString(litematics.resolve(ownerId + ".litematic"), "fixture");

        for (FakePlacement placement : List.of(longName, longOwner)) {
            FakeManager manager = new FakeManager(litematics);
            manager.active.put(placement.id, placement);
            var context = context(true, config, manager);
            var adapter = new SyncmaticaDiscoveryAdapter(() -> context);
            adapter.attach(runtime);
            adapter.register();
            manager.added.getFirst().accept(placement);
            adapter.close();
        }

        verify(runtime, never()).ingest(any());
        verify(runtime, never()).removeProject(anyString());
    }

    @Test
    void metadataLengthBoundaryAndLegacyNameFallbackArePreserved() throws Exception {
        FakeManager bounded = new FakeManager(litematics);
        UUID boundedId = UUID.randomUUID();
        String boundedName = "n".repeat(256);
        String boundedOwner = "o".repeat(256);
        FakePlacement boundedPlacement = new FakePlacement(boundedId, boundedId, boundedName, boundedOwner);
        Files.writeString(litematics.resolve(boundedId + ".litematic"), "fixture");
        bounded.active.put(boundedId, boundedPlacement);
        var boundedContext = context(true, config, bounded);
        var boundedAdapter = new SyncmaticaDiscoveryAdapter(() -> boundedContext);
        boundedAdapter.attach(runtime);
        boundedAdapter.register();
        bounded.added.getFirst().accept(boundedPlacement);

        ArgumentCaptor<SchematicMetadata> captor = ArgumentCaptor.forClass(SchematicMetadata.class);
        verify(runtime).ingest(captor.capture());
        assertEquals(boundedName, captor.getValue().name());
        assertEquals(boundedOwner, captor.getValue().owner().name());
        boundedAdapter.close();
        clearInvocations(runtime);

        FakeManager legacy = new FakeManager(litematics);
        UUID legacyId = UUID.randomUUID();
        FakeLegacyPlacement legacyPlacement = new FakeLegacyPlacement(legacyId, legacyId, "LegacyOwner");
        Files.writeString(litematics.resolve(legacyId + ".litematic"), "fixture");
        legacy.active.put(legacyId, legacyPlacement);
        var legacyContext = context(true, config, legacy);
        var legacyAdapter = new SyncmaticaDiscoveryAdapter(() -> legacyContext);
        legacyAdapter.attach(runtime);
        legacyAdapter.register();
        legacy.added.getFirst().accept(legacyPlacement);

        verify(runtime).ingest(captor.capture());
        assertEquals(legacyId + ".litematic", captor.getValue().name());
        assertEquals("LegacyOwner", captor.getValue().owner().name());
        legacyAdapter.close();
    }

    private SyncmaticaDiscoveryAdapter registrationAdapter(AtomicReference<Object> current,
                                                            AtomicLong clock, List<String> warnings) {
        return new SyncmaticaDiscoveryAdapter(current::get, clock::get, Duration.ofSeconds(30),
                (message, error) -> warnings.add(message), (message, error) -> warnings.add(message));
    }

    private FakeContext context(boolean server, Path config, FakeManager manager) {
        return new FakeContext(server, config, manager);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test latch timed out");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("test latch interrupted", error);
        }
    }

    public static final class FakeContext {
        private final boolean server;
        private final Path config;
        private final FakeManager manager;

        FakeContext(boolean server, Path config, FakeManager manager) {
            this.server = server;
            this.config = config;
            this.manager = manager;
        }

        public boolean isServer() { return server; }
        public Path getConfigFolder() { return config; }
        public FakeManager getSyncmaticManager() { return manager; }
        public Path getLitematicFolder() { return manager.litematics; }
    }

    public static final class FakeManager {
        private final List<Consumer<Object>> added = new ArrayList<>();
        private final List<Consumer<Object>> removed = new ArrayList<>();
        private final Map<UUID, Object> active = new HashMap<>();
        private final Path litematics;
        private int lookups;
        private int addAttempts;
        private Runnable onLookup;
        private RuntimeException registrationFailure;

        FakeManager(Path litematics) {
            this.litematics = litematics;
        }

        public void addServerPlacementConsumer(Consumer<Object> consumer) {
            addAttempts++;
            if (registrationFailure != null) throw registrationFailure;
            added.add(consumer);
        }
        public void removeServerPlacementConsumer(Consumer<Object> consumer) { removed.add(consumer); }
        public Object getPlacement(UUID id) {
            lookups++;
            Runnable hook = onLookup;
            onLookup = null;
            if (hook != null) hook.run();
            return active.get(id);
        }
    }

    public static final class FakePlacement {
        private final UUID id;
        private final UUID hash;
        private final String name;
        private final String ownerName;
        private Runnable onName;

        FakePlacement(UUID id, UUID hash, String name, String ownerName) {
            this.id = id;
            this.hash = hash;
            this.name = name;
            this.ownerName = ownerName;
        }

        public UUID getId() { return id; }
        public UUID getHash() { return hash; }
        public String getName() {
            Runnable hook = onName;
            if (hook != null) hook.run();
            return name;
        }
        public FakeOwner getOwner() { return new FakeOwner(ownerName); }
    }

    public static final class FakeOwner {
        private final String name;

        FakeOwner(String name) { this.name = name; }
        public String getName() { return name; }
    }

    /** Simulates an older Syncmatica placement without getName(). */
    public static final class FakeLegacyPlacement {
        private final UUID id;
        private final UUID hash;
        private final String ownerName;

        FakeLegacyPlacement(UUID id, UUID hash, String ownerName) {
            this.id = id;
            this.hash = hash;
            this.ownerName = ownerName;
        }

        public UUID getId() { return id; }
        public UUID getHash() { return hash; }
        public FakeOwner getOwner() { return new FakeOwner(ownerName); }
    }
}
