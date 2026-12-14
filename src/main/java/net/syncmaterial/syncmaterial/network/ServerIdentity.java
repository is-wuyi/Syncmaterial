package net.syncmaterial.syncmaterial.network;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** 双后端共用的玩家、服务器与原始连接身份判定。 */
final class ServerIdentity {
    private ServerIdentity() {
    }

    static MinecraftServer serverOf(ServerPlayer player) {
        return ProtocolHandshake.getServer(player);
    }

    static boolean isConnectedTo(MinecraftServer server, ServerPlayer player) {
        if (server == null || player == null || player.connection == null
                || serverOf(player) != server) {
            return false;
        }
        var playerList = server.getPlayerList();
        return playerList != null && playerList.getPlayer(player.getUUID()) == player;
    }

    static boolean hasConnection(ServerPlayer player, Object connection) {
        return player != null && connection != null && player.connection == connection;
    }
}
