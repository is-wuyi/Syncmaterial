package net.syncmaterial.syncmaterial.network;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.api.MaterialEntry;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaInventoryView;
import net.syncmaterial.syncmaterial.core.ClaimSnapshot;
import net.syncmaterial.syncmaterial.core.MaterialSnapshot;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.ProjectSnapshot;
import net.syncmaterial.syncmaterial.server.runtime.ProjectProgressRead;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

public final class FoundationNetworkAdapter {
    private static final Map<ServerRuntime, FoundationDeliveryTracker> DELIVERIES = new ConcurrentHashMap<>();
    private static final Map<ServerRuntime, Set<SnapshotRetry>> SNAPSHOT_RETRIES = new ConcurrentHashMap<>();
    private static final NetworkBackend BACKEND = new NetworkBackend() {
        @Override
        public void register() {
            FoundationNetworkAdapter.register();
        }

        @Override
        public HelloSession captureHello(MinecraftServer server) {
            var registered = ServerRuntimeRegistry.get(server);
            var runtime = registered != null && registered.isOpen() ? registered : null;
            if (runtime == null) return null;
            return new HelloSession() {
                @Override
                public boolean isCurrent(ServerPlayer player) {
                    return ServerRuntimeRegistry.get(server) == runtime
                            && runtime.isOpen()
                            && ServerIdentity.isConnectedTo(server, player);
                }

                @Override
                public void accepted(ServerPlayer player, Object connection) {
                    runtime.connected(player.getUUID(), connection);
                    FoundationNetworkAdapter.sendInitialData(server, player);
                }
            };
        }

        @Override
        public void onPlayerDisconnect(MinecraftServer server, ServerPlayer player, Object connection) {
            var runtime = ServerRuntimeRegistry.get(server);
            var current = server.getPlayerList().getPlayer(player.getUUID());
            if (runtime != null && (current == null || current == player)) {
                FoundationNetworkAdapter.onPlayerDisconnect(runtime, player.getUUID());
                runtime.disconnected(player.getUUID(), connection);
            }
        }
    };

    private record SnapshotRetry(FoundationDeliveryTracker.ProjectToken token) {}

    private FoundationNetworkAdapter() {}

    public static NetworkBackend backend() {
        return BACKEND;
    }

