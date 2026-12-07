package net.syncmaterial.syncmaterial.server.ingest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.server.storage.SqliteProjectStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlacementsDiscoveryTest {
    @TempDir
    Path root;

    @Test
    void contentHashIsNotTheProjectIdentity() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Files.writeString(files.resolve("shared.litematic"), "test fixture");
        Files.writeString(placements, document(entry("a", "shared"), entry("b", "shared")));
        var changed = new CopyOnWriteArrayList<String>();
        var errors = new CopyOnWriteArrayList<Throwable>();
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newFixedThreadPool(2);
             var ingest = new IngestService(store, path -> List.of(new MaterialCount("minecraft:stone", 64)), executor)) {
            var discovery = new PlacementsDiscovery(placements, files, ingest, changed::add, errors::add);
            discovery.scan();
            await(() -> changed.size() == 2);
            assertEquals(2, store.listProjects().get().size());
            assertTrue(errors.isEmpty());
            Files.writeString(placements, document(entry("b", "shared")));
            discovery.scan();
            await(() -> changed.size() == 3);
            assertTrue(store.findProject("a").get().isEmpty());
            assertTrue(store.findProject("b").get().isPresent());
        }
    }

    @Test
    void invalidDocumentDoesNotDeletePreviouslyCommittedProjects() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Files.writeString(files.resolve("hash.litematic"), "test fixture");
        Files.writeString(placements, document(entry("a", "hash")));
        var changed = new CopyOnWriteArrayList<String>();
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store, path -> List.of(new MaterialCount("minecraft:stone", 64)), executor)) {
            var discovery = new PlacementsDiscovery(placements, files, ingest, changed::add, error -> {});
            discovery.scan();
            await(() -> changed.size() == 1);
            Files.writeString(placements, "{\"placements\":[{\"id\":\"broken\"}]}");
            discovery.scan();
            assertTrue(store.findProject("a").get().isPresent());
            Files.writeString(placements, "not valid json");
            org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, discovery::scan);
            assertTrue(store.findProject("a").get().isPresent());
        }
    }

    @Test
    void malformedEntryDoesNotBlockValidImportsOrDeleteCommittedProjects() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Files.writeString(files.resolve("old.litematic"), "old fixture");
        Files.writeString(files.resolve("new.litematic"), "new fixture");
        Files.writeString(placements, document(entry("keep", "old"), entry("remove", "old")));
        var changed = new CopyOnWriteArrayList<String>();
        var errors = new CopyOnWriteArrayList<Throwable>();
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newFixedThreadPool(2);
             var ingest = new IngestService(store, path -> List.of(new MaterialCount("minecraft:stone", 64)), executor)) {
            var discovery = new PlacementsDiscovery(placements, files, ingest, changed::add, errors::add);
            discovery.scan();
            await(() -> store.listProjects().join().size() == 2);

            Files.writeString(placements, "{\"placements\":[{\"id\":\"broken\"},"
                    + entry("keep", "new") + "]}");
            discovery.scan();
            await(() -> store.findProject("keep").join().orElseThrow().hash().equals("new"));
            assertTrue(store.findProject("remove").join().isPresent(),
                    "a partially invalid document must not delete a missing entry");
            assertEquals(1, errors.size());
            discovery.scan();
            assertEquals(1, errors.size(), "unchanged invalid entry must not spam every scan");

            Files.writeString(placements, document(entry("keep", "new")));
            discovery.scan();
            await(() -> store.findProject("remove").join().isEmpty());
        }
    }

    @Test
    void duplicateIdCannotSelectAWinnerOrDeleteDurableProjects() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Files.writeString(files.resolve("old.litematic"), "old fixture");
        Files.writeString(files.resolve("new.litematic"), "new fixture");
        Files.writeString(placements, document(entry("project", "old")));
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store, path -> List.of(new MaterialCount("minecraft:stone", 64)), executor)) {
            var discovery = new PlacementsDiscovery(placements, files, ingest, ignored -> {}, ignored -> {});
            discovery.scan();
            await(() -> store.findProject("project").join().isPresent());
            var original = store.findProject("project").join().orElseThrow();
            Files.writeString(placements, document(entry("project", "new"), entry("project", "new")));
            discovery.scan();
            assertTrue(ingest.isMaterialSnapshotCurrent(original),
                    "duplicate rows must not announce an arbitrary content winner");
            assertEquals("old", store.findProject("project").join().orElseThrow().hash());

            Files.writeString(placements, document(entry("project", "new"), "{\"id\":\"project\"}"));
            discovery.scan();
            assertTrue(ingest.isMaterialSnapshotCurrent(original),
                    "a malformed duplicate must not select the valid row as a winner");
            assertEquals("old", store.findProject("project").join().orElseThrow().hash());

            Files.writeString(placements, document("{\"id\":\"project\"}", entry("project", "new")));
            discovery.scan();
            assertTrue(ingest.isMaterialSnapshotCurrent(original),
                    "a malformed first row must still reserve its ambiguous identity");

            Files.writeString(placements, document(entry("project", "new")));
            discovery.scan();
            await(() -> store.findProject("project").join().orElseThrow().hash().equals("new"));
        }
    }

    @Test
    void temporaryPlacementsFileIsARecoveryFallbackOnly() throws Exception {
        Path placements = root.resolve("placements.json");
        Path temporary = root.resolve("placements.json.new");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Files.writeString(files.resolve("old.litematic"), "old fixture");
        Files.writeString(files.resolve("new.litematic"), "new fixture");
        Files.writeString(temporary, document(entry("project", "old")));
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store, path -> List.of(new MaterialCount("minecraft:stone", 64)), executor)) {
            var discovery = new PlacementsDiscovery(placements, files, ingest, ignored -> {}, ignored -> {});
            discovery.scan();
            await(() -> store.findProject("project").join().isPresent());

            Files.writeString(placements, document(entry("project", "new")));
            Files.writeString(temporary, document());
            discovery.scan();
            await(() -> store.findProject("project").join().orElseThrow().hash().equals("new"));
            assertTrue(store.findProject("project").join().isPresent(),
                    "the primary file must win over a stale temporary file");

            var original = store.findProject("project").join().orElseThrow();
            Files.delete(placements);
            Files.delete(temporary);
            discovery.scan();
            assertTrue(ingest.isMaterialSnapshotCurrent(original),
                    "missing documents must not announce a deletion");
            assertTrue(store.findProject("project").join().isPresent());

            Files.writeString(temporary, document(entry("project", "old")));
            Files.writeString(placements, document());
            discovery.scan();
            await(() -> store.findProject("project").join().isEmpty());
        }
    }

    @Test
    void ambiguousFileDoesNotBlockValidEntriesAndExactHashResolvesTheAmbiguity() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Files.writeString(files.resolve("valid.litematic"), "valid fixture");
        Files.writeString(files.resolve("ambiguous-a.litematic"), "first fixture");
        Files.writeString(files.resolve("ambiguous-b.litematic"), "second fixture");
        Files.writeString(placements, document(entry("preserved", "valid")));
        var errors = new CopyOnWriteArrayList<Throwable>();
        var decoded = new CopyOnWriteArrayList<Path>();
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store, path -> {
                 decoded.add(path);
                 return List.of(new MaterialCount("minecraft:stone", 64));
             }, executor)) {
            var discovery = new PlacementsDiscovery(placements, files, ingest, ignored -> {}, errors::add);
            discovery.scan();
            await(() -> store.findProject("preserved").join().isPresent());

            Files.writeString(placements, document(entry("ambiguous", "ambiguous"), entry("valid", "valid")));
            discovery.scan();
            await(() -> store.findProject("valid").join().isPresent());
            assertTrue(store.findProject("ambiguous").join().isEmpty());
            assertTrue(store.findProject("preserved").join().isPresent());
            assertEquals(1, errors.size());

            Files.writeString(files.resolve("ambiguous.litematic"), "exact fixture");
            discovery.scan();
            await(() -> store.findProject("ambiguous").join().isPresent()
                    && store.findProject("preserved").join().isEmpty());
            assertEquals(files.resolve("ambiguous.litematic").toRealPath(), decoded.getLast());
        }
    }

    @Test
    void sameHashReappearanceRetriesAfterFailedReingestAndRestoresProject() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Path fileA = files.resolve("hashA.litematic");
        Files.writeString(fileA, "fixture A");
        Files.writeString(files.resolve("hashB.litematic"), "fixture B");
        Files.writeString(placements, document(entry("a", "hashA")));

        var changed = new CopyOnWriteArrayList<String>();
        var errors = new CopyOnWriteArrayList<Throwable>();
        CountDownLatch blockedBEntered = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store, path -> {
                 String name = path.getFileName().toString();
                 if ("hashB.litematic".equals(name)) {
                     blockedBEntered.countDown();
                     if (!releaseB.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("B release timed out");
                     return List.of(new MaterialCount("minecraft:dirt", 1));
                 }
                 if (!Files.isRegularFile(path)) throw new java.io.IOException("fixture missing: " + path);
                 return List.of(new MaterialCount("minecraft:stone", 64));
             }, executor)) {
            var discovery = new PlacementsDiscovery(placements, files, ingest, changed::add, errors::add);
            discovery.scan();
            await(() -> changed.size() == 1 && store.findProject("a").join().isPresent());

            // Hold a content update (B) in the decoder so the subsequent delete stays queued.
            Files.writeString(placements, document(entry("a", "hashB")));
            discovery.scan();
            assertTrue(blockedBEntered.await(5, TimeUnit.SECONDS));

            Files.writeString(placements, document());
            discovery.scan();

            // Reappear with the original metadata while the file is unavailable: the queued
            // re-ingest runs after the queued delete and fails with an empty database.
            Files.delete(fileA);
            Files.writeString(placements, document(entry("a", "hashA")));
            discovery.scan();
            releaseB.countDown();

            await(() -> errors.size() >= 1 && store.findProject("a").join().isEmpty());

            // Restoring the file must retry despite committed still holding the same metadata.
            Files.writeString(fileA, "fixture A restored");
            discovery.scan();
            await(() -> store.findProject("a").join()
                    .map(project -> "hashA".equals(project.hash())).orElse(false));

            // A successful retry clears the marker: another scan must not notify again.
            int changedAfterRecovery = changed.size();
            discovery.scan();
            Thread.sleep(200);
            assertEquals(changedAfterRecovery, changed.size());
        } finally {
            releaseB.countDown();
        }
    }

    @Test
    void failedLatestAnnouncementNotifiesSubscribersAndKeepsPreservedRowsUntilRetry() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Files.writeString(files.resolve("hashA.litematic"), "fixture A");
        Files.writeString(files.resolve("hashB.litematic"), "fixture B");
        Files.writeString(placements, document(entry("a", "hashA")));

        var changed = new CopyOnWriteArrayList<String>();
        var errors = new CopyOnWriteArrayList<Throwable>();
        var failB = new java.util.concurrent.atomic.AtomicBoolean(true);
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store, path -> {
                 if ("hashB.litematic".equals(path.getFileName().toString())) {
                     if (failB.get()) throw new java.io.IOException("fixture B is broken");
                     return List.of(new MaterialCount("minecraft:stone", 64));
                 }
                 return List.of(new MaterialCount("minecraft:stone", 32));
             }, executor)) {
            var discovery = new PlacementsDiscovery(placements, files, ingest, changed::add, errors::add);
            discovery.scan();
            await(() -> changed.size() == 1 && store.findProject("a").join().isPresent());

            var oldSnapshot = store.findProject("a").get().orElseThrow();
            int materialId = oldSnapshot.materials().get(0).id();
            var alice = new PlayerIdentity(null, "Alice");
            assertTrue(store.join("a", materialId, alice).get(5, TimeUnit.SECONDS));
            store.recordInventory("a", materialId, alice, 4).get(5, TimeUnit.SECONDS);
            assertTrue(ingest.isMaterialSnapshotCurrent(oldSnapshot));
            int changedBeforeFailure = changed.size();

            // The newer announcement is accepted first, then fails to parse. Subscribers
            // must still be told to re-read so the freshness guard can reject the rows.
            Files.writeString(placements, document(entry("a", "hashB")));
            discovery.scan();
            await(() -> errors.size() == 1 && changed.size() == changedBeforeFailure + 1);

            var preserved = store.findProject("a").get().orElseThrow();
            assertEquals("hashA", preserved.hash());
            assertEquals(32, preserved.materials().get(0).required());
            assertEquals(materialId, preserved.materials().get(0).id());
            assertEquals(1, store.snapshot("a").get().orElseThrow().claims().size());
            assertEquals(4L, store.inventory("a", alice).get(5, TimeUnit.SECONDS).get(materialId));
            assertFalse(ingest.isMaterialSnapshotCurrent(preserved),
                    "the accepted newer hash must reject the preserved old rows");
            assertEquals("a", changed.get(changed.size() - 1),
                    "the failed latest announcement must request a re-read");

            // Retrying the announced hash must succeed and become current again.
            failB.set(false);
            int changedBeforeRetry = changed.size();
            discovery.scan();
            await(() -> changed.size() == changedBeforeRetry + 1
                    && store.findProject("a").join()
                    .map(project -> "hashB".equals(project.hash())
                            && project.materials().get(0).required() == 64).orElse(false));

            var retried = store.findProject("a").get().orElseThrow();
            assertEquals(materialId, retried.materials().get(0).id());
            assertEquals(1, store.snapshot("a").get().orElseThrow().claims().size());
            assertTrue(ingest.isMaterialSnapshotCurrent(retried));
        }
    }

    private static void await(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) throw new AssertionError("Discovery did not settle");
            Thread.sleep(5);
        }
    }

    private static String entry(String id, String hash) {
        return "{\"id\":\"" + id + "\",\"hash\":\"" + hash + "\",\"display_name\":\"Test\",\"owner\":{\"name\":\"Owner\"}}";
    }

    private static String document(String... entries) {
        return "{\"placements\":[" + String.join(",", entries) + "]}";
    }
}
