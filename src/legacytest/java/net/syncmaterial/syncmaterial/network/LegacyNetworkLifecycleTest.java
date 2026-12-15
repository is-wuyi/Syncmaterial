package net.syncmaterial.syncmaterial.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class LegacyNetworkLifecycleTest {
    @BeforeAll
    static void setup() {
        LegacyNetworkTestSupport.bootstrap();
    }

    @Test
    void productionRegistrationInstallsHelloAndLegacyBusinessOnlyOnce() {
        try (MockedStatic<ServerPlayNetworking> networking = mockStatic(ServerPlayNetworking.class);
             MockedStatic<SyncMaterial> syncMaterial = mockStatic(SyncMaterial.class)) {
            syncMaterial.when(SyncMaterial::getModVersion).thenReturn("test");
            var disconnectRegistrations = new java.util.concurrent.atomic.AtomicInteger();

            NetworkLifecycle.register(LegacyNetworkAdapter.backend(),
                    callback -> disconnectRegistrations.incrementAndGet());
            NetworkLifecycle.register(LegacyNetworkAdapter.backend(),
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
    void foundationDisconnectKeepsLegacyFallbackOrderAndOriginalIdentity() {
        try (var support = new LegacyNetworkTestSupport("Player1")) {
            NetworkLifecycle.useBackendForTests(
                    FoundationNetworkAdapter.backend(), LegacyNetworkAdapter.backend());
            try (MockedStatic<ServerRuntimeRegistry> runtimes = mockStatic(ServerRuntimeRegistry.class);
                 MockedStatic<LegacyServerRegistry> legacy = mockStatic(LegacyServerRegistry.class);
                 MockedStatic<FoundationNetworkAdapter> foundation = mockStatic(FoundationNetworkAdapter.class)) {
                ServerRuntime runtime = mock(ServerRuntime.class);
                runtimes.when(() -> ServerRuntimeRegistry.get(support.server)).thenReturn(runtime);
                legacy.when(() -> LegacyServerRegistry.get(support.server))
                        .thenAnswer(invocation -> support.installed.get());
                var playerId = support.player.getUUID();
                Object originalConnection = support.player.connection;
                support.handshake();
                assertTrue(ProtocolHandshake.hasHandshaked(support.player));
                List<String> actions = new ArrayList<>();
                foundation.when(() -> FoundationNetworkAdapter.onPlayerDisconnect(runtime, playerId))
                        .thenAnswer(invocation -> {
                            assertTrue(ProtocolHandshake.hasHandshaked(support.player));
                            actions.add("foundation-adapter");
                            return null;
                        });
                doAnswer(invocation -> {
                    assertTrue(ProtocolHandshake.hasHandshaked(support.player));
                    actions.add("foundation-runtime");
                    return null;
                }).when(runtime).disconnected(playerId, originalConnection);
                doAnswer(invocation -> {
                    assertTrue(ProtocolHandshake.hasHandshaked(support.player));
                    actions.add("legacy-fallback");
                    return null;
                }).when(support.owner).disconnectInventory(playerId, originalConnection);

                NetworkLifecycle.onPlayerDisconnect(support.player);

                assertEquals(List.of("foundation-adapter", "foundation-runtime", "legacy-fallback"),
                        actions);
                assertFalse(ProtocolHandshake.hasHandshaked(support.player));
            }
        }
    }

    @Test
    void legacySelectionDoesNotCleanTwice() {
        try (var support = new LegacyNetworkTestSupport("Player1");
             MockedStatic<LegacyServerRegistry> legacy = mockStatic(LegacyServerRegistry.class)) {
            legacy.when(() -> LegacyServerRegistry.get(support.server))
                    .thenAnswer(invocation -> support.installed.get());
            NetworkLifecycle.useBackendForTests(LegacyNetworkAdapter.backend());

            NetworkLifecycle.onPlayerDisconnect(support.player);

            verify(support.owner, times(1)).disconnectInventory(
                    support.player.getUUID(), support.player.connection);
            verify(support.staging, times(1)).unsubscribeAll(support.player);
        }
    }
}
