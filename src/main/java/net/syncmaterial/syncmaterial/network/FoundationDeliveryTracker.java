package net.syncmaterial.syncmaterial.network;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import net.syncmaterial.syncmaterial.server.runtime.PendingProjectSubscriptions;
import net.syncmaterial.syncmaterial.server.runtime.ProjectViewTracker;

/** Connection-scoped delivery fences for asynchronous Foundation snapshots. */
final class FoundationDeliveryTracker {
    private static final long PROJECT_FENCE_TTL_NANOS = 60_000_000_000L;

    private final Map<UUID, PlayerDelivery> players = new HashMap<>();
    private final LongSupplier clock = System::nanoTime;
    private final PendingProjectSubscriptions<MaterialWaiter> pendingMaterials = new PendingProjectSubscriptions<>();
    private long sequence;
    private int materialTicks;

    synchronized ProjectToken beginProject(UUID playerId, long connection, String projectId, boolean opening) {
        return beginProject(playerId, connection, projectId, opening,
                clock.getAsLong() + PROJECT_FENCE_TTL_NANOS);
    }

    synchronized ProjectToken beginProject(UUID playerId, long connection, String projectId,
            boolean opening, long expiresAtNanos) {
        PlayerDelivery player = player(playerId, connection);
        if (player == null) throw new IllegalArgumentException("Player connection is no longer active");
        long next = Math.incrementExact(sequence);
        sequence = next;
        if (opening) player.latestOpening = next;
        return new ProjectToken(playerId, connection, projectId, next, opening, expiresAtNanos);
    }

    synchronized boolean acceptProject(ProjectToken token) {
        return acceptProject(token, true);
    }

    /** Wait/cancel bookkeeping does not deliver content and need not wait for an opening. */
    synchronized boolean acceptPendingProject(ProjectToken token) {
        return acceptProject(token, false);
    }

    synchronized boolean isOpeningFenceBlocked(ProjectToken token) {
        return isOpeningFenceBlocked(token.playerId(), token.connection());
    }

    synchronized boolean isOpeningFenceBlocked(UUID playerId, long connection) {
        PlayerDelivery player = players.get(playerId);
        return player != null && player.connection == connection
                && player.latestOpening > player.acceptedOpening;
    }

    private boolean acceptProject(ProjectToken token, boolean respectOpeningFence) {
        PlayerDelivery player = players.get(token.playerId());
        if (player == null || player.connection != token.connection()
                || token.opening() && player.latestOpening != token.sequence()
                || respectOpeningFence && !token.opening()
                && player.latestOpening > player.acceptedOpening) return false;
        // A canceled opening itself remains undeliverable, but it must not deadlock every
        // later project. Only the exact latest opening may advance this barrier.
        if (token.opening()) player.acceptedOpening = token.sequence();
        return recordProjectSequence(player, token.projectId(), token.sequence(), token.expiresAtNanos());
    }

    private boolean recordProjectSequence(PlayerDelivery player, String projectId, long value,
            long expiresAtNanos) {
        expireProjectFences(player, clock.getAsLong());
        ProjectFence previous = player.projects.get(projectId);
        if (expiresAtNanos <= clock.getAsLong()) return false;
        if (previous != null && value <= previous.sequence()) return false;
        player.projects.put(projectId, new ProjectFence(value, expiresAtNanos));
        return true;
    }

    private void expireProjectFences(PlayerDelivery player, long nowNanos) {
        player.projects.values().removeIf(fence -> fence.expiresAtNanos() <= nowNanos);
    }

    synchronized boolean acceptConfiguration(UUID playerId, long connection, String scope, long revision) {
        if (connection <= 0 || revision < 0) return false;
        PlayerDelivery player = player(playerId, connection);
        if (player == null) return false;
        long previous = player.configurations.getOrDefault(scope, -1L);
        if (revision < previous) return false;
        player.configurations.put(scope, revision);
        return true;
    }

    synchronized void subscribeWarehouse(UUID playerId, long connection, String projectId, boolean subscribe) {
        PlayerDelivery player = player(playerId, connection);
        if (player == null) return;
        if (subscribe) player.warehouses.add(projectId);
        else player.warehouses.remove(projectId);
        player.warehouseGeneration = Math.incrementExact(player.warehouseGeneration);
    }

    synchronized WarehouseToken beginWarehouse(UUID playerId, long connection, String world) {
        PlayerDelivery player = player(playerId, connection);
        if (player == null) throw new IllegalArgumentException("Player connection is no longer active");
        player.warehouseGeneration = Math.incrementExact(player.warehouseGeneration);
        return new WarehouseToken(playerId, connection, player.warehouseGeneration,
                Set.copyOf(player.warehouses), world);
    }

