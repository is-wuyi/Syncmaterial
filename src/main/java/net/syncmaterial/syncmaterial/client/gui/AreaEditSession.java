package net.syncmaterial.syncmaterial.client.gui;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import javax.annotation.Nullable;

import net.syncmaterial.syncmaterial.selection.AreaSelection;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;

/**
 * Edit state owned by the parent area editor and shared with its sub-region screens.
 * The value does not retain the AreaSelection key, so abandoned screens can be GC'd.
 */
final class AreaEditSession {
    private static final Map<AreaSelection, Registration> REGISTRY = new WeakHashMap<>();

    private record Registration(String schematicId, AreaEditSession session) { }
    private enum PendingState { INFLIGHT, FAILED, TIMEOUT }

    private static final class PendingTarget {
        private final long version;
        private final ProjectViewEditorSupport.EditFence fence;
        private PendingState state = PendingState.INFLIGHT;
        private long terminalSequence;

        private PendingTarget(long version, ProjectViewEditorSupport.EditFence fence) {
            this.version = version;
            this.fence = fence;
        }
    }

    private final EditorSaveTracker tracker;
    private final Map<Integer, PendingTarget> pendingTargets = new HashMap<>();
    private long completionSequence;
    private volatile boolean closed;

    private AreaEditSession(EditorSaveTracker tracker) {
        this.tracker = tracker;
    }

    /** Attach the parent, adopting an already registered session for the same working copy. */
    static synchronized AreaEditSession parent(AreaSelection selection, @Nullable String schematicId,
            EditorSaveTracker tracker) {
        Registration existing = REGISTRY.get(selection);
        if (existing != null && Objects.equals(existing.schematicId(), schematicId)
                && !existing.session().isClosed()) {
            return existing.session();
        }
        AreaEditSession created = new AreaEditSession(tracker);
        REGISTRY.put(selection, new Registration(schematicId, created));
        return created;
    }

    /** Resolve the parent's session without creating a second tracker for a child screen. */
    @Nullable
    static synchronized AreaEditSession shared(AreaSelection selection, @Nullable String schematicId) {
        Registration existing = REGISTRY.get(selection);
        if (existing == null || !Objects.equals(existing.schematicId(), schematicId)
                || existing.session().isClosed()) {
            return null;
        }
        return existing.session();
    }

    EditorSaveTracker tracker() {
        return this.tracker;
    }

    private boolean isClosed() {
        return this.closed;
    }

    /** Register one target at the same version used by its debounced or immediate payload. */
    synchronized long edit(int areaId, ProjectViewEditorSupport.EditFence fence) {
        long version = this.tracker.edit();
        if (ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS)) {
            registerPending(areaId, version, fence);
        }
        return version;
    }

    /** Also used by the legacy intent-protection fixture to register an existing version. */
    synchronized void registerPending(int areaId, long version,
            ProjectViewEditorSupport.EditFence fence) {
        if (!this.closed) {
            this.pendingTargets.put(areaId, new PendingTarget(version, fence));
        }
    }

    synchronized boolean isRegistered(int areaId, long version) {
        PendingTarget pending = this.pendingTargets.get(areaId);
        return !this.closed && pending != null && pending.version == version;
    }

    /** Release successes and earlier terminal failures, never older requests still in flight. */
    synchronized void complete(int areaId, long version, long requestId, boolean success) {
        if (requestId <= 0) return;
        long sequence = ++this.completionSequence;
        PendingTarget pending = this.pendingTargets.get(areaId);
        if (success) {
            if (pending != null && pending.version == version) {
                this.pendingTargets.remove(areaId);
            }
            this.pendingTargets.entrySet().removeIf(entry -> {
                PendingTarget target = entry.getValue();
                return target.state != PendingState.INFLIGHT && target.terminalSequence < sequence;
            });
        } else if (pending != null && pending.version == version) {
            pending.state = PendingState.FAILED;
            pending.terminalSequence = sequence;
        }
    }

    /** Router timeout is terminal but not successful; a later success may release it. */
    synchronized void timeout(int areaId, long version, long requestId) {
        if (requestId <= 0) return;
        PendingTarget pending = this.pendingTargets.get(areaId);
        if (pending != null && pending.version == version) {
            pending.state = PendingState.TIMEOUT;
            pending.terminalSequence = ++this.completionSequence;
        }
    }

    /** Release exactly the discarded version; a newer edit of the same target stays protected. */
    synchronized void discard(int areaId, long version) {
        PendingTarget pending = this.pendingTargets.get(areaId);
        if (pending != null && pending.version == version) {
            this.pendingTargets.remove(areaId);
            this.tracker.unconfirmed(version);
        }
    }

    /** Delete/cancel one area without releasing other areas in this shared session. */
    synchronized void discardTarget(int areaId) {
        PendingTarget removed = this.pendingTargets.remove(areaId);
        if (removed != null) {
            this.tracker.unconfirmed(removed.version);
        }
    }

    synchronized void reconcile() {
        reconcileLocked();
    }

    synchronized boolean hasPendingTargets() {
        reconcileLocked();
        return !this.pendingTargets.isEmpty();
    }

    synchronized boolean protects(int areaId) {
        reconcileLocked();
        return this.pendingTargets.containsKey(areaId);
    }

    /** Parent close releases the whole session; child Back must not call this on a shared session. */
    void close(AreaSelection selection, @Nullable String schematicId) {
        synchronized (this) {
            if (this.closed) return;
            this.closed = true;
            this.pendingTargets.clear();
            this.tracker.invalidate();
        }
        synchronized (AreaEditSession.class) {
            Registration existing = REGISTRY.get(selection);
            if (existing != null && existing.session() == this
                    && Objects.equals(existing.schematicId(), schematicId)) {
                REGISTRY.remove(selection);
            }
        }
    }

    private void reconcileLocked() {
        if (this.closed) {
            this.pendingTargets.clear();
            return;
        }
        this.pendingTargets.entrySet().removeIf(entry -> {
            PendingTarget pending = entry.getValue();
            if (ProjectViewEditorSupport.isFenceCurrent(pending.fence)) return false;
            this.tracker.unconfirmed(pending.version);
            return true;
        });
        EditorSaveTracker.State state = this.tracker.state();
        if (state == EditorSaveTracker.State.IDLE || state == EditorSaveTracker.State.SAVED) {
            long settledVersion = this.tracker.version();
            this.pendingTargets.entrySet().removeIf(
                    entry -> entry.getValue().version == settledVersion);
        }
    }
}
