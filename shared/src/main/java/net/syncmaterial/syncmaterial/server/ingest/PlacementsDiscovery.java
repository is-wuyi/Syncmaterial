package net.syncmaterial.syncmaterial.server.ingest;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;

public final class PlacementsDiscovery {
    private static final int MAX_PLACEMENTS_BYTES = 8 * 1024 * 1024;
    private static final int MAX_PLACEMENTS_ENTRIES = 4096;
    private static final int MAX_PLACEMENT_NAME_LENGTH = 256;
    private final Path placementsFile;
    private final Path schematicsRoot;
    private final Supplier<CompletableFuture<List<SchematicMetadata>>> persistedProjects;
    private final Function<SchematicMetadata, CompletableFuture<Void>> ingestOperation;
    private final Function<String, CompletableFuture<Void>> removalOperation;
    private final Consumer<String> onChanged;
    private final Consumer<Throwable> onFailure;
    private final Runnable onRecovered;
    private final Map<String, SchematicMetadata> committed = new HashMap<>();
    private final Map<String, IngestOperation> scheduled = new HashMap<>();
    /** The value's identity, not the reused project ID, owns one in-flight removal completion. */
    private final Map<String, RemovalOperation> deleting = new HashMap<>();
    private final Set<String> retry = new HashSet<>();
    private final Set<String> failedRemovals = new HashSet<>();
    private final Set<String> invalidEntries = new HashSet<>();
    private boolean initialized;

    public PlacementsDiscovery(Path placementsFile, Path schematicsRoot, IngestService ingest,
                               Consumer<String> onChanged, Consumer<Throwable> onFailure) {
        this(placementsFile, schematicsRoot, ingest, onChanged, onFailure, () -> {});
    }

    public PlacementsDiscovery(Path placementsFile, Path schematicsRoot, IngestService ingest,
                               Consumer<String> onChanged, Consumer<Throwable> onFailure,
                               Runnable onRecovered) {
        this(placementsFile, schematicsRoot, ingest, onChanged, onFailure, onRecovered,
                ingest::listPersistedProjects);
    }

    /** Package-private fault-injection seam; production always reads through IngestService. */
    PlacementsDiscovery(Path placementsFile, Path schematicsRoot, IngestService ingest,
            Consumer<String> onChanged, Consumer<Throwable> onFailure,
            Supplier<CompletableFuture<List<SchematicMetadata>>> persistedProjects) {
        this(placementsFile, schematicsRoot, ingest, onChanged, onFailure, () -> {}, persistedProjects);
    }

    /** Package-private removal fault-injection seam; production always writes through IngestService. */
    PlacementsDiscovery(Path placementsFile, Path schematicsRoot, IngestService ingest,
            Consumer<String> onChanged, Consumer<Throwable> onFailure, Runnable onRecovered,
            Function<String, CompletableFuture<Void>> removalOperation) {
        this(placementsFile, schematicsRoot, ingest, onChanged, onFailure, onRecovered,
                ingest::listPersistedProjects, ingest::ingest, removalOperation);
    }

    /** Package-private operation fault-injection seam; production always writes through IngestService. */
    PlacementsDiscovery(Path placementsFile, Path schematicsRoot, IngestService ingest,
            Consumer<String> onChanged, Consumer<Throwable> onFailure, Runnable onRecovered,
            Function<SchematicMetadata, CompletableFuture<Void>> ingestOperation,
            Function<String, CompletableFuture<Void>> removalOperation) {
        this(placementsFile, schematicsRoot, ingest, onChanged, onFailure, onRecovered,
                ingest::listPersistedProjects, ingestOperation, removalOperation);
    }

    private PlacementsDiscovery(Path placementsFile, Path schematicsRoot, IngestService ingest,
            Consumer<String> onChanged, Consumer<Throwable> onFailure, Runnable onRecovered,
            Supplier<CompletableFuture<List<SchematicMetadata>>> persistedProjects) {
        this(placementsFile, schematicsRoot, ingest, onChanged, onFailure, onRecovered,
                persistedProjects, ingest::ingest, ingest::remove);
    }