    synchronized boolean acceptWarehouse(WarehouseToken token) {
        PlayerDelivery player = players.get(token.playerId());
        return player != null && player.connection == token.connection()
                && player.warehouseGeneration == token.generation()
                && player.warehouses.equals(token.projects());
    }

    /**
     * Starts a project-view warehouse revision delivery. A null result means the revision is
     * already delivered/pending, older than the pending revision, or the view was superseded.
     */
    synchronized WarehouseRevisionToken beginWarehouseRevision(ProjectViewTracker.View view,
                                                               long revision, boolean initial) {
        Objects.requireNonNull(view, "view");
        if (revision < 0) throw new IllegalArgumentException("Warehouse revision must be >= 0");
        if (!view.scope().isProject()) {
            throw new IllegalArgumentException("Warehouse revisions require a project view");
        }
        PlayerDelivery player = player(view.playerId(), view.connection());
        if (player == null) return null;
        String projectId = view.scope().projectId();
        WarehouseRevision state = player.warehouseRevisions.get(projectId);
        if (state == null) {
            state = new WarehouseRevision(view.viewId(), view.generation());
            player.warehouseRevisions.put(projectId, state);
        } else {
            int comparison = state.compareView(view);
            if (comparison > 0) return null;
            if (comparison < 0) {
                state = new WarehouseRevision(view.viewId(), view.generation());
                player.warehouseRevisions.put(projectId, state);
            }
        }
        if (state.pendingRevision >= 0 && revision <= state.pendingRevision) return null;
        // A completed revision must never be delivered twice. In particular, an older initial
        // refresh may not fail after a newer fresh snapshot has already completed; failed
        // (not delivered) revisions remain retryable with the same revision value.
        if (revision <= state.deliveredRevision) return null;
        state.pendingRevision = revision;
        return new WarehouseRevisionToken(view.playerId(), view.connection(), projectId,
                view.viewId(), view.generation(), revision);
    }

    /** True only while the token still matches the live connection, view and pending revision. */
    synchronized boolean acceptWarehouseRevision(WarehouseRevisionToken token) {
        return pendingRevision(token) != null;
    }

    /** Records success only for a currently accepted token; does not mutate rejected tokens. */
    synchronized void completeWarehouseRevision(WarehouseRevisionToken token) {
        WarehouseRevision state = pendingRevision(token);
        if (state == null) return;
        state.deliveredRevision = token.revision();
        state.pendingRevision = -1;
    }

    /** Clears only a currently matching pending revision; the same revision may be retried. */
    synchronized void failWarehouseRevision(WarehouseRevisionToken token) {
        WarehouseRevision state = pendingRevision(token);
        if (state != null) state.pendingRevision = -1;
    }

    synchronized boolean hasWarehouseSubscription(UUID playerId, long connection, String projectId) {
        PlayerDelivery player = players.get(playerId);
        return player != null && player.connection == connection && player.warehouses.contains(projectId);
    }

    /** Captures legacy pickup subscribers without exposing the mutable delivery maps. */
    synchronized Set<WarehouseSubscription> warehouseSubscriptions(String projectId) {
        Set<WarehouseSubscription> result = new HashSet<>();
        players.forEach((playerId, player) -> {
            if (player.warehouses.contains(projectId)) {
                result.add(new WarehouseSubscription(playerId, player.connection, player.warehouseGeneration));
            }
        });
        return Set.copyOf(result);
    }

    /** Removes a deleted pickup project only while its captured connection and generation remain current. */
    synchronized boolean forgetWarehouseProject(WarehouseSubscription subscription, String projectId) {
        PlayerDelivery player = players.get(subscription.playerId());
        if (player == null || player.connection != subscription.connection()
                || player.warehouseGeneration != subscription.generation()
                || !player.warehouses.contains(projectId)) return false;
        player.warehouses.remove(projectId);
        player.warehouseGeneration = Math.incrementExact(player.warehouseGeneration);
        return true;
    }

    synchronized PendingProjectSubscriptions.Admission awaitMaterials(
            UUID playerId, long connection, String projectId, long nowNanos) {
        return pendingMaterials.await(new MaterialWaiter(playerId, connection), projectId, nowNanos);
    }

    synchronized void materialReady(UUID playerId, long connection, String projectId) {
        pendingMaterials.ready(new MaterialWaiter(playerId, connection), projectId);
    }

    synchronized List<MaterialWaiter> pendingMaterialPlayers(String projectId) {
        return pendingMaterials.owners(projectId);
    }

    synchronized boolean isMaterialPending(UUID playerId, long connection, String projectId) {
        return pendingMaterials.isPending(new MaterialWaiter(playerId, connection), projectId);
    }

    synchronized void cancelMaterialWait(MaterialWaiter owner, String projectId) {
        pendingMaterials.close(owner, projectId);
    }

