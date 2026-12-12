package net.syncmaterial.syncmaterial.network;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import com.mojang.authlib.GameProfile;

import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;

/** 无后端依赖的离线连接夹具，只模拟 server、在线玩家与主线程调度。 */
final class NetworkConnectionTestSupport implements AutoCloseable {
    final MinecraftServer server;
    final ServerLevel level;
    final PlayerList playerList;
    final ServerPlayer player;
    final AtomicBoolean deferServerExecution = new AtomicBoolean(false);
    private final List<Runnable> queuedServerTasks = new ArrayList<>();

    NetworkConnectionTestSupport(String playerName) {
        server = mock(MinecraftServer.class);
        level = mock(ServerLevel.class);
        playerList = mock(PlayerList.class);
        player = mock(ServerPlayer.class);

        UUID playerId = UUID.randomUUID();
        when(player.getGameProfile()).thenReturn(new GameProfile(playerId, playerName));
        when(player.getName()).thenReturn(Component.literal(playerName));
        when(player.getUUID()).thenReturn(playerId);
        when(player.level()).thenReturn(level);
        when(level.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        when(level.getServer()).thenReturn(server);
        when(server.getPlayerList()).thenReturn(playerList);
        when(playerList.getPlayers()).thenReturn(List.of(player));
        when(playerList.getPlayer(any(UUID.class))).thenAnswer(inv -> {
            UUID id = inv.getArgument(0);
            return player.getUUID().equals(id) ? player : null;
        });
        player.connection = mock(ServerGamePacketListenerImpl.class);

        // MinecraftServer.execute 默认同步执行，也可显式排队验证连接代次围栏。
        doAnswer(inv -> {
            Runnable task = inv.getArgument(0);
            if (deferServerExecution.get()) {
                queuedServerTasks.add(task);
            } else {
                task.run();
            }
            return CompletableFuture.completedFuture(null);
        }).when(server).execute(any(Runnable.class));

        ProtocolHandshake.registerServer(server);
    }

    void flushQueuedServerTasks() {
        List<Runnable> copy = List.copyOf(queuedServerTasks);
        queuedServerTasks.clear();
        for (Runnable task : copy) {
            task.run();
        }
    }

    @Override
    public void close() {
        queuedServerTasks.clear();
        ProtocolHandshake.clear(server);
    }
}
