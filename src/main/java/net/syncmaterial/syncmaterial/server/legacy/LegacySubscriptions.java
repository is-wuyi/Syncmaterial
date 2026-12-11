package net.syncmaterial.syncmaterial.server.legacy;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerPlayer;
import net.syncmaterial.syncmaterial.server.runtime.PendingProjectSubscriptions;

public final class LegacySubscriptions implements AutoCloseable {
    private boolean closed;
    private final PendingProjectSubscriptions<ServerPlayer> pendingMaterials = new PendingProjectSubscriptions<>();
    private final Map<String, Set<ServerPlayer>> materialLists = new ConcurrentHashMap<>();
    private final Map<ServerPlayer, Map<String, Set<Integer>>> warehouses = new ConcurrentHashMap<>();

    public synchronized void subscribeMaterials(ServerPlayer player, String schematicId) {
        if (closed) return;
        materialLists.computeIfAbsent(schematicId, ignored -> ConcurrentHashMap.newKeySet()).add(player);
    }

    public synchronized void unsubscribeMaterials(ServerPlayer player, String schematicId) {
        Set<ServerPlayer> players = materialLists.get(schematicId);
        if (players == null) return;
        players.remove(player);
        if (players.isEmpty()) materialLists.remove(schematicId, players);
    }

    public synchronized PendingProjectSubscriptions.Admission awaitMaterials(ServerPlayer player, String schematicId) {
        return awaitMaterials(player, schematicId, System.nanoTime());
    }

    public synchronized PendingProjectSubscriptions.Admission awaitMaterials(
            ServerPlayer player, String schematicId, long nowNanos) {
        if (closed) return PendingProjectSubscriptions.Admission.LIMIT_REACHED;
        return pendingMaterials.await(player, schematicId, nowNanos);
    }

    public synchronized void materialReady(ServerPlayer player, String schematicId) {
        pendingMaterials.ready(player, schematicId);
    }

    public synchronized void closeMaterialWait(ServerPlayer player, String schematicId) {
        pendingMaterials.close(player, schematicId);
    }

    public synchronized List<PendingProjectSubscriptions.Expiry<ServerPlayer>> expireMaterials() {
        return pendingMaterials.expired(System.nanoTime());
    }

    public synchronized int pendingMaterialCount(ServerPlayer player) {
        return pendingMaterials.pendingCount(player);
    }

    public synchronized List<ServerPlayer> pendingMaterialPlayers(String schematicId) {
        return pendingMaterials.owners(schematicId);
    }

    public synchronized Set<ServerPlayer> materialSubscribers(String schematicId) {
        Set<ServerPlayer> players = materialLists.get(schematicId);
        return players == null ? Set.of() : Set.copyOf(players);
    }

    public synchronized Set<String> projects(ServerPlayer player) {
        Set<String> result = new HashSet<>();
        materialLists.forEach((id, players) -> {
            if (players.contains(player)) result.add(id);
        });
        return Set.copyOf(result);
    }

    public synchronized void subscribeWarehouses(ServerPlayer player, String schematicId, Set<Integer> ids) {
        if (closed) return;
        warehouses.computeIfAbsent(player, ignored -> new ConcurrentHashMap<>()).put(schematicId, Set.copyOf(ids));
    }

    /** Refreshes only existing per-project pickup subscriptions and returns their owners. */
    public synchronized Set<ServerPlayer> refreshWarehouses(String schematicId, Set<Integer> ids) {
        if (closed) return Set.of();
        Set<Integer> snapshot = Set.copyOf(ids);
        Set<ServerPlayer> affected = new HashSet<>();
        warehouses.forEach((player, projects) -> {
            if (projects.containsKey(schematicId)) {
                projects.put(schematicId, snapshot);
                affected.add(player);
            }
        });
        return Set.copyOf(affected);
    }

    public synchronized void unsubscribeWarehouses(ServerPlayer player, String schematicId) {
        Map<String, Set<Integer>> projects = warehouses.get(player);
        if (projects == null) return;
        projects.remove(schematicId);
        if (projects.isEmpty()) warehouses.remove(player, projects);
    }

    public synchronized boolean hasWarehouseSubscription(ServerPlayer player, String schematicId) {
        Map<String, Set<Integer>> projects = warehouses.get(player);
        return projects != null && projects.containsKey(schematicId);
    }

    public synchronized Set<Integer> warehouseIds(ServerPlayer player) {
        Map<String, Set<Integer>> projects = warehouses.get(player);
        if (projects == null) return Set.of();
        Set<Integer> result = new HashSet<>();
        projects.values().forEach(result::addAll);
        return Set.copyOf(result);
    }

    public synchronized Map<ServerPlayer, Set<Integer>> warehouseSubscribers() {
        Map<ServerPlayer, Set<Integer>> result = new HashMap<>();
        warehouses.keySet().forEach(player -> result.put(player, warehouseIds(player)));
        return Map.copyOf(result);
    }

    public synchronized void forgetPlayer(ServerPlayer player) {
        pendingMaterials.disconnect(player);
        materialLists.forEach((id, players) -> {
            players.remove(player);
            if (players.isEmpty()) materialLists.remove(id, players);
        });
        warehouses.remove(player);
    }

    public synchronized void forgetProject(String schematicId) {
        pendingMaterials.removeProject(schematicId);
        materialLists.remove(schematicId);
        warehouses.forEach((player, projects) -> {
            projects.remove(schematicId);
            if (projects.isEmpty()) warehouses.remove(player, projects);
        });
    }

    public synchronized void clear() {
        pendingMaterials.clear();
        materialLists.clear();
        warehouses.clear();
    }

    @Override
    public synchronized void close() {
        closed = true;
        clear();
    }
}
