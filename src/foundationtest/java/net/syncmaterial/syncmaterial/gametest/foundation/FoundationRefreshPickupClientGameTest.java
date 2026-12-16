package net.syncmaterial.syncmaterial.gametest.foundation;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationWarehouseScenarios.*;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;

/**
 * 刷新按钮与取货模式按钮端到端测试（Foundation 真实后端迁移）。
 *
 * <p>原断言保持不变：真实刷新按钮发出协议 5 RESCAN，服务端执行真实区域重扫并把成功
 * 结果回流到 {@code GuiMaterialList.getLastRescanResult()}；随后生产
 * {@code togglePickupMode()} 开启取货兴趣后项目仓库容器快照必须就绪，关闭时必须同时
 * 退出本地状态并清掉该项目容器快照。刷新前置条件是一个真实扫过的备货区。</p>
 */
public final class FoundationRefreshPickupClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext ctx) {
        try (var server = ctx.worldBuilder().createServer();
             var connection = server.connect()) {
            awaitHandshake(ctx);
            FoundationStoreFixture.Project project = seedProject(ctx, server, "refresh-pickup", 64);
            FoundationStoreFixture.Areas areas = FoundationStoreFixture.addAreas(ctx, server, project, Blocks.STONE, 32, 16);

            openMaterialList(ctx, project.id());
            ctx.runOnClient(client -> {
                if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList materialList)) {
                    throw new AssertionError("材料列表未打开，无法触发布刷新");
                }
                if (!materialList.refreshStagingAreas()) {
                    throw new AssertionError("真实刷新按钮未发出协议 5 重扫请求");
                }
            });
            await(ctx, "real rescan response success",
                    () -> ctx.computeOnClient(client -> ClientScreenAccess.currentScreen(client)
                            instanceof GuiMaterialList materialList
                            && Boolean.TRUE.equals(materialList.getLastRescanResult())));
            await(ctx, "real rescan keeps authoritative inventory current",
                    () -> server.computeOnServer(instance -> {
                        var view = runtime(instance).store().areaInventoryView(project.id()).join();
                        return view.known()
                                && view.staging().getOrDefault(STONE, 0L) == 32
                                && view.warehouse().getOrDefault(STONE, 0L) == 16;
                    }));

            togglePickup(ctx, true);
            await(ctx, "pickup interest loads the real project warehouse snapshot",
                    () -> ctx.computeOnClient(client -> ClientSessionManager.pickup().isActive()
                            && StagingAreaRenderer.getInstance().hasWarehouseContainersLoaded()));

            togglePickup(ctx, false);
            await(ctx, "disabling pickup clears the project warehouse snapshot",
                    () -> ctx.computeOnClient(client -> !ClientSessionManager.pickup().isActive()
                            && !StagingAreaRenderer.getInstance().hasWarehouseContainersLoaded()));
            clearClientState(ctx);
            FoundationStoreFixture.cleanup(server, project, areas);
        }
    }
}