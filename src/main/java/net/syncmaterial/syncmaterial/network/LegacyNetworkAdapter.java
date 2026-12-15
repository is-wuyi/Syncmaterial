package net.syncmaterial.syncmaterial.network;

import java.sql.SQLException;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.server.StagingAreaManager;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;

/** legacy 的 15 个业务 C2S 入口；业务实现仍由原 handler 持有。 */
public final class LegacyNetworkAdapter {
    private static final NetworkBackend BACKEND = new NetworkBackend() {
        @Override
        public void register() {
            LegacyNetworkAdapter.register();
        }

        @Override
        public HelloSession captureHello(MinecraftServer server) {
            LegacyServerContext owner = LegacyServerRegistry.get(server);
            if (owner == null) return null;
            return new HelloSession() {
                @Override
                public boolean isCurrent(ServerPlayer player) {
                    return LegacyServerRegistry.get(server) == owner
                            && owner.isOpen()
                            && owner.isConnected(player);
                }

                @Override
                public void accepted(ServerPlayer player, Object connection) {
                    LegacyNetworkAdapter.sendInitialData(owner, player);
                }
            };
        }

        @Override
        public void onPlayerDisconnect(MinecraftServer server, ServerPlayer player, Object connection) {
            LegacyNetworkAdapter.onPlayerDisconnect(server, player, connection);
        }
    };

    private LegacyNetworkAdapter() {
    }

    public static NetworkBackend backend() {
        return BACKEND;
    }

    static void register() {
        ServerPlayNetworking.registerGlobalReceiver(MaterialStatsRequestC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = context.server();
            if (!NetworkValidation.validateHandshakedPlayer(player)
                    || !NetworkValidation.validateSchematicId(payload.schematicId())) return;

            LegacyNetworkDispatch.dispatch(context, owner ->
                    ModNetworkHandler.handleMaterialStatsRequest(owner, payload, player, server));
        });

