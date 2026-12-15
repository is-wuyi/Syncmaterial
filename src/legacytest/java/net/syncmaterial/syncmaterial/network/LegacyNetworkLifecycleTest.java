package net.syncmaterial.syncmaterial.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;

import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.syncmaterial.syncmaterial.SyncMaterial;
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
}
