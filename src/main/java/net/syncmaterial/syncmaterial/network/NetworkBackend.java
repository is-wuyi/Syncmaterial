package net.syncmaterial.syncmaterial.network;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** 组合根注入的既有网络后端；协议协商与 Hello 回包仍由公共生命周期持有。 */
public interface NetworkBackend {
    void register();

    /** 捕获当前后端实例；返回 null 表示该后端尚未就绪，不能回退其他后端。 */
    HelloSession captureHello(MinecraftServer server);

    void onPlayerDisconnect(MinecraftServer server, ServerPlayer player, Object connection);

    interface HelloSession {
        /** 排队后复核捕获的后端、服务器与玩家连接仍然有效。 */
        boolean isCurrent(ServerPlayer player);

        /** 公共握手已接受且 Hello 回包已发送后，连接后端并推送初始数据。 */
        void accepted(ServerPlayer player, Object connection);
    }
}
