package net.syncmaterial.syncmaterial.client.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.function.ToIntFunction;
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
    /** 与 Font 无关的稳定像素宽度：每个 UTF-16 单元 7px，便于断言截断预算。 */
    private static final ToIntFunction<String> CHAR_WIDTH = text -> text.length() * 7;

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

    // ===== 窄窗口/大 scale：行宽收口与对齐 =====

    @Test
    void narrowWindowAndLargeScaleClampLineLengthForRightAlignedHud() {
        // 320px 窗口按 4x 只剩 80 逻辑像素；长警告/长物品名把需求行宽推到 500 时按可用宽度收口
        int line = MaterialListHudRenderer.clampLineLength(500, 320, 4.0d, 0);
        assertEquals(MaterialListHudRenderer.availableLineLength(320, 4.0d, 0), line);
        assertEquals(78, line);
        assertEquals(2, MaterialListHudRenderer.rightAlignedX(320, 4.0d, line, 0),
                "大 scale 下右侧对齐 X 仍为正");

        // 窄窗口同理：夹紧后右侧对齐不会落到负 X
        assertEquals(198, MaterialListHudRenderer.clampLineLength(500, 200, 1.0d, 0));
        assertEquals(2, MaterialListHudRenderer.rightAlignedX(200, 1.0d, 198, 0));

        // 非法 scale 不得除零，退回未缩放宽度
        assertEquals(318, MaterialListHudRenderer.availableLineLength(320, 0d, 0));
    }

    @Test
    void rightAndBottomRightAlignmentsNeverProduceNegativeX() {
        // TOP_RIGHT 与 BOTTOM_RIGHT 共用同一 X 计算；极端 offset 也必须停在 0
        int available = MaterialListHudRenderer.availableLineLength(200, 1.0d, 500);
        assertEquals(1, available);
        assertEquals(0, MaterialListHudRenderer.rightAlignedX(200, 1.0d, available, 500),
                "超大 xOffset 下右对齐 X 不得为负");

        int line = MaterialListHudRenderer.clampLineLength(400, 320, 2.0d, 0);
        assertEquals(158, line);
        assertEquals(2, MaterialListHudRenderer.rightAlignedX(320, 2.0d, line, 0),
                "底部右对齐与顶部右对齐一样不能落到负 X");

        // 计数位置随行宽收口，最差留在背景内，不会推到背景左侧之外
        int narrow = MaterialListHudRenderer.clampLineLength(500, 320, 4.0d, 0);
        assertEquals(4, MaterialListHudRenderer.countX(2, narrow, 200));
        assertEquals(48, MaterialListHudRenderer.countX(2, narrow, 30));
    }

    @Test
    void normalTextKeepsDesiredWidthAlignmentAndContent() {
        // 正常文本：行宽不被夹紧，右对齐位置与旧公式 (scaledWidth/scale - line - offset) 一致
        assertEquals(260, MaterialListHudRenderer.clampLineLength(260, 1280, 1.0d, 0));
        assertEquals(1020, MaterialListHudRenderer.rightAlignedX(1280, 1.0d, 260, 0));
        assertEquals(200, MaterialListHudRenderer.labelWidthBudget(260, 40));
        assertEquals(256, MaterialListHudRenderer.textWidthBudget(260));
        assertEquals(253, MaterialListHudRenderer.hintWidthBudget(260));
        assertEquals(240, MaterialListHudRenderer.warehouseWidthBudget(260));

        // 放得下的标题/警告/物品名必须原样返回，不被改写
        String title = "Project A · 材料清单";
        assertSame(title, MaterialListHudRenderer.clampTextToWidth(title, 256, CHAR_WIDTH));
        String warning = "Area inventory is stale";
        assertSame(warning, MaterialListHudRenderer.clampTextToWidth(warning, 256, CHAR_WIDTH));
        String name = "Stone";
        assertSame(name, MaterialListHudRenderer.clampTextToWidth(name, 200, CHAR_WIDTH));
    }

    @Test
    void longTextIsTruncatedToTheAvailableBudgets() {
        int line = MaterialListHudRenderer.clampLineLength(500, 200, 1.0d, 0);

        // 超宽警告：按标题/警告预算截断，截断后仍落在背景宽度内
        String longWarning = "warning: area inventory snapshot is stale for several named areas";
        String shownWarning = MaterialListHudRenderer.clampTextToWidth(
                longWarning, MaterialListHudRenderer.textWidthBudget(line), CHAR_WIDTH);
        assertTrue(shownWarning.length() < longWarning.length(), "超宽警告必须截断");
        assertTrue(longWarning.startsWith(shownWarning));
        assertTrue(2 + CHAR_WIDTH.applyAsInt(shownWarning) + 2 <= line,
                "截断后警告不再越过右侧背景");

        // 超宽物品名：按图标 + 计数之外的预算截断，物品名 + 计数不越过行宽
        String longName = "Extremely Long Material Name That Overflows The Hud";
        int countWidth = 30;
        String shownName = MaterialListHudRenderer.clampTextToWidth(longName,
                MaterialListHudRenderer.labelWidthBudget(line, countWidth), CHAR_WIDTH);
        assertTrue(shownName.length() < longName.length(), "超宽物品名必须截断");
        assertTrue(longName.startsWith(shownName));
        assertTrue(18 + CHAR_WIDTH.applyAsInt(shownName) + countWidth + 2 <= line,
                "截断后物品名 + 计数不越过行宽");

        // 预算耗尽时不再绘制文字，避免越到背景/负坐标
        assertEquals("", MaterialListHudRenderer.clampTextToWidth(longName, 0, CHAR_WIDTH));
        assertEquals("", MaterialListHudRenderer.clampTextToWidth(longName, -5, CHAR_WIDTH));
        assertEquals("", MaterialListHudRenderer.clampTextToWidth(null, 20, CHAR_WIDTH));
        assertEquals("", MaterialListHudRenderer.clampTextToWidth("", 20, CHAR_WIDTH));
        assertEquals("A", MaterialListHudRenderer.clampTextToWidth("A😀B", 7, CHAR_WIDTH),
                "按码点截断，不拆代理对");
    }

    private record Snapshot(String itemId, long countTotal, long stagingCount, long myCount,
                            long warehouseCount, boolean claimedByCurrentPlayer)
            implements PickupModeState.MaterialSnapshot {}
}
