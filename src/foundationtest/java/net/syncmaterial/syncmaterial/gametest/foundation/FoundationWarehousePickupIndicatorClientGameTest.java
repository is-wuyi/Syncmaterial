package net.syncmaterial.syncmaterial.gametest.foundation;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationWarehouseScenarios.*;

import java.util.List;
import java.util.Map;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.core.BlockPos;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;

/**
 * 仓库取货指示器端到端测试（Foundation 真实后端迁移）。
 *
 * <p>场景与断言保持：真实仓库内两个箱子（石头箱 64、泥土箱 64），材料需要 128 石头。
 * 取货模式下项目仓库容器快照必须同时含两个箱子；需求量 = min(128 - 备货区 0 - 背包 0,
 * 仓库 64) = 64；指示器过滤只亮石头箱，泥土箱不含需取物品必须被过滤（负例）。</p>
 *
 * <p>数据全部来自真实区域扫描、真实认领与生产 togglePickupMode，仓库容器快照来自
 * 协议 5 typed 发布而非旧包注入。</p>
 */
public final class FoundationWarehousePickupIndicatorClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext ctx) {
        try (var server = ctx.worldBuilder().createServer();
             var connection = server.connect()) {
            awaitHandshake(ctx);
            FoundationStoreFixture.Project project = seedProject(ctx, server, "pickup-indicator", 128);
            BlockPos base = server.computeOnServer(instance -> requirePlayer(instance).blockPosition());
            BlockPos stoneChest = base.offset(2, 0, 0);
            BlockPos dirtChest = base.offset(4, 0, 0);
            placeChest(server, stoneChest, List.of(stack(STONE_ITEM, 64)));
            placeChest(server, dirtChest, List.of(stack(DIRT_ITEM, 64)));
            Warehouse warehouse = addWarehouse(server, project.id(), "Indicator warehouse",
                    base.offset(-1, -1, -3), base.offset(5, 1, 3), true);
            awaitWarehouseInventory(ctx, server, project.id() ,
                    Map.of(STONE, 64L, DIRT, 64L));

            openMaterialList(ctx, project.id());
            claim(server, ctx, project.id(), project.materialId());
            await(ctx, "warehouse count and claim flow into the material entry",
                    () -> entryWarehouseCount(ctx, project.materialId(), 64, true));

            togglePickup(ctx, true);
            await(ctx, "real container subscription contains both warehouse chests",
                    () -> warehouseContainers(ctx).size() == 2
                            && describesContainer(ctx, stoneChest, STONE)
                            && describesContainer(ctx, dirtChest, DIRT));
            await(ctx, "pickup need is capped by the real warehouse count",
                    () -> Long.valueOf(64).equals(pickupNeeds(ctx).get(STONE)));

            var filtered = ctx.computeOnClient(client -> StagingAreaRenderer.filterContainersForPickup(
                    StagingAreaRenderer.getInstance().getWarehouseContainers(),
                    net.syncmaterial.syncmaterial.client.session.ClientSessionManager.pickup()
                            .getNeededItemIds()));
            if (filtered.size() != 1) {
                throw new AssertionError("指示器应只亮含需取物品的箱子（1 个），实际 " + filtered.size());
            }
            var lit = filtered.get(0);
            if (lit.posX() != stoneChest.getX() || lit.posY() != stoneChest.getY()
                    || lit.posZ() != stoneChest.getZ() || !lit.itemIds().contains(STONE)) {
                throw new AssertionError("指示器点亮的不是石头箱: pos=" + lit.posX() + ","
                        + lit.posY() + "," + lit.posZ() + " items=" + lit.itemIds());
            }
            clearClientState(ctx);
            cleanup(server, project, warehouse);
        }
    }
}