        ServerPlayNetworking.registerGlobalReceiver(JoinCollaborationC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = context.server();
            if (!NetworkValidation.validateHandshakedPlayer(player)
                    || !NetworkValidation.validateSchematicId(payload.schematicId())
                    || !NetworkValidation.validateMaterialId(payload.materialId())) return;

            LegacyNetworkDispatch.dispatch(context, owner ->
                    ModNetworkHandler.handleJoinCollaboration(owner, payload, player, server));
        });

        ServerPlayNetworking.registerGlobalReceiver(LeaveCollaborationC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = context.server();
            if (!NetworkValidation.validateHandshakedPlayer(player)
                    || !NetworkValidation.validateSchematicId(payload.schematicId())
                    || !NetworkValidation.validateMaterialId(payload.materialId())) return;

            LegacyNetworkDispatch.dispatch(context, owner ->
                    ModNetworkHandler.handleLeaveCollaboration(owner, payload, player, server));
        });

        ServerPlayNetworking.registerGlobalReceiver(InventoryUpdateC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = context.server();
            if (!NetworkValidation.validateHandshakedPlayer(player)
                    || !NetworkValidation.validateSchematicId(payload.schematicId())
                    || !NetworkValidation.validateMaterialId(payload.materialId())
                    || !NetworkValidation.validateCount(payload.count())) return;

            LegacyNetworkDispatch.dispatch(context, owner ->
                    ModNetworkHandler.handleContainerUpdate(owner, payload, player, server));
        });

        ServerPlayNetworking.registerGlobalReceiver(QueryMaterialStatusC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            if (!NetworkValidation.validateHandshakedPlayer(player)
                    || !NetworkValidation.validateSchematicId(payload.schematicId())) return;

            LegacyNetworkDispatch.dispatch(context, owner ->
                    ModNetworkHandler.handleQueryMaterialStatus(owner, payload, player));
        });

        ServerPlayNetworking.registerGlobalReceiver(MaterialListCloseC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            if (!NetworkValidation.validateHandshakedPlayer(player)
                    || !NetworkValidation.validateSchematicId(payload.schematicId())) return;

            LegacyNetworkDispatch.dispatch(context, owner ->
                    ModNetworkHandler.handleMaterialListClose(owner, payload, player));
        });

        ServerPlayNetworking.registerGlobalReceiver(StagingAreaConfigC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = context.server();
            if (!NetworkValidation.validateHandshakedPlayer(player)
                    || !NetworkValidation.validateStagingAction(payload.action())) return;
            if (!NetworkValidation.isGlobalWarehouseAction(payload.action())
                    && !NetworkValidation.validateSchematicId(payload.schematicId())) return;

            LegacyNetworkDispatch.dispatch(context, owner ->
                    ModNetworkHandler.handleStagingAreaConfig(owner, payload, player, server));
        });

        ServerPlayNetworking.registerGlobalReceiver(RescanStagingAreaC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = context.server();
            if (!NetworkValidation.validateHandshakedPlayer(player)) return;

            LegacyNetworkDispatch.dispatch(context, owner ->
                    ModNetworkHandler.handleRescanStagingArea(owner, payload, player, server));
        });

        registerPhase4Handlers();

        ServerPlayNetworking.registerGlobalReceiver(WarehouseContainerRequestC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            if (!NetworkValidation.validateHandshakedPlayer(player)
                    || !NetworkValidation.validateSchematicId(payload.schematicId())) return;

            LegacyNetworkDispatch.dispatch(context, owner ->
                    ModNetworkHandler.handleWarehouseContainerRequest(owner, payload, player));
        });

        ServerPlayNetworking.registerGlobalReceiver(ProjectViewCommandC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            if (player == null || !ProtocolHandshake.supports(player,
                    ProtocolVersion.SCOPED_PROJECT_VIEWS)) return;
            Object connection = player.connection;
            MinecraftServer server = context.server();
            LegacyNetworkDispatch.dispatch(context, owner ->
                    ModNetworkHandler.handleProjectViewCommand(owner, payload, player, connection, server));
        });
    }

    static void registerPhase4Handlers() {
        ServerPlayNetworking.registerGlobalReceiver(OwnerActionC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = context.server();
            if (!NetworkValidation.validateHandshakedPlayer(player)
                    || !NetworkValidation.validateSchematicId(payload.schematicId())) return;
            LegacyNetworkDispatch.dispatch(context, owner ->
                    Phase4Handler.handleOwnerAction(owner, payload, player, server));
        });

        ServerPlayNetworking.registerGlobalReceiver(BatchAssignC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = context.server();
            if (!NetworkValidation.validateHandshakedPlayer(player)
                    || !NetworkValidation.validateSchematicId(payload.schematicId())) return;
            LegacyNetworkDispatch.dispatch(context, owner ->
                    Phase4Handler.handleBatchAssign(owner, payload, player, server));
        });

        ServerPlayNetworking.registerGlobalReceiver(KickFromMaterialC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = context.server();
            if (!NetworkValidation.validateHandshakedPlayer(player)
                    || !NetworkValidation.validateSchematicId(payload.schematicId())) return;
            LegacyNetworkDispatch.dispatch(context, owner ->
                    Phase4Handler.handleKickFromMaterial(owner, payload, player, server));
        });

        ServerPlayNetworking.registerGlobalReceiver(PlayerListRequestC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            MinecraftServer server = context.server();
            if (!NetworkValidation.validateHandshakedPlayer(player)
                    || !NetworkValidation.validateSchematicId(payload.schematicId())) return;
            LegacyNetworkDispatch.dispatch(context, owner ->
                    Phase4Handler.handlePlayerListRequest(owner, payload, player, server));
        });

        ServerPlayNetworking.registerGlobalReceiver(TeamCommandC2SPacket.ID, (payload, context) -> {
            ServerPlayer player = context.player();
            if (!ProtocolHandshake.supports(player, ProtocolVersion.SCOPED_TEAM_MANAGEMENT)) return;
            LegacyNetworkDispatch.dispatch(context, owner ->
                    Phase4Handler.handleTeamCommand(owner, payload.command(), player, context.server()));
        });
    }

    /** 握手通过后推送该上下文中的备货区与全局仓库，仅在原连接仍有效时调用。 */
    static void sendInitialData(LegacyServerContext owner, ServerPlayer player) {
        StagingAreaManager manager = owner.staging();
        if (manager == null || !owner.isConnected(player)) return;

        try {
            for (var entry : owner.placementNames().entrySet()) {
                String schematicId = entry.getKey();
                var areas = manager.getStagingAreas(schematicId);
                if (areas.isEmpty()) continue;

                ServerPlayNetworking.send(player, new StagingAreaConfigResponseS2CPacket(
                        "LIST", schematicId, lookupSchematicName(owner, schematicId), true, "",
                        StagingAreaManager.buildAreaInfos(areas)));
            }
            ModNetworkHandler.sendWarehouseAreasTo(owner, player);
        } catch (Exception error) {
            SyncMaterial.LOGGER.error("握手后推送初始数据失败", error);
        }
    }

    /** 回收原连接的 legacy 状态，不清除替换连接的认领与团队请求。 */
    static void onPlayerDisconnect(MinecraftServer server, ServerPlayer player, Object connection) {
        LegacyServerContext owner = LegacyServerRegistry.get(server);
        if (owner == null) return;

        owner.execute(() -> {
            if (LegacyServerRegistry.get(server) != owner) return;
            var current = server.getPlayerList().getPlayer(player.getUUID());
            boolean samePlayer = current == null || current == player;
            boolean sameConnection = player.connection == connection || player.connection == null;
            boolean clearSubscriptions = !samePlayer || sameConnection;
            if (clearSubscriptions) owner.subscriptions().forgetPlayer(player);
            if (owner.projectViews() != null) {
                owner.projectViews().disconnected(player, connection);
            }
            owner.disconnectInventory(player.getUUID(), connection);
            if (samePlayer && sameConnection) {
                owner.clearPlayerClaimEpochs(player.getName().getString());
                owner.teamRequests().disconnected(player.getUUID());
            }
            var manager = owner.staging();
            if (clearSubscriptions && manager != null) manager.unsubscribeAll(player);
        });
    }

    private static String lookupSchematicName(LegacyServerContext owner, String schematicId) {
        var database = owner.database();
        if (database == null) return "";

        try (var rows = database.executeQuery("SELECT name FROM schematics WHERE id = ?", schematicId)) {
            if (rows.next()) {
                String name = rows.getString("name");
                return name != null ? name : "";
            }
        } catch (SQLException | RuntimeException ignored) {
            // 名称仅用于界面展示，取不到就留空，不影响备货区数据本身。
        }
        return "";
    }
}
