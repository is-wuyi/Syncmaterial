package net.syncmaterial.syncmaterial.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mojang.authlib.GameProfile;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class NetworkLifecycleTest {
    @BeforeAll
    static void setup() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        net.syncmaterial.syncmaterial.TestGameBootstrap.bindDataComponents();
    }

    @Test
    void productionRegistrationInstallsHelloAndFoundationBusinessOnlyOnce() {
        try (MockedStatic<ServerPlayNetworking> networking = mockStatic(ServerPlayNetworking.class);
             MockedStatic<SyncMaterial> syncMaterial = mockStatic(SyncMaterial.class)) {
            syncMaterial.when(SyncMaterial::getModVersion).thenReturn("test");
            var disconnectRegistrations = new java.util.concurrent.atomic.AtomicInteger();

            NetworkLifecycle.register(FoundationNetworkAdapter.backend(),
                    callback -> disconnectRegistrations.incrementAndGet());
            NetworkLifecycle.register(FoundationNetworkAdapter.backend(),
                    callback -> disconnectRegistrations.incrementAndGet());

            assertEquals(1, disconnectRegistrations.get());
            networking.verify(() -> ServerPlayNetworking.registerGlobalReceiver(any(), any()), times(16));
            networking.verify(() -> ServerPlayNetworking.registerGlobalReceiver(
                    eq(HelloC2SPacket.ID), any()), times(1));
            networking.verify(() -> ServerPlayNetworking.registerGlobalReceiver(
                    eq(MaterialStatsRequestC2SPacket.ID), any()), times(1));
        }
    }

    @Test
    void oldFoundationDisconnectCannotClearReplacementConnection() {
        withFoundationBackend(() -> {
            try (NetworkConnectionTestSupport connection = new NetworkConnectionTestSupport("Player1");
                 MockedStatic<ServerRuntimeRegistry> runtimes = mockStatic(ServerRuntimeRegistry.class);
                 MockedStatic<FoundationNetworkAdapter> foundation = mockStatic(FoundationNetworkAdapter.class)) {
                ServerRuntime runtime = mock(ServerRuntime.class);
                runtimes.when(() -> ServerRuntimeRegistry.get(connection.server)).thenReturn(runtime);
                var playerId = connection.player.getUUID();

                ServerPlayer replacement = mock(ServerPlayer.class);
                when(replacement.getGameProfile()).thenReturn(new GameProfile(playerId, "Player1"));
                when(replacement.getName()).thenReturn(Component.literal("Player1"));
                when(replacement.getUUID()).thenReturn(playerId);
                when(replacement.level()).thenReturn(connection.level);
                replacement.connection = mock(net.minecraft.server.network.ServerGamePacketListenerImpl.class);
                when(connection.playerList.getPlayer(playerId)).thenReturn(replacement);
                assertTrue(ProtocolHandshake.recordHandshake(
                        connection.server, replacement, ProtocolVersion.CURRENT, "new"));

                NetworkLifecycle.onPlayerDisconnect(connection.player);

                verify(runtime, never()).disconnected(any(), any());
                foundation.verify(() -> FoundationNetworkAdapter.onPlayerDisconnect(any(), any()), never());
                assertEquals(ProtocolVersion.CURRENT, ProtocolHandshake.getVersion(replacement));
            }
        });
    }

    @Test
    void foundationDisconnectCleansBackendBeforeRemovingOriginalHandshake() {
        withFoundationBackend(() -> {
            try (NetworkConnectionTestSupport connection = new NetworkConnectionTestSupport("Player1");
                 MockedStatic<ServerRuntimeRegistry> runtimes = mockStatic(ServerRuntimeRegistry.class);
                 MockedStatic<FoundationNetworkAdapter> foundation = mockStatic(FoundationNetworkAdapter.class)) {
                ServerRuntime runtime = mock(ServerRuntime.class);
                runtimes.when(() -> ServerRuntimeRegistry.get(connection.server)).thenReturn(runtime);
                var playerId = connection.player.getUUID();
                Object originalConnection = connection.player.connection;
                assertTrue(ProtocolHandshake.recordHandshake(
                        connection.server, connection.player, ProtocolVersion.CURRENT, "test"));
                List<String> actions = new ArrayList<>();
                foundation.when(() -> FoundationNetworkAdapter.onPlayerDisconnect(runtime, playerId))
                        .thenAnswer(invocation -> {
                            assertTrue(ProtocolHandshake.hasHandshaked(connection.player));
                            actions.add("adapter");
                            return null;
                        });
                doAnswer(invocation -> {
                    assertTrue(ProtocolHandshake.hasHandshaked(connection.player));
                    actions.add("runtime");
                    return null;
                }).when(runtime).disconnected(playerId, originalConnection);

                NetworkLifecycle.onPlayerDisconnect(connection.player);

                assertEquals(List.of("adapter", "runtime"), actions);
                assertFalse(ProtocolHandshake.hasHandshaked(connection.player));
            }
        });
    }

    @Test
    void missingFoundationRuntimeDoesNotHandshakeOrSend() {
        withFoundationBackend(() -> {
            try (NetworkConnectionTestSupport connection = new NetworkConnectionTestSupport("Player1");
                 MockedStatic<ServerRuntimeRegistry> runtimes = mockStatic(ServerRuntimeRegistry.class);
                 MockedStatic<ServerPlayNetworking> networking = mockStatic(ServerPlayNetworking.class)) {
                runtimes.when(() -> ServerRuntimeRegistry.get(connection.server)).thenReturn(null);

                NetworkLifecycle.handleHello(hello(), context(connection));

                assertFalse(ProtocolHandshake.hasHandshaked(connection.player));
                networking.verify(() -> ServerPlayNetworking.send(any(), any()), never());
            }
        });
    }

    @Test
    void acceptedFoundationHelloConnectsOriginalRuntimeAndThenSendsInitialData() {
        withFoundationBackend(() -> {
            try (NetworkConnectionTestSupport connection = new NetworkConnectionTestSupport("Player1");
                 MockedStatic<ServerRuntimeRegistry> runtimes = mockStatic(ServerRuntimeRegistry.class);
                 MockedStatic<FoundationNetworkAdapter> foundation = mockStatic(FoundationNetworkAdapter.class);
                 MockedStatic<ServerPlayNetworking> networking = mockStatic(ServerPlayNetworking.class);
                 MockedStatic<SyncMaterial> syncMaterial = mockStatic(SyncMaterial.class)) {
                ServerRuntime runtime = mock(ServerRuntime.class);
                when(runtime.isOpen()).thenReturn(true);
                runtimes.when(() -> ServerRuntimeRegistry.get(connection.server)).thenReturn(runtime);
                syncMaterial.when(SyncMaterial::getModVersion).thenReturn("test");
                var playerId = connection.player.getUUID();
                Object originalConnection = connection.player.connection;
                List<String> actions = new ArrayList<>();
                doAnswer(invocation -> {
                    assertTrue(ProtocolHandshake.hasHandshaked(connection.player));
                    actions.add("connected");
                    return null;
                }).when(runtime).connected(playerId, originalConnection);
                foundation.when(() -> FoundationNetworkAdapter.sendInitialData(connection.server, connection.player))
                        .thenAnswer(invocation -> {
                            actions.add("initial");
                            return null;
                        });

                NetworkLifecycle.handleHello(hello(), context(connection));

                assertEquals(List.of("connected", "initial"), actions);
                networking.verify(() -> ServerPlayNetworking.send(eq(connection.player), any(HelloS2CPacket.class)));
            }
        });
    }

    @Test
    void queuedHelloCannotConnectReplacementRuntime() {
        withFoundationBackend(() -> {
            try (NetworkConnectionTestSupport connection = new NetworkConnectionTestSupport("Player1");
                 MockedStatic<ServerRuntimeRegistry> runtimes = mockStatic(ServerRuntimeRegistry.class);
                 MockedStatic<ServerPlayNetworking> networking = mockStatic(ServerPlayNetworking.class)) {
                ServerRuntime original = mock(ServerRuntime.class);
                ServerRuntime replacement = mock(ServerRuntime.class);
                when(original.isOpen()).thenReturn(true);
                runtimes.when(() -> ServerRuntimeRegistry.get(connection.server)).thenReturn(original);
                connection.deferServerExecution.set(true);

                NetworkLifecycle.handleHello(hello(), context(connection));
                runtimes.when(() -> ServerRuntimeRegistry.get(connection.server)).thenReturn(replacement);
                connection.flushQueuedServerTasks();

                assertFalse(ProtocolHandshake.hasHandshaked(connection.player));
                verify(original, never()).connected(any(), any());
                verify(replacement, never()).connected(any(), any());
                networking.verify(() -> ServerPlayNetworking.send(any(), any()), never());
            }
        });
    }

    private static HelloC2SPacket hello() {
        return new HelloC2SPacket(ProtocolVersion.CURRENT, "test");
    }

    private static ServerPlayNetworking.Context context(NetworkConnectionTestSupport connection) {
        var context = mock(ServerPlayNetworking.Context.class);
        when(context.server()).thenReturn(connection.server);
        when(context.player()).thenReturn(connection.player);
        return context;
    }

    private static void withFoundationBackend(Runnable action) {
        NetworkLifecycle.useBackendForTests(FoundationNetworkAdapter.backend());
        action.run();
    }
}