    private PlacementsDiscovery(Path placementsFile, Path schematicsRoot, IngestService ingest,
            Consumer<String> onChanged, Consumer<Throwable> onFailure, Runnable onRecovered,
            Supplier<CompletableFuture<List<SchematicMetadata>>> persistedProjects,
            Function<SchematicMetadata, CompletableFuture<Void>> ingestOperation,
            Function<String, CompletableFuture<Void>> removalOperation) {
        this.placementsFile = placementsFile;
        this.schematicsRoot = schematicsRoot;
        this.persistedProjects = persistedProjects;
        this.ingestOperation = ingestOperation;
        this.removalOperation = removalOperation;
        this.onChanged = onChanged;
        this.onFailure = onFailure;
        this.onRecovered = onRecovered;
    }

    public synchronized void scan() throws IOException {
        initializeCommitted();
        Path actualFile = Files.isRegularFile(placementsFile) ? placementsFile
                : placementsFile.resolveSibling(placementsFile.getFileName() + ".new");
        if (!Files.isRegularFile(actualFile)) return;
        PlacementDocument document = readPlacements(actualFile);
        Map<String, SchematicMetadata> desired = document.entries();
        for (var metadata : desired.values()) {
            // A failed removal already invalidated IngestService's freshness marker. Its
            // cancellation requires one accepted ingest even when committed metadata matches.
            boolean recoveringFailedRemoval = failedRemovals.remove(metadata.id());
            IngestOperation scheduledOperation = scheduled.get(metadata.id());
            boolean scheduledAlready = scheduledOperation != null
                    && metadata.equals(scheduledOperation.metadata);
            boolean committedAlready = metadata.equals(committed.get(metadata.id()));
            if (!deleting.containsKey(metadata.id())
                    && (scheduledAlready || (committedAlready && !recoveringFailedRemoval
                            && !retry.contains(metadata.id())))) continue;
            deleting.remove(metadata.id());
            IngestOperation operation = new IngestOperation(metadata);
            scheduled.put(metadata.id(), operation);
            CompletableFuture<Void> future = ingestOperation.apply(metadata);
            future.whenComplete((ignored, error) -> completed(operation, error));
        }
        if (document.complete()) {
            // A partially invalid document can add/update valid entries, but must never
            // turn an omitted or malformed entry into a deletion of durable project data.
            Set<String> removed = new HashSet<>(committed.keySet());
            removed.addAll(scheduled.keySet());
            // A failed first ingest has no committed row, but its retry intent still
            // exists. A later complete document can revoke it just like any other removal.
            removed.addAll(retry);
            // A removal that failed before commit still needs another attempt even when
            // its failed first ingest never produced a committed row or retry marker.
            removed.addAll(failedRemovals);
            removed.removeAll(desired.keySet());
            for (String projectId : removed) {
                retry.remove(projectId);
                if (deleting.containsKey(projectId)) continue;
                RemovalOperation operation = new RemovalOperation();
                deleting.put(projectId, operation);
                scheduled.remove(projectId);
                removalOperation.apply(projectId).whenComplete((ignored, error) ->
                        completedRemoval(projectId, operation, error));
            }
        }
        recoverIfQuiet();
    }

    private void initializeCommitted() throws IOException {
        if (initialized) return;
        List<SchematicMetadata> persisted;
        try {
            // Finish the durable read before this scan can schedule any write. A failed
            // read leaves initialization incomplete and therefore cannot authorize deletion.
            persisted = persistedProjects.get().get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while loading persisted placements", error);
        } catch (ExecutionException error) {
            throw new IOException("Failed to load persisted placements", error.getCause());
        }
        for (SchematicMetadata metadata : persisted) {
            // Merge defensively instead of replacing live discovery state. In particular,
            // never erase retry/delete bookkeeping as part of cold-start reconciliation.
            committed.putIfAbsent(metadata.id(), metadata);
        }
        initialized = true;
    }

