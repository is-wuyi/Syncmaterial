package net.syncmaterial.syncmaterial.client.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import net.syncmaterial.syncmaterial.client.PickupModeState;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.client.session.ClientConnectionSession;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.network.WarehouseContainerResponseS2CPacket;

/**
 * HUD 与仓库容器线框读取取货状态的回归：状态必须来自当前连接会话的
 * {@link PickupModeState}，无会话/重连后必须 fail-closed，不能沿用旧会话或另存一份。
 */
class MaterialListHudRendererTest {
    @AfterEach
    void tearDown() {
        ClientSessionManager.resetForTesting();
    }

    @Test
    void noSessionFailsClosedForHudAndContainerWireframe() {
        assertTrue(ClientSessionManager.current().isEmpty());
        assertFalse(MaterialListHudRenderer.sessionPickupMode(),
                "无会话时 HUD 必须按非取货模式渲染");
        assertNull(StagingAreaRenderer.pickupFilterItemIds(null),
                "无会话时容器线框不得按取货需求过滤");
    }

    @Test
    void hudAndContainerWireframeReadTheSameCurrentPickupState() {
        ClientConnectionSession first = ClientSessionManager.join(new Object(), payload -> {});
        first.pickup().setActive(true);
        first.pickup().recompute(List.of(new Snapshot("minecraft:stone", 3L, 0L, 0L, 3L, true)));

        assertEquals(Set.of("minecraft:stone"), first.pickup().getNeededItemIds());
        assertTrue(MaterialListHudRenderer.sessionPickupMode(),
                "HUD 必须读当前会话的取货状态");
        assertEquals(first.pickup().getNeededItemIds(),
                StagingAreaRenderer.pickupFilterItemIds(first),
                "容器线框与 HUD 必须来自同一个 PickupModeState");

        // 重连：新会话的 PickupModeState 是全新的，旧取货状态不得穿透
        ClientConnectionSession second = ClientSessionManager.join(new Object(), payload -> {});
        assertFalse(MaterialListHudRenderer.sessionPickupMode(),
                "重连后 HUD 不得沿用旧会话的取货状态");
        assertNull(StagingAreaRenderer.pickupFilterItemIds(second),
                "重连后线框不得沿用旧会话的取货需求");

        second.pickup().setActive(true);
        second.pickup().recompute(List.of(new Snapshot("minecraft:dirt", 1L, 0L, 0L, 1L, true)));
        assertTrue(MaterialListHudRenderer.sessionPickupMode());
        assertEquals(Set.of("minecraft:dirt"), StagingAreaRenderer.pickupFilterItemIds(second),
                "线框过滤必须换成新会话的需求集合");
    }

    @Test
    void containerWireframeFilterUsesTheCurrentSessionsPickupNeeds() {
        List<WarehouseContainerResponseS2CPacket.ContainerEntry> containers = List.of(
                new WarehouseContainerResponseS2CPacket.ContainerEntry(0, 64, 0,
                        List.of("minecraft:stone")),
                new WarehouseContainerResponseS2CPacket.ContainerEntry(2, 64, 0,
                        List.of("minecraft:dirt")));

        ClientConnectionSession session = ClientSessionManager.join(new Object(), payload -> {});
        session.pickup().setActive(true);
        session.pickup().recompute(List.of(new Snapshot("minecraft:stone", 2L, 0L, 0L, 2L, true)));
        assertEquals(List.of(containers.get(0)), StagingAreaRenderer.filterContainersForPickup(
                containers, StagingAreaRenderer.pickupFilterItemIds(session)),
                "取货模式只亮包含当前会话需求物品的箱子");

        // 重连后新会话不是取货模式：过滤条件恢复为 null，全部容器重新可见
        ClientConnectionSession reconnected = ClientSessionManager.join(new Object(), payload -> {});
        assertNull(StagingAreaRenderer.pickupFilterItemIds(reconnected));
        assertEquals(containers, StagingAreaRenderer.filterContainersForPickup(
                containers, StagingAreaRenderer.pickupFilterItemIds(reconnected)));
    }

    private record Snapshot(String itemId, long countTotal, long stagingCount, long myCount,
                            long warehouseCount, boolean claimedByCurrentPlayer)
            implements PickupModeState.MaterialSnapshot {}
}
