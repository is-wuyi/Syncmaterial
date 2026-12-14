package net.syncmaterial.syncmaterial.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class LegacyNetworkAdapterDisconnectTest {
    @BeforeAll
    static void setup() {
        LegacyNetworkTestSupport.bootstrap();
    }

    @Test
    void queuedDisconnectCannotTouchReplacementOwner() {
        try (var support = new LegacyNetworkTestSupport("Player1");
             MockedStatic<LegacyServerRegistry> registry = mockStatic(LegacyServerRegistry.class)) {
            registry.when(() -> LegacyServerRegistry.get(support.server))
                    .thenAnswer(invocation -> support.installed.get());
            support.deferOwnerExecution.set(true);
            Object originalConnection = support.player.connection;
            LegacyServerContext replacement = mock(LegacyServerContext.class);

            LegacyNetworkAdapter.onPlayerDisconnect(support.server, support.player, originalConnection);
            support.closeOwnerAndInstall(replacement);
            support.flushQueued();

            verify(support.owner, never()).disconnectInventory(any(), any());
            verify(support.staging, never()).unsubscribeAll(any());
            verify(replacement, never()).disconnectInventory(any(), any());
        }
    }

    @Test
    void oldPlayerDisconnectLeavesReplacementClaimEpochsIntact() {
        try (var support = new LegacyNetworkTestSupport("Player1");
             MockedStatic<LegacyServerRegistry> registry = mockStatic(LegacyServerRegistry.class)) {
            registry.when(() -> LegacyServerRegistry.get(support.server)).thenReturn(support.owner);
            var playerId = support.player.getUUID();
            ServerPlayer replacement = mock(ServerPlayer.class);
            when(support.playerList.getPlayer(playerId)).thenReturn(replacement);
            String claimKey = "Player1\u0000project\u00001";
            support.claimEpochs.put(claimKey, 123L);
            Object originalConnection = support.player.connection;

            LegacyNetworkAdapter.onPlayerDisconnect(support.server, support.player, originalConnection);

            assertEquals(123L, support.claimEpochs.get(claimKey));
            verify(support.owner, never()).clearPlayerClaimEpochs(any());
            verify(support.staging).unsubscribeAll(support.player);
            verify(support.owner).disconnectInventory(playerId, originalConnection);
        }
    }

    @Test
    void queuedDisconnectLeavesSamePlayerReplacementConnectionSubscriptionsIntact() {
        try (var support = new LegacyNetworkTestSupport("Player1");
             MockedStatic<LegacyServerRegistry> registry = mockStatic(LegacyServerRegistry.class)) {
            registry.when(() -> LegacyServerRegistry.get(support.server)).thenReturn(support.owner);
            var playerId = support.player.getUUID();
            String claimKey = "Player1\u0000project\u00001";
            support.claimEpochs.put(claimKey, 123L);
            Object originalConnection = support.player.connection;
            support.deferOwnerExecution.set(true);

            LegacyNetworkAdapter.onPlayerDisconnect(support.server, support.player, originalConnection);
            support.player.connection = mock(ServerGamePacketListenerImpl.class);
            support.flushQueued();

            assertEquals(123L, support.claimEpochs.get(claimKey));
            verify(support.owner, never()).clearPlayerClaimEpochs(any());
            verify(support.staging, never()).unsubscribeAll(any());
            verify(support.owner).disconnectInventory(playerId, originalConnection);
        }
    }
}