    public static void register() {
        ServerPlayNetworking.registerGlobalReceiver(MaterialStatsRequestC2SPacket.ID, (request, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = context.server();
            if (!allowed(player, request.schematicId())) return;
            ServerRuntime runtime = ServerRuntimeRegistry.get(server);
            if (runtime == null) return;
            runtime.connected(player.getUUID(), player.connection);
            long connection = runtime.connection(player.getUUID());
            if (connection == 0) return;
            var token = delivery(runtime).beginProject(player.getUUID(), connection, request.schematicId(), true);
            PlayerIdentity actor = identity(player);
            runtime.teams().reconcile(actor).thenCompose(ignored -> read(runtime, request.schematicId()))
                    .whenComplete((snapshot, error) -> execute(server, runtime, () -> {
                ServerPlayer current = currentPlayer(server, runtime, token.playerId(), connection);
                if (current == null || !delivery(runtime).acceptProject(token)) return;
                if (error != null) {
                    failed(current, error);
                    return;
                }
                if (snapshot.isEmpty()) {
                    current.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                            "项目不存在或尚未就绪，请确认项目仍然存在，并稍后重试"));
                    return;
                }
                try {
                    ProjectData data = snapshot.get();
                    var project = data.project();
                    if (!runtime.isMaterialSnapshotCurrent(project)) throw new StaleMaterialSnapshotException();
                    boolean mainOwner = data.team().isMainOwner(identity(current));
                    boolean isOwner = data.team().isOwner(identity(current));
                    List<MaterialEntry> materials = materialEntries(project);
                    List<CollaborationStatusS2CPacket> statuses = statuses(runtime, data);
                    runtime.subscribe(token.playerId(), project.id());
                    delivery(runtime).materialReady(token.playerId(), connection, project.id());
                    send(current, new MaterialStatsResponseS2CPacket(project.id(), project.name(), materials,
                            isOwner, mainOwner, data.team().owner().name(), data.team().deputyNames(), data.team().allowSelfClaim()));
                    FoundationTeamNetworkAdapter.sendInitialTeam(runtime, current, data.team(), data.teamSequence());
                    long revision = runtime.catalogs().sent(token.playerId(), connection, project);
                    if (ProtocolHandshake.supports(current, ProtocolVersion.MATERIAL_CATALOG_UPDATES)) {
                        send(current, new MaterialCatalogUpdateS2CPacket(project.id(), project.name(), revision, materials));
                    }
                    if (!ProtocolHandshake.supports(current, ProtocolVersion.AREA_INVENTORY_SNAPSHOTS)) {
                        current.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                                "实验后端：库存已按物理容器去重；请更新客户端以区分准备状态的未知、过期和已确认。静止超过 10 秒的背包库存不计入可用量"));
                    }
                    for (var status : statuses) send(current, status);
                    sendInventory(runtime, current, data, revision, token.sequence());
                    runtime.requestBroadcast(project.id());
                    FoundationAreaNetworkAdapter.refreshWarehouseAreas(server, runtime, current);
                } catch (Exception conversionError) {
                    failed(current, conversionError);
                }
            }));
        });

        ServerPlayNetworking.registerGlobalReceiver(QueryMaterialStatusC2SPacket.ID, (request, context) -> {
            if (!allowed(context.player(), request.schematicId())) return;
            ServerRuntime runtime = ServerRuntimeRegistry.get(context.server());
            if (runtime == null) return;
            sendSnapshot(context.server(), runtime, request.schematicId(), context.player());
        });

        ServerPlayNetworking.registerGlobalReceiver(MaterialListCloseC2SPacket.ID, (request, context) -> {
            if (!allowed(context.player(), request.schematicId())) return;
            ServerRuntime runtime = ServerRuntimeRegistry.get(context.server());
            if (runtime != null) {
                delivery(runtime).forgetProject(context.player().getUUID(), runtime.connection(context.player().getUUID()), request.schematicId());
                runtime.unsubscribe(context.player().getUUID(), request.schematicId());
                FoundationAreaNetworkAdapter.refreshWarehouseAreas(context.server(), runtime, context.player());
                FoundationAreaNetworkAdapter.sendWarehouseContainers(context.server(), runtime, context.player());
            }
        });

        ServerPlayNetworking.registerGlobalReceiver(JoinCollaborationC2SPacket.ID, (request, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = context.server();
            if (!allowed(player, request.schematicId()) || request.materialId() <= 0
                    || request.inventoryCounts().size() > 50
                    || request.inventoryCounts().entrySet().stream().anyMatch(entry -> entry.getKey() <= 0 || entry.getValue() < 0)) return;
            ServerRuntime runtime = ServerRuntimeRegistry.get(server);
            if (runtime == null) return;
            PlayerIdentity identity = identity(player);
            UUID playerId = player.getUUID();
            long connection = runtime.connection(playerId);
            if (connection == 0) return;
            Map<Integer, Long> initial = new HashMap<>();
            request.inventoryCounts().forEach((material, count) -> initial.put(material, count.longValue()));
            runtime.collaboration().join(request.schematicId(), request.materialId(), identity, initial)
                    .whenComplete((outcome, error) -> execute(server, runtime, () -> {
                ServerPlayer current = currentPlayer(server, runtime, playerId, connection);
                if (current == null) return;
                if (error != null) failed(current, error);
                else if (!outcome.success()) current.sendSystemMessage(
                        net.minecraft.network.chat.Component.literal("认领未生效：" + outcome.status()));
            }));
        });

        ServerPlayNetworking.registerGlobalReceiver(LeaveCollaborationC2SPacket.ID, (request, context) -> {
            if (!allowed(context.player(), request.schematicId()) || request.materialId() <= 0) return;
            ServerRuntime runtime = ServerRuntimeRegistry.get(context.server());
            if (runtime == null) return;
            UUID playerId = context.player().getUUID();
            long connection = runtime.connection(playerId);
            runtime.leave(request.schematicId(), request.materialId(), identity(context.player()))
                    .whenComplete((outcome, error) -> execute(context.server(), runtime, () -> {
                        ServerPlayer current = currentPlayer(context.server(), runtime, playerId, connection);
                        if (current == null) return;
                        if (error != null) failed(current, error);
                        else if (!outcome.success()) current.sendSystemMessage(
                                net.minecraft.network.chat.Component.literal("退出未生效：" + outcome.status()));
                    }));
        });

        ServerPlayNetworking.registerGlobalReceiver(InventoryUpdateC2SPacket.ID, (request, context) -> {
            if (!allowed(context.player(), request.schematicId()) || request.materialId() <= 0 || request.count() < 0) return;
            ServerRuntime runtime = ServerRuntimeRegistry.get(context.server());
            if (runtime == null) return;
            UUID playerId = context.player().getUUID();
            long connection = runtime.connection(playerId);
            runtime.reportInventory(request.schematicId(), request.materialId(), identity(context.player()), request.count())
                    .whenComplete((outcome, error) -> execute(context.server(), runtime, () -> {
                        if (currentPlayer(context.server(), runtime, playerId, connection) == null) return;
                        if (error != null) SyncMaterial.LOGGER.debug("背包更新失败", error);
                        else if (!outcome.success()) SyncMaterial.LOGGER.debug(
                                "忽略未认领或失效材料的背包更新：{}", outcome.status());
                    }));
        });

        FoundationAreaNetworkAdapter.register();
        FoundationTeamNetworkAdapter.register();
        FoundationProjectViewNetworkAdapter.register();
    }

    static boolean allowed(ServerPlayer player, String projectId) {
        return NetworkValidation.validateHandshakedPlayer(player) && NetworkValidation.validateSchematicId(projectId);
    }

    private static PlayerIdentity identity(ServerPlayer player) {
        return new PlayerIdentity(player.getUUID(), player.getName().getString());
    }

    private static CompletableFuture<Optional<ProjectData>> read(ServerRuntime runtime, String projectId) {
        return runtime.readProgress(projectId).thenCompose(read -> {
            if (read.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
            ProjectProgressRead value = read.get();
            ProjectSnapshot project = value.state().project();
            if (!runtime.isMaterialSnapshotCurrent(project)) throw new StaleMaterialSnapshotException();
            return runtime.teams().state(projectId).thenApply(team -> team.map(roles ->
                    new ProjectData(value, roles, runtime.teamRequests().nextSequence(projectId))));
        });
    }

    private static List<MaterialEntry> materialEntries(ProjectSnapshot project) {
        List<MaterialEntry> result = new ArrayList<>();
        for (MaterialSnapshot material : project.materials()) {
            var key = McCompat.tryParseId(material.itemId());
            if (key == null || !BuiltInRegistries.ITEM.containsKey(key)) {
                throw new UnknownMaterialException(material.itemId());
            }
            result.add(new MaterialEntry(material.id(), new ItemStack(BuiltInRegistries.ITEM.getValue(key)), material.required()));
        }
        return List.copyOf(result);
    }

    private static List<CollaborationStatusS2CPacket.AreaFreshnessInfo> freshness(ServerRuntime runtime, ProjectData data) {
        List<CollaborationStatusS2CPacket.AreaFreshnessInfo> warnings = data.inventory().freshness().stream()
                .map(warning -> new CollaborationStatusS2CPacket.AreaFreshnessInfo(warning.kind().wireName(),
                        warning.areaId(), warning.areaName(), warning.status())).toList();
        if (warnings.isEmpty() && (!data.inventory().known() || !runtime.areas().isInventoryCurrent(data.project().id(), data.inventory()))) {
            return List.of(new CollaborationStatusS2CPacket.AreaFreshnessInfo("staging_area", 0, "区域库存", "区域观测正在刷新，准备状态未知"));
        }
        return warnings;
    }

    private static List<CollaborationStatusS2CPacket> statuses(ServerRuntime runtime, ProjectData data) {
        List<CollaborationStatusS2CPacket> result = new ArrayList<>();
        List<CollaborationStatusS2CPacket.AreaFreshnessInfo> warnings = freshness(runtime, data);
        for (MaterialSnapshot material : data.project().materials()) {
            List<CollaborationStatusS2CPacket.ParticipantInfo> participants = data.claims().stream()
                    .filter(claim -> claim.materialId() == material.id())
                    .map(claim -> new CollaborationStatusS2CPacket.ParticipantInfo(claim.player().name(),
                            checkedCount(data.progress().observations().count(
                                    material.id(), claim.player().uuid()))))
                    .toList();
            checkedCount(participants.stream().mapToLong(CollaborationStatusS2CPacket.ParticipantInfo::count).sum());
            result.add(new CollaborationStatusS2CPacket(data.project().id(), material.id(), checkedCount(material.required()),
                    checkedCount(data.inventory().staging().getOrDefault(material.itemId(), 0L)),
                    checkedCount(data.inventory().warehouse().getOrDefault(material.itemId(), 0L)), participants, warnings));
        }
        return List.copyOf(result);
    }

    private static void sendInventory(ServerRuntime runtime, ServerPlayer player, ProjectData data,
                                      long catalogRevision, long sequence) {
        if (!ProtocolHandshake.supports(player, ProtocolVersion.AREA_INVENTORY_SNAPSHOTS)) return;
        List<AreaInventorySnapshotS2CPacket.MaterialInventory> counts = data.project().materials().stream()
                .map(material -> new AreaInventorySnapshotS2CPacket.MaterialInventory(material.id(),
                        checkedCount(data.inventory().staging().getOrDefault(material.itemId(), 0L)),
                        checkedCount(data.inventory().warehouse().getOrDefault(material.itemId(), 0L)))).toList();
        var warnings = freshness(runtime, data);
        send(player, new AreaInventorySnapshotS2CPacket(data.project().id(), catalogRevision, sequence,
                data.inventory().known() && warnings.isEmpty(), counts, warnings));
    }

    public static void broadcast(MinecraftServer server, String projectId) {
        ServerRuntime runtime = ServerRuntimeRegistry.get(server);
        if (runtime == null || !runtime.isOpen()) return;
        FoundationDeliveryTracker tracker = delivery(runtime);
        Set<UUID> subscribers = runtime.subscribers(projectId);
        Set<FoundationDeliveryTracker.WarehouseSubscription> warehouseSubscriptions =
                tracker.warehouseSubscriptions(projectId);
        var pending = tracker.pendingMaterialPlayers(projectId);
        if (subscribers.isEmpty() && warehouseSubscriptions.isEmpty() && pending.isEmpty()) return;
        Map<UUID, FoundationDeliveryTracker.ProjectToken> tokens = new HashMap<>();
        Map<FoundationDeliveryTracker.MaterialWaiter, FoundationDeliveryTracker.ProjectToken> pendingTokens =
                new HashMap<>();
        for (var waiter : pending) {
            if (waiter.connection() == runtime.connection(waiter.playerId()) && waiter.connection() > 0) {
                pendingTokens.put(waiter, tracker.beginProject(waiter.playerId(), waiter.connection(), projectId, false));
            }
        }
        Set<UUID> offlineAtCapture = new HashSet<>();
        for (UUID playerId : subscribers) {
            long connection = runtime.connection(playerId);
            if (connection > 0) {
                tokens.put(playerId, tracker.beginProject(playerId, connection, projectId, false));
            } else {
                offlineAtCapture.add(playerId);
            }
        }
        read(runtime, projectId).whenComplete((data, error) -> execute(server, runtime, () -> {
            boolean deleted = error == null && data != null && data.isEmpty();
            for (var token : tokens.values()) {
                ServerPlayer player = currentPlayer(server, runtime, token.playerId(), token.connection());
                if (player == null || !runtime.subscribers(projectId).contains(token.playerId())) continue;
                if (error != null) {
                    if (tracker.acceptPendingProject(token)) failed(player, error);
                    continue;
                }
                if (deleted) {
                    if (!tracker.acceptPendingProject(token)) continue;
                    send(player, new StagingAreaConfigResponseS2CPacket("SCHEMATIC_DELETED", projectId, "", true, "", List.of()));
                    tracker.forgetProject(token.playerId(), token.connection(), projectId);
                    runtime.unsubscribe(token.playerId(), projectId);
                    FoundationAreaNetworkAdapter.sendWarehouseContainers(server, runtime, player);
                    FoundationAreaNetworkAdapter.refreshWarehouseAreas(server, runtime, player);
                    continue;
                }
                if (tracker.isOpeningFenceBlocked(token)) {
                    runtime.requestBroadcast(projectId);
                    continue;
                }
                if (!tracker.acceptProject(token)) continue;
                try {
                    deliverUpdate(runtime, player, data.get(), token);
                    if (tracker.hasWarehouseSubscription(token.playerId(), token.connection(), projectId)) {
                        FoundationAreaNetworkAdapter.sendWarehouseContainers(server, runtime, player);
                    }
                } catch (IllegalArgumentException | StaleMaterialSnapshotException limit) {
                    failed(player, limit);
                }
            }
            for (var token : pendingTokens.values()) {
                ServerPlayer player = currentPlayer(server, runtime, token.playerId(), token.connection());
                if (player == null || error != null || data.isEmpty()
                        || !tracker.isMaterialPending(token.playerId(), token.connection(), projectId)) continue;
                if (tracker.isOpeningFenceBlocked(token)) {
                    runtime.requestBroadcast(projectId);
                    continue;
                }
                if (!tracker.acceptProject(token)) continue;
                runtime.subscribe(token.playerId(), projectId);
                try {
                    deliverUpdate(runtime, player, data.get(), token);
                } catch (IllegalArgumentException | StaleMaterialSnapshotException limit) {
                    failed(player, limit);
                }
            }
            if (deleted) {
                for (var subscription : warehouseSubscriptions) {
                    if (!tracker.forgetWarehouseProject(subscription, projectId)) continue;
                    ServerPlayer player = currentPlayer(server, runtime, subscription.playerId(), subscription.connection());
                    if (player == null) continue;
                    FoundationAreaNetworkAdapter.sendWarehouseContainers(server, runtime, player);
                    FoundationAreaNetworkAdapter.refreshWarehouseAreas(server, runtime, player);
                }
                // Only captured entries with no live connection may be tail-cleaned. A token
                // that failed its checks may belong to a reconnect/new-token flow and must
                // not have a late deletion clear that newer subscription.
                for (UUID playerId : offlineAtCapture) {
                    if (runtime.connection(playerId) <= 0) runtime.unsubscribe(playerId, projectId);
                }
            }
        }));
    }

    private static void deliverUpdate(ServerRuntime runtime, ServerPlayer player, ProjectData data,
                                      FoundationDeliveryTracker.ProjectToken token) {
        ProjectSnapshot project = data.project();
        delivery(runtime).materialReady(player.getUUID(), token.connection(), project.id());
        if (!runtime.isMaterialSnapshotCurrent(project)) throw new StaleMaterialSnapshotException();
        List<MaterialEntry> entries = materialEntries(project);
        var revision = runtime.catalogs().changed(token.playerId(), token.connection(), project);
        if (revision.isPresent()) {
            if (ProtocolHandshake.supports(player, ProtocolVersion.MATERIAL_CATALOG_UPDATES)) {
                send(player, new MaterialCatalogUpdateS2CPacket(project.id(), project.name(), revision.getAsLong(), entries));
            } else {
                player.sendSystemMessage(net.minecraft.network.chat.Component.literal("原理图材料已更新，请重新打开材料清单"));
            }
        }
        for (var status : statuses(runtime, data)) send(player, status);
        var current = runtime.catalogs().currentRevision(token.playerId(), project.id(), token.connection());
        if (current.isPresent()) sendInventory(runtime, player, data, current.getAsLong(), token.sequence());
    }

    private static void retrySnapshotLater(ServerRuntime runtime,
            FoundationDeliveryTracker.ProjectToken token) {
        SNAPSHOT_RETRIES.computeIfAbsent(runtime, ignored -> ConcurrentHashMap.newKeySet())
                .add(new SnapshotRetry(token));
    }

    private static void retrySnapshots(MinecraftServer server, ServerRuntime runtime) {
        Set<SnapshotRetry> retries = SNAPSHOT_RETRIES.get(runtime);
        if (retries == null) return;
        for (SnapshotRetry retry : Set.copyOf(retries)) {
            var token = retry.token();
            if (token.connection() != runtime.connection(token.playerId())) {
                retries.remove(retry);
                continue;
            }
            if (delivery(runtime).isOpeningFenceBlocked(token)) continue;
            ServerPlayer player = currentPlayer(server, runtime, token.playerId(), token.connection());
            if (player == null) {
                retries.remove(retry);
                continue;
            }
            retries.remove(retry);
            sendSnapshot(server, runtime, token.projectId(), player, token);
        }
    }

    private static void sendSnapshot(MinecraftServer server, ServerRuntime runtime, String projectId, ServerPlayer player) {
        long connection = runtime.connection(player.getUUID());
        if (connection == 0) return;
        sendSnapshot(server, runtime, projectId, player,
                delivery(runtime).beginProject(player.getUUID(), connection, projectId, false));
    }

    private static void sendSnapshot(MinecraftServer server, ServerRuntime runtime, String projectId,
            ServerPlayer player, FoundationDeliveryTracker.ProjectToken token) {
        long connection = token.connection();
        read(runtime, projectId).whenComplete((data, error) -> execute(server, runtime, () -> {
            ServerPlayer current = currentPlayer(server, runtime, token.playerId(), connection);
            if (current == null) return;
            if (error != null) {
                if (delivery(runtime).acceptPendingProject(token)) failed(current, error);
                return;
            }
            if (data.isPresent()) {
                if (delivery(runtime).isOpeningFenceBlocked(token)) {
                    retrySnapshotLater(runtime, token);
                    return;
                }
                if (!delivery(runtime).acceptProject(token)) return;
                runtime.subscribe(token.playerId(), projectId);
                try {
                    deliverUpdate(runtime, current, data.get(), token);
                } catch (IllegalArgumentException | StaleMaterialSnapshotException limit) {
                    failed(current, limit);
                }
                return;
            }
            var admission = delivery(runtime).awaitMaterials(token.playerId(), connection, projectId, System.nanoTime());
            if (admission == net.syncmaterial.syncmaterial.server.runtime.PendingProjectSubscriptions
                    .Admission.LIMIT_REACHED) {
                delivery(runtime).forgetProject(token.playerId(), connection, projectId);
                current.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                        "等待导入的原理图已达到 8 份上限，请先关闭不再需要的等待项"));
                return;
            }
            if (!delivery(runtime).acceptPendingProject(token)) {
                if (admission == net.syncmaterial.syncmaterial.server.runtime.PendingProjectSubscriptions
                        .Admission.NEW) {
                    delivery(runtime).cancelMaterialWait(new FoundationDeliveryTracker.MaterialWaiter(
                            token.playerId(), connection), projectId);
                }
                return;
            }
            if (admission == net.syncmaterial.syncmaterial.server.runtime.PendingProjectSubscriptions.Admission.NEW) {
                current.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                        "原理图尚未导入，将等待 30 秒；重复查询会刷新等待时间"));
            }
        }));
    }

    public static void sendInitialData(MinecraftServer server, ServerPlayer player) {
        ServerRuntime runtime = ServerRuntimeRegistry.get(server);
        if (runtime != null) FoundationAreaNetworkAdapter.sendInitialData(server, runtime, player);
    }

    /** Tick-owned publication for protocol-5 views, separate from the legacy subscriber projection. */
    public static void broadcastProjectViews(MinecraftServer server, String projectId) {
        ServerRuntime runtime = ServerRuntimeRegistry.get(server);
        if (runtime != null && runtime.isOpen()) {
            FoundationProjectViewNetworkAdapter.broadcast(server, runtime, projectId);
        }
    }

    /** Re-checks expired waits before delivering or timing them out, never treating absence as deletion. */
    public static void tick(MinecraftServer server, ServerRuntime runtime) {
        if (runtime == null || !runtime.isOpen()) return;
        retrySnapshots(server, runtime);
        if (!delivery(runtime).materialExpiryTick()) return;
        for (var expiry : delivery(runtime).expireMaterials(System.nanoTime())) {
            var waiter = expiry.owner();
            String projectId = expiry.projectId();
            if (waiter.connection() != runtime.connection(waiter.playerId())) {
                delivery(runtime).cancelMaterialWait(waiter, projectId);
                continue;
            }
            var token = delivery(runtime).beginProject(waiter.playerId(), waiter.connection(), projectId, false);
            read(runtime, projectId).whenComplete((data, error) -> execute(server, runtime, () -> {
                ServerPlayer current = currentPlayer(server, runtime, waiter.playerId(), waiter.connection());
                if (current == null || !delivery(runtime).isMaterialPending(
                        waiter.playerId(), waiter.connection(), projectId)) return;
                if (error != null) {
                    if (delivery(runtime).acceptPendingProject(token)) {
                        failed(current, error);
                        delivery(runtime).forgetProject(waiter.playerId(), waiter.connection(), projectId);
                    }
                    return;
                }
                if (data.isPresent()) {
                    if (!delivery(runtime).acceptProject(token)) return;
                    runtime.subscribe(waiter.playerId(), projectId);
                    try {
                        deliverUpdate(runtime, current, data.get(), token);
                    } catch (IllegalArgumentException | StaleMaterialSnapshotException limit) {
                        failed(current, limit);
                    }
                    return;
                }
                if (!delivery(runtime).acceptPendingProject(token)) return;
                delivery(runtime).forgetProject(waiter.playerId(), waiter.connection(), projectId);
                current.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                        "原理图 " + projectId + " 等待导入已超过 30 秒，已取消等待"));
                FoundationAreaNetworkAdapter.refreshWarehouseAreas(server, runtime, current);
                FoundationAreaNetworkAdapter.sendWarehouseContainers(server, runtime, current);
            }));
        }
    }

    /** Explicit runtime close hook; delivery state must not depend on garbage collection. */
    public static void close(ServerRuntime runtime) {
        if (runtime != null) {
            DELIVERIES.remove(runtime);
            SNAPSHOT_RETRIES.remove(runtime);
        }
    }

    public static void onPlayerDisconnect(ServerRuntime runtime, UUID playerId) {
        delivery(runtime).disconnected(playerId, runtime.connection(playerId));
    }

    static synchronized FoundationDeliveryTracker delivery(ServerRuntime runtime) {
        return DELIVERIES.computeIfAbsent(runtime, ignored -> new FoundationDeliveryTracker());
    }

    static ServerPlayer currentPlayer(MinecraftServer server, ServerRuntime runtime, UUID playerId, long connection) {
        if (connection <= 0 || connection != runtime.connection(playerId)) return null;
        ServerPlayer player = server.getPlayerList().getPlayer(playerId);
        return player != null && player.connection != null && ProtocolHandshake.hasHandshaked(player) ? player : null;
    }

    static void execute(MinecraftServer server, ServerRuntime runtime, Runnable action) {
        if (!runtime.isOpen()) return;
        server.execute(() -> {
            if (!runtime.isOpen() || ServerRuntimeRegistry.get(server) != runtime) return;
            try {
                action.run();
            } catch (RuntimeException error) {
                SyncMaterial.LOGGER.error("Foundation 网络异步任务执行失败", error);
            }
        });
    }

    private static int checkedCount(long count) {
        if (count < 0 || count > Integer.MAX_VALUE) throw new MaterialCountRepresentationException(count);
        return (int) count;
    }

    static void send(ServerPlayer player, CustomPacketPayload packet) {
        if (player.connection != null && ProtocolHandshake.hasHandshaked(player)) ServerPlayNetworking.send(player, packet);
    }

    private static void failed(ServerPlayer player, Throwable error) {
        Throwable cause = error;
        while (cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof StaleMaterialSnapshotException) {
            if (player.connection != null) player.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                    "该原理图的材料统计已过期，服务端正在重新解析，请稍后重新打开材料清单"));
            return;
        }
        if (cause instanceof UnknownMaterialException unknown) {
            SyncMaterial.LOGGER.warn("实验后端材料清单包含未知材料: {}", unknown.itemId());
            if (player.connection != null) player.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                    "该原理图包含当前服务端无法识别的物品，材料清单未生成"));
            return;
        }
        if (cause instanceof MaterialCountRepresentationException unrepresentable) {
            SyncMaterial.LOGGER.warn("实验后端材料数量超出旧客户端可表示范围: {}", unrepresentable.count());
            if (player.connection != null) player.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                    "该原理图的材料数量超出旧客户端可表示范围，材料清单未生成"));
            return;
        }
        SyncMaterial.LOGGER.warn("实验后端请求失败", error);
        if (player.connection != null) player.sendSystemMessage(net.minecraft.network.chat.Component.literal("实验后端请求失败，请查看服务端日志"));
    }

    private static final class UnknownMaterialException extends IllegalArgumentException {
        private final String itemId;

        UnknownMaterialException(String itemId) {
            super("Unknown material: " + itemId);
            this.itemId = itemId;
        }

        String itemId() { return itemId; }
    }

    private static final class MaterialCountRepresentationException extends IllegalArgumentException {
        private final long count;

        MaterialCountRepresentationException(long count) {
            super("Legacy client cannot represent material count: " + count);
            this.count = count;
        }

        long count() { return count; }
    }

    /** 已提交材料快照与当前内容或解释不一致；旧数据不能冒充当前统计。 */
    private static final class StaleMaterialSnapshotException extends RuntimeException {
        StaleMaterialSnapshotException() {
            super("stale material snapshot", null, false, false);
        }
    }

    private record ProjectData(ProjectProgressRead progress,
                               net.syncmaterial.syncmaterial.core.TeamState team, long teamSequence) {
        ProjectSnapshot project() { return progress.state().project(); }
        List<ClaimSnapshot> claims() { return progress.state().claims(); }
        AreaInventoryView inventory() { return progress.state().inventory(); }
    }
}
