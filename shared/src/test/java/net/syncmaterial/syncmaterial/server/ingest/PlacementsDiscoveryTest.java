package net.syncmaterial.syncmaterial.server.ingest;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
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
    void initializationFailureDoesNotDeleteAndRetriesBeforeReconciling() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Files.writeString(placements, document());
        SchematicMetadata existing = new SchematicMetadata("a", "A", files.resolve("a.litematic"),
                "a", new PlayerIdentity(null, "Player0"));
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store, path -> List.of(new MaterialCount("minecraft:stone", 64)), executor)) {
            store.ingest(existing, List.of(new MaterialCount("minecraft:stone", 64)), "fixture").join();
            AtomicInteger reads = new AtomicInteger();
            var discovery = new PlacementsDiscovery(placements, files, ingest, ignored -> {}, ignored -> {}, () -> {
                if (reads.getAndIncrement() == 0) {
                    return java.util.concurrent.CompletableFuture.failedFuture(
                            new IllegalStateException("injected persisted read failure"));
                }
                return store.listSchematicMetadata();
            });

            org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, discovery::scan);
            assertTrue(store.findProject("a").join().isPresent(),
                    "a failed initialization read must not delete durable projects");

            discovery.scan();

            await(() -> store.findProject("a").join().isEmpty());
            assertEquals(2, reads.get(), "the next scan must retry initialization before deleting");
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
    void sizeBoundAcceptsNormalDocumentAndRejectsOversizedDeletion() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Files.writeString(files.resolve("hashA.litematic"), "fixture A");
        var changed = new CopyOnWriteArrayList<String>();
        var errors = new CopyOnWriteArrayList<Throwable>();
        int maxBytes = 8 * 1024 * 1024;
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store,
                     path -> List.of(new MaterialCount("minecraft:stone", 32)), executor)) {
            var discovery = new PlacementsDiscovery(placements, files, ingest, changed::add, errors::add);
            String normal = documentWithPadding(entry("a", "hashA"), maxBytes);
            assertEquals(maxBytes, normal.getBytes(StandardCharsets.UTF_8).length);
            Files.writeString(placements, normal);

            discovery.scan();

            await(() -> changed.size() == 1 && store.findProject("a").join().isPresent());
            assertTrue(errors.isEmpty());

            // This is valid, complete JSON which would authorize deletion if it were parsed.
            // The byte bound must reject it before its empty placements array is acted upon.
            String oversized = documentWithPadding("", maxBytes + 1);
            assertEquals(maxBytes + 1, oversized.getBytes(StandardCharsets.UTF_8).length);
            Files.writeString(placements, oversized);
            var error = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                    discovery::scan);

            assertEquals("Placements file exceeds its size limit", error.getMessage());
            assertTrue(store.findProject("a").get(5, TimeUnit.SECONDS).isPresent(),
                    "an oversized complete document must not delete durable projects");
            assertEquals(1, changed.size());
            assertTrue(errors.isEmpty());
        }
    }

    @Test
    void invalidUtf8InsideStringFailsBeforeAnyRealStoreWrite() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Path fileA = Files.writeString(files.resolve("hashA.litematic"), "fixture A");
        SchematicMetadata existing = storedMetadata("a", "Original", fileA, "hashA");
        var changed = new CopyOnWriteArrayList<String>();
        var errors = new CopyOnWriteArrayList<Throwable>();
        AtomicInteger acceptedIngests = new AtomicInteger();
        AtomicInteger acceptedRemovals = new AtomicInteger();
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store,
                     path -> List.of(new MaterialCount("minecraft:stone", 32)), executor)) {
            store.ingest(existing, List.of(new MaterialCount("minecraft:stone", 32)), "fixture")
                    .get(5, TimeUnit.SECONDS);
            var discovery = new PlacementsDiscovery(placements, files, ingest, changed::add, errors::add,
                    () -> {},
                    metadata -> {
                        acceptedIngests.incrementAndGet();
                        return ingest.ingest(metadata);
                    },
                    projectId -> {
                        acceptedRemovals.incrementAndGet();
                        return ingest.remove(projectId);
                    });
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            raw.writeBytes(("{\"placements\":[{\"id\":\"a\",\"hash\":\"hashA\","
                    + "\"display_name\":\"").getBytes(StandardCharsets.UTF_8));
            raw.write(0xC3);
            raw.write(0x28);
            raw.writeBytes("\",\"owner\":{\"name\":\"Owner\"}}]}"
                    .getBytes(StandardCharsets.UTF_8));
            Files.write(placements, raw.toByteArray());

            var error = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                    discovery::scan);

            assertEquals("Placements file is not valid UTF-8", error.getMessage());
            assertEquals(0, acceptedIngests.get());
            assertEquals(0, acceptedRemovals.get());
            assertTrue(changed.isEmpty());
            assertTrue(errors.isEmpty());
            var preserved = store.findProject("a").get(5, TimeUnit.SECONDS).orElseThrow();
            assertEquals("Original", preserved.name());
            assertEquals("hashA", preserved.hash());
        }
    }

    @Test
    void placementCountAbove4096ImportsOnlyBoundedPrefixWithoutDeletion() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Path fileA = Files.writeString(files.resolve("hashA.litematic"), "fixture A");
        SchematicMetadata existing = storedMetadata("durable", "Durable", fileA, "hashA");
        var errors = new CopyOnWriteArrayList<Throwable>();
        var ingested = new CopyOnWriteArrayList<String>();
        var removals = new CopyOnWriteArrayList<String>();
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store,
                     path -> List.of(new MaterialCount("minecraft:stone", 32)), executor)) {
            store.ingest(existing, List.of(new MaterialCount("minecraft:stone", 32)), "fixture")
                    .get(5, TimeUnit.SECONDS);
            var discovery = new PlacementsDiscovery(placements, files, ingest,
                    ignored -> {}, errors::add, () -> {},
                    metadata -> {
                        ingested.add(metadata.id());
                        return CompletableFuture.completedFuture(null);
                    },
                    projectId -> {
                        removals.add(projectId);
                        return CompletableFuture.completedFuture(null);
                    });
            String[] announcements = new String[4097];
            announcements[0] = entry("keep", "hashA");
            for (int index = 1; index < announcements.length; index++) {
                announcements[index] = entry("project-" + index, "hashA");
            }
            Files.writeString(placements, document(announcements));

            discovery.scan();

            assertTrue(removals.isEmpty(), "an over-limit document must not authorize deletion");
            assertEquals(4096, ingested.size());
            assertEquals("keep", ingested.getFirst());
            assertEquals(1, errors.size());
            assertTrue(store.findProject("durable").get(5, TimeUnit.SECONDS).isPresent());
        }
    }

    @Test
    void displayAndOwnerNamesAbove256AreInvalidWithoutBlockingValidEntries() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Path fileA = Files.writeString(files.resolve("hashA.litematic"), "fixture A");
        SchematicMetadata existing = storedMetadata("remove", "Durable", fileA, "hashA");
        var errors = new CopyOnWriteArrayList<Throwable>();
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store,
                     path -> List.of(new MaterialCount("minecraft:stone", 32)), executor)) {
            store.ingest(existing, List.of(new MaterialCount("minecraft:stone", 32)), "fixture")
                    .get(5, TimeUnit.SECONDS);
            var discovery = new PlacementsDiscovery(placements, files, ingest,
                    ignored -> {}, errors::add);
            Files.writeString(placements, document(
                    entry("valid-name", "hashA", "n".repeat(256)),
                    entry("valid-owner", "hashA", "Valid", "o".repeat(256)),
                    entry("bad-name", "hashA", "n".repeat(257)),
                    entry("bad-owner", "hashA", "Bad", "o".repeat(257))));

            discovery.scan();

            await(() -> store.findProject("valid-name").join().isPresent()
                    && store.findProject("valid-owner").join().isPresent());
            assertEquals(256, store.findProject("valid-name").join().orElseThrow().name().length());
            assertTrue(store.findProject("bad-name").join().isEmpty());
            assertTrue(store.findProject("bad-owner").join().isEmpty());
            assertTrue(store.findProject("remove").join().isPresent(),
                    "invalid names must make the document incomplete for deletion");
            assertEquals(2, errors.size());

            Files.writeString(placements, document(
                    entry("valid-name", "hashA", "n".repeat(256)),
                    entry("valid-owner", "hashA", "Valid", "o".repeat(256))));
            discovery.scan();
            await(() -> store.findProject("remove").join().isEmpty());
            assertEquals(2, errors.size());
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
    void restartReconcilesPersistedProjectsFromCompletePrimaryOrTemporaryDocument() throws Exception {
        for (boolean fallback : new boolean[]{false, true}) {
            String label = fallback ? "temporary fallback" : "primary document";
            Path scenario = Files.createDirectory(root.resolve(fallback ? "restart-new" : "restart-primary"));
            Path files = Files.createDirectory(scenario.resolve("syncmatics"));
            Path fileA = Files.writeString(files.resolve("hash-a.litematic"), "fixture A");
            Path fileB = Files.writeString(files.resolve("hash-b.litematic"), "fixture B");
            Path database = scenario.resolve("runtime.sqlite");
            seedProjects(database,
                    storedMetadata("a", "Test", fileA, "hash-a"),
                    storedMetadata("b", "Test", fileB, "hash-b"));

            Path placements = scenario.resolve("placements.json");
            Path actualFile = fallback ? placements.resolveSibling("placements.json.new") : placements;
            Files.writeString(actualFile, document(entry("b", "hash-b")));
            var changed = new CopyOnWriteArrayList<String>();
            var errors = new CopyOnWriteArrayList<Throwable>();
            AtomicInteger decodes = new AtomicInteger();
            try (var store = SqliteProjectStore.open(database);
                 var executor = Executors.newSingleThreadExecutor();
                 var ingest = new IngestService(store, path -> {
                     decodes.incrementAndGet();
                     return List.of(new MaterialCount("minecraft:stone", 64));
                 }, executor)) {
                var discovery = new PlacementsDiscovery(placements, files, ingest, changed::add, errors::add);
                var storedA = store.findProject("a").get().orElseThrow();
                discovery.scan();
                assertFalse(ingest.isMaterialSnapshotCurrent(storedA),
                        label + ": omitted A must stop serving before its deletion completes");
                await(() -> changed.size() == 1);
                assertTrue(store.findProject("a").get().isEmpty(), label);
                assertTrue(store.findProject("b").get().isPresent(), label);
                assertEquals(List.of("a"), changed, label);
                assertEquals(0, decodes.get(), label + ": unchanged B must use its durable metadata");

                // Reconciliation is only the first-scan baseline; ordinary later deletion
                // must keep working for both the primary and recovery document paths.
                Files.writeString(actualFile, document());
                discovery.scan();
                await(() -> changed.size() == 2);
                assertTrue(store.findProject("b").get().isEmpty(), label);
                assertEquals(List.of("a", "b"), changed, label);
                assertTrue(errors.isEmpty(), label);
            }
        }
    }

    @Test
    void restartUnsafeOrMissingDocumentsPreserveEveryPersistedProject() throws Exception {
        record UnsafeDocument(String name, String contents, boolean malformed) {}
        List<UnsafeDocument> documents = List.of(
                new UnsafeDocument("missing", null, false),
                new UnsafeDocument("bad-json", "not valid json", true),
                new UnsafeDocument("bad-entry",
                        document(entry("b", "hash-b"), "{\"id\":\"broken\"}"), false),
                new UnsafeDocument("duplicate-id",
                        document(entry("b", "hash-b"), entry("b", "hash-b")), false),
                new UnsafeDocument("ambiguous-file", document(entry("b", "ambiguous")), false));

        for (boolean fallback : new boolean[]{false, true}) {
            for (UnsafeDocument document : documents) {
                String label = (fallback ? "temporary " : "primary ") + document.name();
                Path scenario = Files.createDirectory(root.resolve(label.replace(' ', '-')));
                Path files = Files.createDirectory(scenario.resolve("syncmatics"));
                Path fileA = Files.writeString(files.resolve("hash-a.litematic"), "fixture A");
                Path fileB = Files.writeString(files.resolve("hash-b.litematic"), "fixture B");
                Files.writeString(files.resolve("ambiguous-a.litematic"), "first fixture");
                Files.writeString(files.resolve("ambiguous-b.litematic"), "second fixture");
                Path database = scenario.resolve("runtime.sqlite");
                seedProjects(database,
                        storedMetadata("a", "Test", fileA, "hash-a"),
                        storedMetadata("b", "Test", fileB, "hash-b"));

                Path placements = scenario.resolve("placements.json");
                Path actualFile = fallback ? placements.resolveSibling("placements.json.new") : placements;
                if (document.contents() != null) Files.writeString(actualFile, document.contents());
                try (var store = SqliteProjectStore.open(database);
                     var executor = Executors.newSingleThreadExecutor();
                     var ingest = new IngestService(store,
                             path -> List.of(new MaterialCount("minecraft:stone", 64)), executor)) {
                    var discovery = new PlacementsDiscovery(placements, files, ingest,
                            ignored -> {}, ignored -> {});
                    if (document.malformed()) {
                        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                                discovery::scan, label);
                    } else {
                        discovery.scan();
                    }

                    // This real writer-queue read settles any removal incorrectly scheduled
                    // by scan, rather than asserting before an asynchronous delete can run.
                    var persisted = store.listProjects().get(5, TimeUnit.SECONDS);
                    assertEquals(List.of("a", "b"), persisted.stream().map(project -> project.id()).toList(),
                            label + " must not authorize deletion");
                }
            }
        }
    }

    @Test
    void restartRenameAndSameHashUploadRemainIndependent() throws Exception {
        Path files = Files.createDirectory(root.resolve("restart-rename-files"));
        Path shared = Files.writeString(files.resolve("shared.litematic"), "shared fixture");
        Path database = root.resolve("restart-rename.sqlite");
        seedProjects(database, storedMetadata("existing", "Before", shared, "shared"));
        Files.writeString(root.resolve("placements.json"),
                document(entry("existing", "shared", "After"), entry("uploaded", "shared")));

        var changed = new CopyOnWriteArrayList<String>();
        var errors = new CopyOnWriteArrayList<Throwable>();
        AtomicInteger decodes = new AtomicInteger();
        try (var store = SqliteProjectStore.open(database);
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store, path -> {
                 decodes.incrementAndGet();
                 return List.of(new MaterialCount("minecraft:stone", 64));
             }, executor)) {
            var discovery = new PlacementsDiscovery(root.resolve("placements.json"), files, ingest,
                    changed::add, errors::add);
            discovery.scan();
            await(() -> changed.size() == 2 && store.listProjects().join().size() == 2);

            var existing = store.findProject("existing").get().orElseThrow();
            var uploaded = store.findProject("uploaded").get().orElseThrow();
            assertEquals("After", existing.name());
            assertEquals("shared", existing.hash());
            assertEquals(32, existing.materials().get(0).required(),
                    "a metadata rename must not erase or reinterpret existing materials");
            assertEquals("shared", uploaded.hash());
            assertEquals(64, uploaded.materials().get(0).required());
            assertEquals(1, decodes.get(), "only the genuinely new project needs decoding");
            assertTrue(errors.isEmpty());

            discovery.scan();
            assertEquals(2, changed.size());
            assertEquals(1, decodes.get());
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
            drainExecutor(executor);
            int changedAfterRecovery = changed.size();
            discovery.scan();
            drainExecutor(executor);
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

    @Test
    void successfulProjectDoesNotReportRecoveryWhileAnotherRetryKeepsFailing() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Files.writeString(files.resolve("hashA.litematic"), "fixture A");
        Files.writeString(files.resolve("hashA2.litematic"), "fixture A2");
        Files.writeString(files.resolve("hashB.litematic"), "fixture B");
        Files.writeString(placements, document(entry("a", "hashA"), entry("b", "hashB")));

        var errors = new CopyOnWriteArrayList<Throwable>();
        var failB = new java.util.concurrent.atomic.AtomicBoolean(true);
        AtomicInteger recoveries = new AtomicInteger();
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store, path -> {
                 if (path.getFileName().toString().startsWith("hashB") && failB.get()) {
                     throw new java.io.IOException("fixture B is broken");
                 }
                 return List.of(new MaterialCount("minecraft:stone", 32));
             }, executor)) {
            var discovery = new PlacementsDiscovery(placements, files, ingest, ignored -> {}, errors::add,
                    recoveries::incrementAndGet);

            discovery.scan();
            await(() -> errors.size() == 1 && store.findProject("a").join().isPresent());
            assertEquals(0, recoveries.get());

            Files.writeString(placements, document(entry("a", "hashA2"), entry("b", "hashB")));
            discovery.scan();
            await(() -> errors.size() == 2 && store.findProject("a").join()
                    .map(project -> "hashA2".equals(project.hash())).orElse(false));
            assertEquals(0, recoveries.get(),
                    "A's success must not re-arm failure logging while B still needs a retry");

            failB.set(false);
            discovery.scan();
            await(() -> store.findProject("b").join().isPresent() && recoveries.get() == 1);
        }
    }

    @Test
    void failedFirstIngestCanBeRevokedByALaterCompleteDocument() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Files.writeString(files.resolve("broken.litematic"), "broken fixture");
        Files.writeString(placements, document(entry("broken", "broken")));
        var errors = new CopyOnWriteArrayList<Throwable>();
        AtomicInteger recoveries = new AtomicInteger();
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store, path -> {
                 throw new java.io.IOException("injected first-ingest failure");
             }, executor)) {
            var discovery = new PlacementsDiscovery(placements, files, ingest, ignored -> {}, errors::add,
                    recoveries::incrementAndGet);
            discovery.scan();
            await(() -> errors.size() == 1);
            assertTrue(store.findProject("broken").join().isEmpty());
            assertEquals(0, recoveries.get());

            Files.writeString(placements, document());
            discovery.scan();

            await(() -> recoveries.get() > 0);
            assertTrue(store.findProject("broken").join().isEmpty());
            assertEquals(1, errors.size(),
                    "revoking a failed first ingest must not retry or report a phantom deletion failure");
        }
    }

    @Test
    void staleIngestSuccessCannotCompleteSameMetadataReplacementOrHideItsFailure() throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Files.writeString(files.resolve("hashA.litematic"), "fixture A");
        var changed = new CopyOnWriteArrayList<String>();
        var errors = new CopyOnWriteArrayList<Throwable>();
        var ingests = new CopyOnWriteArrayList<CompletableFuture<Void>>();
        var removals = new CopyOnWriteArrayList<CompletableFuture<Void>>();
        AtomicInteger recoveries = new AtomicInteger();
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store,
                     path -> List.of(new MaterialCount("minecraft:stone", 32)), executor)) {
            var discovery = new PlacementsDiscovery(placements, files, ingest, changed::add, errors::add,
                    recoveries::incrementAndGet,
                    metadata -> {
                        assertEquals("a", metadata.id());
                        assertEquals("hashA", metadata.hash());
                        CompletableFuture<Void> operation = new CompletableFuture<>();
                        ingests.add(operation);
                        return operation;
                    },
                    projectId -> {
                        assertEquals("a", projectId);
                        CompletableFuture<Void> operation = new CompletableFuture<>();
                        removals.add(operation);
                        return operation;
                    });

            Files.writeString(placements, document(entry("a", "hashA")));
            discovery.scan();
            assertEquals(1, ingests.size());

            // R1 revokes I1, then I2 announces exactly the same metadata. Their equal values
            // must not allow I1's completion to claim I2's operation slot.
            Files.writeString(placements, document());
            discovery.scan();
            assertEquals(1, removals.size());
            Files.writeString(placements, document(entry("a", "hashA")));
            discovery.scan();
            assertEquals(2, ingests.size());

            ingests.get(0).complete(null);
            assertTrue(changed.isEmpty(), "stale I1 must not announce I2 as committed");
            assertEquals(0, recoveries.get(), "stale I1 must not recover while I2 is in flight");
            assertTrue(errors.isEmpty());

            var secondFailure = new java.io.IOException("I2 failure");
            ingests.get(1).completeExceptionally(secondFailure);
            assertEquals(List.of("a"), changed);
            assertEquals(List.of(secondFailure), errors);
            assertEquals(0, recoveries.get());

            discovery.scan();
            assertEquals(3, ingests.size(), "I2's failure must remain visible and schedule a retry");
            assertEquals(0, recoveries.get());
            ingests.get(2).complete(null);
            assertEquals(List.of("a", "a"), changed);
            assertEquals(1, recoveries.get());
            assertEquals(List.of(secondFailure), errors);
        }
    }

    @Test
    void staleRemovalSuccessCannotCompleteLaterRemovalGeneration() throws Exception {
        runRemovalGenerationScenario(false);
    }

    @Test
    void staleRemovalFailureCannotConsumeFailedLaterRemovalRetryOrRecovery() throws Exception {
        runRemovalGenerationScenario(true);
    }

    private void runRemovalGenerationScenario(boolean failureScenario) throws Exception {
        Path placements = root.resolve("placements.json");
        Path files = Files.createDirectory(root.resolve("syncmatics"));
        Path fileA = Files.writeString(files.resolve("hashA.litematic"), "fixture A");
        SchematicMetadata existing = storedMetadata("a", "Test", fileA, "hashA");
        var changed = new CopyOnWriteArrayList<String>();
        var errors = new CopyOnWriteArrayList<Throwable>();
        var removals = new CopyOnWriteArrayList<CompletableFuture<Void>>();
        AtomicInteger recoveries = new AtomicInteger();
        try (var store = SqliteProjectStore.open(root.resolve("new.sqlite"));
             var executor = Executors.newSingleThreadExecutor();
             var ingest = new IngestService(store,
                     path -> List.of(new MaterialCount("minecraft:stone", 32)), executor)) {
            store.ingest(existing, List.of(new MaterialCount("minecraft:stone", 32)), "fixture")
                    .get(5, TimeUnit.SECONDS);
            var discovery = new PlacementsDiscovery(placements, files, ingest, changed::add, errors::add,
                    recoveries::incrementAndGet, projectId -> {
                        assertEquals("a", projectId);
                        CompletableFuture<Void> removal = new CompletableFuture<>();
                        removals.add(removal);
                        return removal;
                    });

            // R1 remains in flight while I2 reappears and commits, then R2 removes it again.
            Files.writeString(placements, document());
            discovery.scan();
            assertEquals(1, removals.size());
            assertEquals(0, recoveries.get());

            Files.writeString(placements, document(entry("a", "hashA")));
            discovery.scan();
            await(() -> changed.size() == 1 && recoveries.get() == 1);
            assertEquals(1, removals.size());

            Files.writeString(placements, document());
            discovery.scan();
            assertEquals(2, removals.size());
            int changedBeforeStaleCompletion = changed.size();
            int recoveriesBeforeStaleCompletion = recoveries.get();

            // R1 is stale now. Neither its success nor its failure may consume R2's state.
            if (failureScenario) {
                removals.get(0).completeExceptionally(new java.io.IOException("stale R1 failure"));
            } else {
                removals.get(0).complete(null);
            }
            assertEquals(changedBeforeStaleCompletion, changed.size(),
                    "stale R1 must not announce completion of R2");
            assertEquals(recoveriesBeforeStaleCompletion, recoveries.get(),
                    "stale R1 must not re-arm logging while R2 is in flight");
            assertTrue(errors.isEmpty(), "stale R1 must not report a failure owned by R2");

            if (!failureScenario) {
                removals.get(1).complete(null);
                assertEquals(changedBeforeStaleCompletion + 1, changed.size());
                assertEquals(recoveriesBeforeStaleCompletion + 1, recoveries.get());
                assertTrue(errors.isEmpty());
                return;
            }

            var secondFailure = new java.io.IOException("R2 failure");
            removals.get(1).completeExceptionally(secondFailure);
            assertEquals(changedBeforeStaleCompletion + 1, changed.size());
            assertEquals(recoveriesBeforeStaleCompletion, recoveries.get(),
                    "a failed R2 must keep the failure channel active");
            assertEquals(List.of(secondFailure), errors);

            // failedRemovals is the only remaining intent after R2 fails: the next complete
            // scan must schedule R3 rather than letting the stale R1 callback erase it.
            discovery.scan();
            assertEquals(3, removals.size(), "failed R2 must be retried by the next complete scan");
            assertEquals(recoveriesBeforeStaleCompletion, recoveries.get());
            removals.get(2).complete(null);
            assertEquals(changedBeforeStaleCompletion + 2, changed.size());
            assertEquals(recoveriesBeforeStaleCompletion + 1, recoveries.get());
            assertEquals(List.of(secondFailure), errors);
        }
    }

    private static void await(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) throw new AssertionError("Discovery did not settle");
            Thread.sleep(5);
        }
    }

    /** Runs the single-thread ingest barrier so queued callbacks cannot leak past an absence assertion. */
    private static void drainExecutor(ExecutorService executor) throws Exception {
        executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    private static void seedProjects(Path database, SchematicMetadata... projects) throws Exception {
        try (var store = SqliteProjectStore.open(database)) {
            for (SchematicMetadata project : projects) {
                store.ingest(project, List.of(new MaterialCount("minecraft:stone", 32)))
                        .get(5, TimeUnit.SECONDS);
            }
        }
    }

    private static SchematicMetadata storedMetadata(String id, String name, Path file, String hash)
            throws Exception {
        return new SchematicMetadata(id, name, file.toRealPath(), hash, new PlayerIdentity(null, "Owner"));
    }

    private static String entry(String id, String hash) {
        return entry(id, hash, "Test");
    }

    private static String entry(String id, String hash, String name) {
        return entry(id, hash, name, "Owner");
    }

    private static String entry(String id, String hash, String name, String ownerName) {
        return "{\"id\":\"" + id + "\",\"hash\":\"" + hash + "\",\"display_name\":\"" + name
                + "\",\"owner\":{\"name\":\"" + ownerName + "\"}}";
    }

    private static String document(String... entries) {
        return "{\"placements\":[" + String.join(",", entries) + "]}";
    }

    private static String documentWithPadding(String entries, int byteSize) {
        String prefix = "{\"placements\":[" + entries + "],\"padding\":\"";
        String suffix = "\"}";
        int paddingBytes = byteSize - prefix.getBytes(StandardCharsets.UTF_8).length
                - suffix.getBytes(StandardCharsets.UTF_8).length;
        return prefix + "a".repeat(paddingBytes) + suffix;
    }
}
