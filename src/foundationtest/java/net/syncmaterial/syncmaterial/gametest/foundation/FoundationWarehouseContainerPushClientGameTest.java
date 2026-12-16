package net.syncmaterial.syncmaterial.gametest.foundation;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationWarehouseScenarios.*;

import java.util.List;
import java.util.Map;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;

/**
 * 仓库容器增量推送端到端测试（Foundation 真实后端迁移）。
 *
 * <p>原断言不减弱：取货模式下初始只登记有货的石头箱；向空箱放入石头后真实
 * {@code setChanged()} 事件经区域扫描增量推送到项目容器快照，空箱随之出现在明细；
 * 再放入不需要的泥土不应误删仍需石头（过滤后仍两个）；玩家背包补满 128 石头后
 * 需求清空，过滤结果必须为空（取满即灭的负例）。</p>
 *
 * <p>这里不使用任何纯包注入：增量来自生产 {@code FoundationAreaEvents} → 区域扫描 →
 * 协议 5 typed 仓库发布；取货模式由生产 {@code togglePickupMode()} 开启。</p>
 */
public final class FoundationWarehouseContainerPushClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext ctx) {
        try (var server = ctx.worldBuilder().createServer();
             var connection = server.connect()) {
            awaitHandshake(ctx);
            FoundationStoreFixture.Project project = seedProject(ctx, server, "container-push", 128);
            BlockPos base = server.computeOnServer(instance -> requirePlayer(instance).blockPosition());
            BlockPos stoneChest = base.offset(2, 0, 0);
            BlockPos emptyChest = base.offset(-3, 0, 0);
            placeChest(server, stoneChest, List.of(stack(STONE_ITEM, 64)));
            placeChest(server, emptyChest, List.of(ItemStack.EMPTY));
            Warehouse warehouse = addWarehouse(server, project.id(), "Push warehouse",
                    base.offset(-5, -1, -2), base.offset(5, 1, 2), true);
            awaitWarehouseInventory(ctx, server, project.id(), Map.of(STONE, 64L));

            openMaterialList(ctx, project.id());
            claim(server, ctx, project.id(), project.materialId());
            await(ctx, "warehouse count and claim flow into the material entry",
                    () -> entryWarehouseCount(ctx, project.materialId(), 64, true));
            togglePickup(ctx, true);
            await(ctx, "initial real container subscription lists the stocked chest",
                    () -> describesContainer(ctx, stoneChest, STONE));
            boolean emptyChestClaimsItems = ctx.computeOnClient(client ->
                    StagingAreaRenderer.getInstance().getWarehouseContainers().stream()
                            .filter(container -> container.posX() == emptyChest.getX()
                                    && container.posY() == emptyChest.getY()
                                    && container.posZ() == emptyChest.getZ())
                            .anyMatch(container -> !container.itemIds().isEmpty()));
            if (emptyChestClaimsItems) {
                throw new AssertionError("空箱不应凭空产生物品条目: " + emptyChest);
            }

            setChestSlot(server, emptyChest, 0, stack(STONE_ITEM, 64));
            await(ctx, "real dirty event pushes the newly filled chest",
                    () -> describesContainer(ctx, emptyChest, STONE));

            setChestSlot(server, emptyChest, 1, stack(DIRT_ITEM, 64));
            ctx.waitTicks(30);
            var filtered = ctx.computeOnClient(client -> StagingAreaRenderer.filterContainersForPickup(
                    StagingAreaRenderer.getInstance().getWarehouseContainers(),
                    net.syncmaterial.syncmaterial.client.session.ClientSessionManager.pickup()
                            .getNeededItemIds()));
            if (filtered.size() != 2) {
                throw new AssertionError("放入不需要的泥土不应误删仍需石头的两个箱子，实际过滤后 "
                        + filtered.size());
            }

            server.runCommand("give @a minecraft:stone 128");
            await(ctx, "real inventory satisfies the pickup need",
                    () -> !pickupNeeds(ctx).containsKey(STONE));
            await(ctx, "satisfied pickup filters every warehouse container",
                    () -> ctx.computeOnClient(client -> StagingAreaRenderer.filterContainersForPickup(
                            StagingAreaRenderer.getInstance().getWarehouseContainers(),
                            net.syncmaterial.syncmaterial.client.session.ClientSessionManager.pickup()
                                    .getNeededItemIds()).isEmpty()));
            clearClientState(ctx);
            cleanup(server, project, warehouse);
        }
    }
}