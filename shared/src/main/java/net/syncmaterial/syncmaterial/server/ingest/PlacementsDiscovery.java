package net.syncmaterial.syncmaterial.server.ingest;

import com.google.gson.JsonParser;
import java.io.IOException;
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
import java.util.function.Supplier;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;

public final class PlacementsDiscovery {
    private static final long MAX_PLACEMENTS_BYTES = 8L * 1024 * 1024;
    private final Path placementsFile;
    private final Path schematicsRoot;
    private final IngestService ingest;
    private final Supplier<CompletableFuture<List<SchematicMetadata>>> persistedProjects;
    private final Consumer<String> onChanged;
    private final Consumer<Throwable> onFailure;
    private final Runnable onRecovered;
    private final Map<String, SchematicMetadata> committed = new HashMap<>();
    private final Map<String, SchematicMetadata> scheduled = new HashMap<>();
    private final Set<String> deleting = new HashSet<>();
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

    private PlacementsDiscovery(Path placementsFile, Path schematicsRoot, IngestService ingest,
            Consumer<String> onChanged, Consumer<Throwable> onFailure, Runnable onRecovered,
            Supplier<CompletableFuture<List<SchematicMetadata>>> persistedProjects) {
        this.placementsFile = placementsFile;
        this.schematicsRoot = schematicsRoot;
        this.ingest = ingest;
        this.persistedProjects = persistedProjects;
        this.onChanged = onChanged;
        this.onFailure = onFailure;
        this.onRecovered = onRecovered;
    }

    public synchronized void scan() throws IOException {
        initializeCommitted();
        Path actualFile = Files.isRegularFile(placementsFile) ? placementsFile
                : placementsFile.resolveSibling(placementsFile.getFileName() + ".new");
        if (!Files.isRegularFile(actualFile)) return;
        if (Files.size(actualFile) > MAX_PLACEMENTS_BYTES) {
            throw new IOException("Placements file exceeds its size limit");
        }
        PlacementDocument document = readPlacements(actualFile);
        Map<String, SchematicMetadata> desired = document.entries();
        for (var metadata : desired.values()) {
            // A reappearing placement cancels the failed removal intent even when its
            // committed metadata already matches and no new ingest callback is necessary.
            failedRemovals.remove(metadata.id());
            boolean scheduledAlready = metadata.equals(scheduled.get(metadata.id()));
            boolean committedAlready = metadata.equals(committed.get(metadata.id()));
            if (!deleting.contains(metadata.id())
                    && (scheduledAlready || (committedAlready && !retry.contains(metadata.id())))) continue;
            deleting.remove(metadata.id());
            scheduled.put(metadata.id(), metadata);
            CompletableFuture<Void> operation = ingest.ingest(metadata);
            operation.whenComplete((ignored, error) -> completed(metadata, error));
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
                if (!deleting.add(projectId)) continue;
                scheduled.remove(projectId);
                ingest.remove(projectId).whenComplete((ignored, error) -> {
                    synchronized (this) {
                        if (!deleting.remove(projectId)) return;
                        if (error != null) {
                            // The removal intent was accepted by the ingest service even
                            // though the row survived. Subscribers must re-read the
                            // snapshot so the freshness guard can report it as expired.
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
                });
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

    private synchronized void completed(SchematicMetadata metadata, Throwable error) {
        if (!metadata.equals(scheduled.get(metadata.id()))) return;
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
            var root = JsonParser.parseString(Files.readString(actualFile)).getAsJsonObject();
            var entries = root.getAsJsonArray("placements");
            if (entries == null) throw new IOException("Placements array is missing");
            SchematicIndex index = schematicIndex();
            for (int indexInDocument = 0; indexInDocument < entries.size(); indexInDocument++) {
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
}