    synchronized List<PendingProjectSubscriptions.Expiry<MaterialWaiter>> expireMaterials(long nowNanos) {
        return pendingMaterials.expired(nowNanos);
    }

    synchronized int pendingMaterialCount(UUID playerId) {
        return pendingMaterials.pendingCount(owner -> owner.playerId().equals(playerId));
    }

    synchronized int projectFenceCount(UUID playerId) {
        PlayerDelivery player = players.get(playerId);
        return player == null ? 0 : player.projects.size();
    }

    synchronized void expireProjectFences(UUID playerId, long nowNanos) {
        PlayerDelivery player = players.get(playerId);
        if (player != null) expireProjectFences(player, nowNanos);
    }

    synchronized boolean materialExpiryTick() {
        return ++materialTicks % 20 == 0;
    }

    synchronized void forgetProject(UUID playerId, long connection, String projectId) {
        PlayerDelivery player = players.get(playerId);
        if (player == null || player.connection != connection) return;
        pendingMaterials.close(new MaterialWaiter(playerId, connection), projectId);
        long invalidated = Math.incrementExact(sequence);
        sequence = invalidated;
        recordProjectSequence(player, projectId, invalidated,
                clock.getAsLong() + PROJECT_FENCE_TTL_NANOS);
        player.configurations.remove("S:LIST:" + projectId);
        player.configurations.remove("S:LIST_WAREHOUSE_REFS:" + projectId);
        player.warehouseRevisions.remove(projectId);
        if (player.warehouses.remove(projectId)) {
            player.warehouseGeneration = Math.incrementExact(player.warehouseGeneration);
        }
    }

    synchronized void disconnected(UUID playerId) {
        pendingMaterials.disconnectIf(owner -> owner.playerId().equals(playerId));
        players.remove(playerId);
    }

    synchronized void disconnected(UUID playerId, long connection) {
        pendingMaterials.disconnectIf(owner -> owner.playerId().equals(playerId)
                && owner.connection() == connection);
        players.computeIfPresent(playerId, (ignored, player) ->
                player.connection == connection ? null : player);
    }

    private WarehouseRevision pendingRevision(WarehouseRevisionToken token) {
        if (token == null || token.connection() <= 0 || token.viewId() <= 0
                || token.viewGeneration() <= 0 || token.revision() < 0) return null;
        PlayerDelivery player = players.get(token.playerId());
        if (player == null || player.connection != token.connection()) return null;
        WarehouseRevision state = player.warehouseRevisions.get(token.projectId());
        if (state == null || state.viewId != token.viewId()
                || state.viewGeneration != token.viewGeneration()) return null;
        return state.pendingRevision == token.revision() ? state : null;
    }

    private PlayerDelivery player(UUID playerId, long connection) {
        if (connection <= 0) throw new IllegalArgumentException("Player connection is not active");
        PlayerDelivery player = players.get(playerId);
        if (player != null && connection < player.connection) return null;
        if (player == null || player.connection != connection) {
            pendingMaterials.disconnectIf(owner -> owner.playerId().equals(playerId)
                    && owner.connection() != connection);
            player = new PlayerDelivery(connection);
            players.put(playerId, player);
        }
        return player;
    }

    record ProjectFence(long sequence, long expiresAtNanos) {}
    record MaterialWaiter(UUID playerId, long connection) {}
    record ProjectToken(UUID playerId, long connection, String projectId, long sequence, boolean opening,
            long expiresAtNanos) {}
    record WarehouseSubscription(UUID playerId, long connection, long generation) {}
    record WarehouseToken(UUID playerId, long connection, long generation, Set<String> projects, String world) {}
    record WarehouseRevisionToken(UUID playerId, long connection, String projectId, long viewId,
                                  long viewGeneration, long revision) {}

    private static final class WarehouseRevision {
        private final long viewId;
        private final long viewGeneration;
        private long deliveredRevision = -1;
        private long pendingRevision = -1;

        private WarehouseRevision(long viewId, long viewGeneration) {
            this.viewId = viewId;
            this.viewGeneration = viewGeneration;
        }

        /** Positive when this state belongs to a newer view than {@code view}. */
        private int compareView(ProjectViewTracker.View view) {
            int generation = Long.compare(viewGeneration, view.generation());
            return generation != 0 ? generation : Long.compare(viewId, view.viewId());
        }
    }

    private static final class PlayerDelivery {
        private final long connection;
        private final Map<String, ProjectFence> projects = new HashMap<>();
        private final Map<String, Long> configurations = new HashMap<>();
        private final Set<String> warehouses = new HashSet<>();
        private final Map<String, WarehouseRevision> warehouseRevisions = new HashMap<>();
        private long latestOpening;
        private long acceptedOpening;
        private long warehouseGeneration;

        private PlayerDelivery(long connection) {
            this.connection = connection;
        }
    }
}
