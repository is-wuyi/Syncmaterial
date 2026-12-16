package net.syncmaterial.syncmaterial.gametest.foundation;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationWarehouseScenarios.*;

import java.util.List;
import java.util.Map;
import java.util.Set;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.core.BlockPos;
import net.syncmaterial.syncmaterial.client.PickupHighlight;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;

/**
 * 取货高亮端到端测试（Foundation 真实后端迁移）。
 *
 * <p>覆盖与 legacy 用例相同的盲区：真实打开箱子界面后读取 Mixin 实际点亮的格子，
 * 证明 {@code HandledScreenMixin} 的注入目标仍生效。场景不变：需求 128、箱子前三格
 * 各 64 石头，初始应点亮 0/1 两格；给玩家 64 石头后需求量降为 64，只剩 0 格。</p>
 *
 * <p>与旧版的唯一差别是数据来源全部换成生产 Foundation 链路：真实 placements 导入、
 * 真实区域扫描得到 192 石头、真实 C2S 认领、生产 {@code GuiMaterialList.togglePickupMode()}
 * 与真实开箱菜单；不再手工改写 MaterialListEntry，也不写旧库。</p>
 */
public final class FoundationPickupHighlightClientGameTest implements FabricClientGameTest {
    private static final int TOTAL_NEEDED = 128;

    @Override
    public void runTest(ClientGameTestContext ctx) {
        try (var server = ctx.worldBuilder().createServer();
             var connection = server.connect()) {
            awaitHandshake(ctx);
            FoundationStoreFixture.Project project = seedProject(ctx, server, "pickup-highlight", TOTAL_NEEDED);
            BlockPos base = server.computeOnServer(instance -> requirePlayer(instance).blockPosition());
            BlockPos chest = base.offset(2, 0, 2);
            placeChest(server, chest, List.of(
                    stack(STONE_ITEM, 64), stack(STONE_ITEM, 64), stack(STONE_ITEM, 64)));
            Warehouse warehouse = addWarehouse(server, project.id(), "Highlight warehouse",
                    base.offset(1, -1, 1), base.offset(3, 1, 3), true);
            awaitWarehouseInventory(ctx, server, project.id(), Map.of(STONE, 192L));

            openMaterialList(ctx, project.id());
            claim(server, ctx, project.id(), project.materialId());
            await(ctx, "real warehouse count and claim on the material entry",
                    () -> entryWarehouseCount(ctx, project.materialId(), 192, true));

            togglePickup(ctx, true);
            await(ctx, "pickup need computed from the real warehouse",
                    () -> Long.valueOf(TOTAL_NEEDED).equals(pickupNeeds(ctx).get(STONE)));

            closeScreen(ctx);
            openChestMenu(server, chest);
            waitForContainerScreen(ctx);
            ctx.waitTicks(10);

            Set<Integer> initial = ctx.computeOnClient(client ->
                    Set.copyOf(PickupHighlight.lastHighlightedSlots()));
            if (initial.isEmpty()) {
                throw new AssertionError("打开箱子后没有任何格子被点亮 —— Mixin 注入未生效，"
                        + "或需求量未传达到渲染路径");
            }
            if (!Set.of(0, 1).equals(initial)) {
                throw new AssertionError("需求 " + TOTAL_NEEDED + "、每格 64 时应点亮第 0、1 格，实际点亮 "
                        + initial);
            }

            server.runCommand("give @a minecraft:stone 64");
            await(ctx, "real inventory pickup shrinks the need to 64",
                    () -> Long.valueOf(64).equals(pickupNeeds(ctx).get(STONE)));
            await(ctx, "highlight shrinks to the first slot",
                    () -> Set.of(0).equals(ctx.computeOnClient(client ->
                            Set.copyOf(PickupHighlight.lastHighlightedSlots()))));
            clearClientState(ctx);
            cleanup(server, project, warehouse);
        }
    }
}