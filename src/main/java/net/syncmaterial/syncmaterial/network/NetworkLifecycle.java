package net.syncmaterial.syncmaterial.network;

import java.util.concurrent.atomic.AtomicBoolean;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;
import net.syncmaterial.syncmaterial.server.runtime.BackendMode;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/** 全进程一次的 Hello／断线注册，以及后端选择；业务 receiver 不属于这里。 */
public final class NetworkLifecycle {
    private static final AtomicBoolean REGISTERED = new AtomicBoolean();

    private NetworkLifecycle() {
    }

    public static void register() {
        register(ServerPlayConnectionEvents.DISCONNECT::register);
    }

    static void register(java.util.function.Consumer<ServerPlayConnectionEvents.Disconnect> disconnectRegistration) {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        registerHandshakeReceiver();
        disconnectRegistration.accept((handler, server) -> onPlayerDisconnect(handler.player));
        if (BackendMode.isFoundationEnabled()) {
            FoundationNetworkAdapter.register();
        } else {
            LegacyNetworkAdapter.register();
        }
    }

    /** 握手记录只能落在准入时捕获的 server 后端，后端缺失时不回退。 */
    static void registerHandshakeReceiver() {
        ServerPlayNetworking.registerGlobalReceiver(HelloC2SPacket.ID, NetworkLifecycle::handleHello);
        SyncMaterial.LOGGER.info("版本握手接收器已注册，服务端协议版本 {}（mod 版本 {}）",
                ProtocolVersion.CURRENT, SyncMaterial.getModVersion());
    }

    /** 测试捕获 receiver 的入口，不重置生产静态状态。 */
    static void registerLegacyReceiversForTests() {
        registerHandshakeReceiver();
        LegacyNetworkAdapter.register();
    }

    static void handleHello(HelloC2SPacket payload, ServerPlayNetworking.Context context) {
        ServerPlayer player = context.player();
        MinecraftServer server = context.server();
        if (!NetworkValidation.validatePlayer(player) || server == null) return;

        // 先捕获该 server 当前的后端；Foundation 缺 runtime 时不回退 legacy。
        var registeredRuntime = ServerRuntimeRegistry.get(server);
        var runtime = registeredRuntime != null && registeredRuntime.isOpen() ? registeredRuntime : null;
        LegacyServerContext owner = LegacyServerRegistry.get(server);
        if (runtime == null && (BackendMode.isFoundationEnabled() || owner == null)) {
            return;
        }
        if (!ServerIdentity.isConnectedTo(server, player)) {
            return;
        }

        Object connection = player.connection;
        server.execute(() -> {
            if (!ServerIdentity.hasConnection(player, connection)) return;

            if (runtime != null) {
                if (ServerRuntimeRegistry.get(server) != runtime
                        || !runtime.isOpen()
                        || !ServerIdentity.isConnectedTo(server, player)) {
                    return;
                }
                boolean accepted = ProtocolHandshake.recordHandshake(
                        server, player, payload.protocolVersion(), payload.modVersion());
                ServerPlayNetworking.send(player, new HelloS2CPacket(
                        ProtocolVersion.CURRENT, SyncMaterial.getModVersion(), accepted));
                if (accepted) {
                    runtime.connected(player.getUUID(), connection);
                    FoundationNetworkAdapter.sendInitialData(server, player);
                }
                return;
            }

            // 原上下文必须仍是该 server 的登记上下文，且玩家仍持有原始连接。
            if (LegacyServerRegistry.get(server) != owner
                    || !owner.isOpen()
                    || !owner.isConnected(player)) {
                return;
            }

            boolean accepted = ProtocolHandshake.recordHandshake(
                    server, player, payload.protocolVersion(), payload.modVersion());
            ServerPlayNetworking.send(player, new HelloS2CPacket(
                    ProtocolVersion.CURRENT, SyncMaterial.getModVersion(), accepted));
            if (accepted) {
                LegacyNetworkAdapter.sendInitialData(owner, player);
            }
        });
    }

    /** 清理原连接的后端状态；同一 UUID 的替换连接不得被旧回调擦除。 */
    public static void onPlayerDisconnect(ServerPlayer player) {
        if (player == null) return;

        MinecraftServer server = ServerIdentity.serverOf(player);
        if (server == null) {
            ProtocolHandshake.remove(player);
            return;
        }

        Object connection = player.connection;
        if (BackendMode.isFoundationEnabled()) {
            var runtime = ServerRuntimeRegistry.get(server);
            var current = server.getPlayerList().getPlayer(player.getUUID());
            if (runtime != null && (current == null || current == player)) {
                FoundationNetworkAdapter.onPlayerDisconnect(runtime, player.getUUID());
                runtime.disconnected(player.getUUID(), connection);
            }
        }

        LegacyNetworkAdapter.onPlayerDisconnect(server, player, connection);
        ProtocolHandshake.remove(player, connection);
    }
}