    private synchronized void completed(IngestOperation operation, Throwable error) {
        SchematicMetadata metadata = operation.metadata;
        // Equal metadata can describe different ingest generations separated by a removal.
        // Only the operation still occupying the slot may commit, fail, retry, or recover.
        if (scheduled.get(metadata.id()) != operation) return;
        scheduled.remove(metadata.id());
        if (error != null) {
            // A same-hash re-ingest can fail after a pending delete already removed the
            // project. Keep a retry marker so the next scan does not mistake the stale
            // committed metadata for a live database row.
            retry.add(metadata.id());
            // The ingest service already accepted this latest announcement, so the
            // preserved rows are stale even though parsing failed. Notify subscribers
            // so the freshness guard rejects them instead of waiting for an unrelated
            // inventory tick; this is a re-read request, not a success announcement.
            onChanged.accept(metadata.id());
            onFailure.accept(error);
            return;
        }
        retry.remove(metadata.id());
        failedRemovals.remove(metadata.id());
        committed.put(metadata.id(), metadata);
        onChanged.accept(metadata.id());
        recoverIfQuiet();
    }

    private synchronized void completedRemoval(String projectId, RemovalOperation operation,
                                               Throwable error) {
        // I2 invalidates R1 and R2 installs a new token for the same project ID. A late R1
        // callback must not consume R2, erase its retry marker, or report recovery early.
        if (deleting.get(projectId) != operation) return;
        deleting.remove(projectId);
        if (error != null) {
            // The removal intent was accepted by the ingest service even though the row
            // survived. Subscribers must re-read the snapshot so the freshness guard can
            // report it as expired.
            failedRemovals.add(projectId);
            onChanged.accept(projectId);
            onFailure.accept(error);
        } else {
            committed.remove(projectId);
            failedRemovals.remove(projectId);
            onChanged.accept(projectId);
            recoverIfQuiet();
        }
    }

    /** A success in one project must not re-arm logging while another failure is still active. */
    private void recoverIfQuiet() {
        if (retry.isEmpty() && failedRemovals.isEmpty() && invalidEntries.isEmpty()
                && scheduled.isEmpty() && deleting.isEmpty()) {
            onRecovered.run();
        }
    }

    private PlacementDocument readPlacements(Path actualFile) throws IOException {
        Map<String, SchematicMetadata> result = new LinkedHashMap<>();
        Set<String> identities = new HashSet<>();
        Set<String> invalid = new HashSet<>();
        try {
            var root = JsonParser.parseString(readPlacementsSnapshot(actualFile)).getAsJsonObject();
            var entries = root.getAsJsonArray("placements");
            if (entries == null) throw new IOException("Placements array is missing");
            if (entries.size() > MAX_PLACEMENTS_ENTRIES) {
                String key = "entry count";
                invalid.add(key);
                if (invalidEntries.add(key)) {
                    onFailure.accept(new IOException("Placements entry count exceeds 4096"));
                }
            }
            SchematicIndex index = schematicIndex();
            int acceptedEntries = Math.min(entries.size(), MAX_PLACEMENTS_ENTRIES);
            for (int indexInDocument = 0; indexInDocument < acceptedEntries; indexInDocument++) {
                try {
                    var entry = entries.get(indexInDocument).getAsJsonObject();
                    String id = entry.get("id").getAsString();
                    if (!identities.add(id)) {
                        // Reject a duplicate even when the later row's other metadata is malformed.
                        // Otherwise dropping the later row could authorize omission-based deletion.
                        result.remove(id);
                        throw new IOException("Duplicate placement id: " + id);
                    }
                    result.put(id, readPlacement(entry, index));
                } catch (IOException | RuntimeException error) {
                    invalid.add("entry " + indexInDocument);
                    reportEntryFailure(indexInDocument, error);
                }
            }
        } catch (RuntimeException error) {
            throw new IOException("Invalid placements document", error);
        }
        invalidEntries.retainAll(invalid);
        return new PlacementDocument(result, invalid.isEmpty());
    }

