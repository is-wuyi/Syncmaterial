package net.syncmaterial.syncmaterial.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.syncmaterial.syncmaterial.SyncMaterial;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

/** 公共测试只断言 Foundation 与生命周期，不加载 legacy 后端类型。 */
class NetworkSurfaceContractTest {
    private static final Set<CustomPacketPayload.Type<?>> BUSINESS_IDS = Set.of(
            MaterialStatsRequestC2SPacket.ID,
            MaterialListCloseC2SPacket.ID,
            JoinCollaborationC2SPacket.ID,
            LeaveCollaborationC2SPacket.ID,
            InventoryUpdateC2SPacket.ID,
            QueryMaterialStatusC2SPacket.ID,
            StagingAreaConfigC2SPacket.ID,
            RescanStagingAreaC2SPacket.ID,
            OwnerActionC2SPacket.ID,
            BatchAssignC2SPacket.ID,
            KickFromMaterialC2SPacket.ID,
            PlayerListRequestC2SPacket.ID,
            TeamCommandC2SPacket.ID,
            ProjectViewCommandC2SPacket.ID,
            WarehouseContainerRequestC2SPacket.ID);

    @BeforeAll
    static void setup() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        net.syncmaterial.syncmaterial.TestGameBootstrap.bindDataComponents();
    }

    @Test
    void foundationRegistersTheFifteenBusinessReceivers() {
        List<CustomPacketPayload.Type<?>> foundation = captureReceivers(FoundationNetworkAdapter::register);

        assertEquals(15, foundation.size());
        assertEquals(BUSINESS_IDS, Set.copyOf(foundation));
        assertFalse(BUSINESS_IDS.contains(HelloC2SPacket.ID));
    }

    @Test
    void helloIsOwnedByLifecycleRatherThanFoundationAdapter() {
        assertFalse(captureReceivers(FoundationNetworkAdapter::register).contains(HelloC2SPacket.ID));
        try (MockedStatic<SyncMaterial> syncMaterial = mockStatic(SyncMaterial.class)) {
            syncMaterial.when(SyncMaterial::getModVersion).thenReturn("test");
            assertEquals(List.of(HelloC2SPacket.ID),
                    captureReceivers(NetworkLifecycle::registerHandshakeReceiver));
        }
    }

    private static List<CustomPacketPayload.Type<?>> captureReceivers(Runnable registration) {
        List<CustomPacketPayload.Type<?>> registered = new ArrayList<>();
        try (MockedStatic<ServerPlayNetworking> networking = mockStatic(ServerPlayNetworking.class)) {
            networking.when(() -> ServerPlayNetworking.registerGlobalReceiver(any(), any()))
                    .thenAnswer(invocation -> {
                        registered.add(invocation.getArgument(0));
                        return true;
                    });
            registration.run();
        }
        return registered;
    }
}
