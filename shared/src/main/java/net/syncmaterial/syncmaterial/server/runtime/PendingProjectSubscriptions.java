package net.syncmaterial.syncmaterial.server.runtime;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/** Bounded wait records for schematic ids that do not exist yet, owned by one server context. */
public final class PendingProjectSubscriptions<K> {
    public static final int MAX_WAITING_PER_CONNECTION = 8;
    public static final long WAIT_TIMEOUT_NANOS = 30_000_000_000L;

    public enum Admission {
        NEW,
        REFRESHED,
        LIMIT_REACHED
    }

    public record Expiry<K>(K owner, String projectId) {
        public Expiry {
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(projectId, "projectId");
        }
    }

    private final Map<K, Map<String, Long>> pending = new HashMap<>();

    /** Adds a new wait or refreshes an existing one without allowing duplicate ids to consume slots. */
    public synchronized Admission await(K owner, String projectId, long nowNanos) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(projectId, "projectId");
        Map<String, Long> projects = pending.get(owner);
        if (projects != null) {
            projects.values().removeIf(deadline -> deadline <= nowNanos);
            if (projects.isEmpty()) {
                pending.remove(owner);
                projects = null;
            }
        }
        if (projects != null && projects.containsKey(projectId)) {
            projects.put(projectId, deadline(nowNanos));
            return Admission.REFRESHED;
        }
        if (projects != null && projects.size() >= MAX_WAITING_PER_CONNECTION) {
            return Admission.LIMIT_REACHED;
        }
        if (projects == null) {
            projects = new LinkedHashMap<>();
            pending.put(owner, projects);
        }
        projects.put(projectId, deadline(nowNanos));
        return Admission.NEW;
    }

    /** Successful material delivery promotes a wait into a normal subscription. */
    public synchronized void ready(K owner, String projectId) {
        close(owner, projectId);
    }

    /** Cancels one wait while preserving every other project owned by this connection. */
    public synchronized void close(K owner, String projectId) {
        Map<String, Long> projects = pending.get(owner);
        if (projects == null) return;
        projects.remove(projectId);
        if (projects.isEmpty()) pending.remove(owner, projects);
    }

    public synchronized void disconnect(K owner) {
        pending.remove(owner);
    }

    /** Removes a deleted project from every connection without touching unrelated waits. */
    public synchronized void removeProject(String projectId) {
        pending.values().forEach(projects -> projects.remove(projectId));
        pending.values().removeIf(Map::isEmpty);
    }

    public synchronized List<K> owners(String projectId) {
        List<K> owners = new ArrayList<>();
        pending.forEach((owner, projects) -> {
            if (projects.containsKey(projectId)) owners.add(owner);
        });
        return List.copyOf(owners);
    }

    public synchronized boolean isPending(K owner, String projectId) {
        Map<String, Long> projects = pending.get(owner);
        return projects != null && projects.containsKey(projectId);
    }

    public synchronized void disconnectIf(Predicate<K> predicate) {
        pending.keySet().removeIf(predicate);
    }

    /** Previews expired waits so the owner can re-check existence before removing them. */
    public synchronized List<Expiry<K>> expired(long nowNanos) {
        List<Expiry<K>> expired = new ArrayList<>();
        pending.forEach((owner, projects) -> projects.forEach((projectId, deadline) -> {
            if (deadline <= nowNanos) expired.add(new Expiry<>(owner, projectId));
        }));
        return List.copyOf(expired);
    }

    /** Returns and removes all waits whose deadline has elapsed. */
    public synchronized List<Expiry<K>> expire(long nowNanos) {
        List<Expiry<K>> expired = new ArrayList<>();
        pending.forEach((owner, projects) -> {
            var iterator = projects.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                if (entry.getValue() <= nowNanos) {
                    expired.add(new Expiry<>(owner, entry.getKey()));
                    iterator.remove();
                }
            }
        });
        pending.values().removeIf(Map::isEmpty);
        return List.copyOf(expired);
    }

    public synchronized int pendingCount(K owner) {
        Map<String, Long> projects = pending.get(owner);
        return projects == null ? 0 : projects.size();
    }

    public synchronized int pendingCount(Predicate<K> ownerPredicate) {
        return pending.entrySet().stream().filter(entry -> ownerPredicate.test(entry.getKey()))
                .mapToInt(entry -> entry.getValue().size()).sum();
    }

    public synchronized int pendingCount() {
        return pending.values().stream().mapToInt(Map::size).sum();
    }

    public synchronized void clear() {
        pending.clear();
    }

    private static long deadline(long nowNanos) {
        return nowNanos >= Long.MAX_VALUE - WAIT_TIMEOUT_NANOS
                ? Long.MAX_VALUE : nowNanos + WAIT_TIMEOUT_NANOS;
    }
}
