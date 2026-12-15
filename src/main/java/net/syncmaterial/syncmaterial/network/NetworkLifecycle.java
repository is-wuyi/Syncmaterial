package net.syncmaterial.syncmaterial.network;

import java.util.concurrent.atomic.AtomicBoolean;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.syncmaterial.syncmaterial.SyncMaterial;

/** 全进程一次的 Hello／断线注册；具体后端由组合根通过 port 注入。 */
public final class NetworkLifecycle {
    private static final AtomicBoolean REGISTERED = new AtomicBoolean();
    private static NetworkBackend backend;
    private static NetworkBackend disconnectFallback;

    private NetworkLifecycle() {
    }

    public static void register(NetworkBackend selected) {
        register(selected, (NetworkBackend) null);
    }

    public static void register(NetworkBackend selected, NetworkBackend fallback) {
        register(selected, fallback, ServerPlayConnectionEvents.DISCONNECT::register);
    }

    public static void register() {
        register(ServerPlayConnectionEvents.DISCONNECT::register);
    }

    static void register(java.util.function.Consumer<ServerPlayConnectionEvents.Disconnect> disconnectRegistration) {
        register(backend, disconnectFallback, disconnectRegistration);
    }

    static void register(NetworkBackend selected,
                         java.util.function.Consumer<ServerPlayConnectionEvents.Disconnect> disconnectRegistration) {
        register(selected, null, disconnectRegistration);
    }

    static void register(NetworkBackend selected, NetworkBackend fallback,
                         java.util.function.Consumer<ServerPlayConnectionEvents.Disconnect> disconnectRegistration) {
        java.util.Objects.requireNonNull(selected, "Network backend has not been configured");
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        backend = selected;
        disconnectFallback = fallback == selected ? null : fallback;
        registerHandshakeReceiver();
        disconnectRegistration.accept((handler, server) -> onPlayerDisconnect(handler.player));
        selected.register();
    }

    static void useBackendForTests(NetworkBackend selected) {
        useBackendForTests(selected, null);
    }

    static void useBackendForTests(NetworkBackend selected, NetworkBackend fallback) {
        backend = java.util.Objects.requireNonNull(selected);
        disconnectFallback = fallback == selected ? null : fallback;
    }

    private static NetworkBackend selectedBackend() {
        return java.util.Objects.requireNonNull(backend, "Network backend has not been configured");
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
        selectedBackend().register();
    }

    static void handleHello(HelloC2SPacket payload, ServerPlayNetworking.Context context) {
        ServerPlayer player = context.player();
        MinecraftServer server = context.server();
        if (!NetworkValidation.validatePlayer(player) || server == null) return;

        NetworkBackend.HelloSession session = selectedBackend().captureHello(server);
        if (session == null) return;
        if (!ServerIdentity.isConnectedTo(server, player)) {
            return;
        }

        Object connection = player.connection;
        server.execute(() -> {
            if (!ServerIdentity.hasConnection(player, connection)) return;
            if (!session.isCurrent(player)) return;

            boolean accepted = ProtocolHandshake.recordHandshake(
                    server, player, payload.protocolVersion(), payload.modVersion());
            ServerPlayNetworking.send(player, new HelloS2CPacket(
                    ProtocolVersion.CURRENT, SyncMaterial.getModVersion(), accepted));
            if (accepted) {
                session.accepted(player, connection);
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
        NetworkBackend selected = selectedBackend();
        selected.onPlayerDisconnect(server, player, connection);
        if (disconnectFallback != null && disconnectFallback != selected) {
            disconnectFallback.onPlayerDisconnect(server, player, connection);
        }
        ProtocolHandshake.remove(player, connection);
    }
}