    private static String readPlacementsSnapshot(Path actualFile) throws IOException {
        try (var input = Files.newInputStream(actualFile)) {
            // The size decision and the parsed bytes come from one opened file description.
            // The extra byte distinguishes an exact-limit document from an oversized one.
            byte[] snapshot = input.readNBytes(MAX_PLACEMENTS_BYTES + 1);
            if (snapshot.length > MAX_PLACEMENTS_BYTES) {
                throw new IOException("Placements file exceeds its size limit");
            }
            try {
                return StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(snapshot)).toString();
            } catch (CharacterCodingException error) {
                throw new IOException("Placements file is not valid UTF-8", error);
            }
        }
    }

    private SchematicMetadata readPlacement(com.google.gson.JsonElement element, SchematicIndex index) throws IOException {
        var entry = element.getAsJsonObject();
        String id = entry.get("id").getAsString();
        String hash = entry.get("hash").getAsString();
        if (id.isBlank() || id.length() > 100 || hash.isBlank() || hash.length() > 100
                || hash.contains("/") || hash.contains("\\")) {
            throw new IOException("Invalid placement identity");
        }
        String name = entry.has("display_name") ? entry.get("display_name").getAsString() : id;
        String ownerName = "unknown";
        if (entry.has("owner") && entry.get("owner").isJsonObject()) {
            var owner = entry.getAsJsonObject("owner");
            if (owner.has("name")) ownerName = owner.get("name").getAsString();
        }
        if (name.length() > MAX_PLACEMENT_NAME_LENGTH
                || ownerName.length() > MAX_PLACEMENT_NAME_LENGTH) {
            throw new IOException("Placement display or owner name exceeds 256 characters");
        }
        Path file = findFile(hash, index);
        if (file == null) {
            // A placement can be announced before the uploaded file is available.
            file = schematicsRoot.resolve(hash + ".litematic");
        }
        return new SchematicMetadata(id, name, file, hash, new PlayerIdentity(null, ownerName));
    }

    private void reportEntryFailure(int index, Exception error) {
        String key = "entry " + index;
        if (!invalidEntries.add(key)) return;
        onFailure.accept(new IOException("Invalid placement at " + key, error));
    }

    private SchematicIndex schematicIndex() throws IOException {
        if (!Files.isDirectory(schematicsRoot)) return null;
        Path realRoot = schematicsRoot.toRealPath();
        try (var files = Files.list(schematicsRoot)) {
            List<Path> regular = files.filter(Files::isRegularFile).sorted().toList();
            return new SchematicIndex(realRoot, regular);
        }
    }

    private Path findFile(String hash, SchematicIndex index) throws IOException {
        if (index == null) return null;
        List<Path> matches = index.files().stream()
                .filter(path -> {
                    Path name = path.getFileName();
                    return name != null && name.toString().startsWith(hash)
                            && name.toString().endsWith(".litematic");
                })
                .toList();
        if (matches.isEmpty()) return null;
        Path exact = schematicsRoot.resolve(hash + ".litematic");
        Path chosen = matches.contains(exact) ? exact : matches.size() == 1 ? matches.get(0) : null;
        if (chosen == null) throw new IOException("Ambiguous schematic files for hash: " + hash);
        Path realFile = chosen.toRealPath();
        if (!realFile.startsWith(index.realRoot())) throw new IOException("Schematic file is outside its root");
        return realFile;
    }

    private record PlacementDocument(Map<String, SchematicMetadata> entries, boolean complete) {}

    private record SchematicIndex(Path realRoot, List<Path> files) {}

    /** Identity-only generation token owning one ingest and its immutable announcement. */
    private static final class IngestOperation {
        private final SchematicMetadata metadata;

        private IngestOperation(SchematicMetadata metadata) {
            this.metadata = metadata;
        }
    }

    /** Identity-only generation token; a new instance is created for every accepted removal. */
    private static final class RemovalOperation {}
}
