package net.syncmaterial.syncmaterial.gametest.foundation;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectInterestLeases;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.MaterialListEntry;
import net.syncmaterial.syncmaterial.client.gui.SyncMaterialList;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationUiMigrationSupport.*;

/**
 * 材料清单打开／订阅／关闭的 Foundation 生产链路迁移。
 *
 * <p>旧入口通过旧库直插 + 直调协议包验证“请求 → 查库 → 响应 → 路由 → 自动打开”。
 * Foundation 场景改由 {@link FoundationStoreFixture} 经真实发现／导入提交建立项目与区域库存，
 * 客户端只发真实 {@code requestMaterialList}，GUI 必须由 coordinator 自动打开；
 * 续存断言覆盖数据库自增 materialId、缺口公式（备货区 + 仓库 + 在线背包）、GUI 打开时
 * AREA_CONFIG 订阅、关闭只释放 GUI 订阅而保留 MATERIALS|TEAM 后台数据，以及再次打开后的恢复。</p>
 */
public final class FoundationMaterialListOpenClientGameTest implements FabricClientGameTest {
    private static final String STONE = "minecraft:stone";

    @Override
    public void runTest(ClientGameTestContext context) {
        FoundationStoreFixture.Project project = null;
        FoundationStoreFixture.Areas areas = null;
        try (var server = context.worldBuilder().createServer(serverProperties());
             var connection = server.connect()) {
            Objects.requireNonNull(connection, "材料清单打开场景客户端连接未建立");
            context.waitFor(client -> ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS));
            try {
                String label = "open-flow-" + UUID.randomUUID();
                project = FoundationStoreFixture.seedProject(context, server, label, Blocks.STONE, 64);
                final FoundationStoreFixture.Project fixtureProject = project;
                final FoundationStoreFixture.Project opened = project;
                areas = FoundationStoreFixture.addAreas(context, server, project, Blocks.STONE, 16, 24);
                UUID playerId = server.computeOnServer(instance ->
                        instance.getPlayerList().getPlayers().getFirst().getUUID());

                openMaterialList(context, project, STONE, playerId);
                GuiMaterialList gui = screen(context, GuiMaterialList.class);
                SyncMaterialList list = context.computeOnClient(client -> gui.getMaterialList());

                // 项目打开后补齐真实在线背包：认领走生产 GUI 处理器，物品由服务端命令发放。
                server.runCommand("give @a minecraft:stone 8");
                await(context, "在线背包观测未写回 Foundation 服务端",
                        () -> FoundationStoreFixture.onlineCount(server, fixtureProject, playerId) == 8L);
                await(context, "材料清单未反映真实导入的 materialId 与缺口公式",
                        () -> context.computeOnClient(client -> {
                            if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList current)) {
                                return false;
                            }
                            MaterialListEntry entry = findEntry(current, STONE);
                            return entry != null
                                    && opened.materialId() == entry.getDatabaseId()
                                    && entry.getCountTotal() == 64L
                                    && entry.getStagingCount() == 16L
                                    && entry.getWarehouseCount() == 24L
                                    && entry.getCountAvailable() == 8L
                                    && entry.getCountMissing() == 16L
                                    && entry.getOtherPlayersCount() == 0L
                                    && current.getMaterialList().isPreparationKnown()
                                    && current.getMaterialList().hasProjectProgress();
                        }),
                        () -> "entries=" + context.computeOnClient(client -> {
                            if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList current)) {
                                return "GUI关闭";
                            }
                            MaterialListEntry entry = findEntry(current, STONE);
                            return entry == null ? "无条目" : "id=" + entry.getDatabaseId()
                                    + ", total=" + entry.getCountTotal()
                                    + ", staging=" + entry.getStagingCount()
                                    + ", warehouse=" + entry.getWarehouseCount()
                                    + ", available=" + entry.getCountAvailable()
                                    + ", missing=" + entry.getCountMissing()
                                    + ", teamKnown=" + current.getMaterialList().isPreparationKnown();
                        }));

                // 材料页打开：GUI 消费者只叠加 AREA_CONFIG，基础 MATERIALS|TEAM 必须保留。
                await(context, "打开材料页后服务端兴趣不是 MATERIALS|TEAM|AREA_CONFIG",
                        () -> FoundationUiMigrationSupport.projectViewMask(server, opened.id(),
                                ProjectInterestLeases.BASE_MASK |
                                        net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit()));
                if (!context.computeOnClient(client -> InventoryWatcher.isWatching()
                        && InventoryWatcher.hasPeriodicReports())) {
                    throw new AssertionError("材料清单打开后背包监控／周期上报未建立");
                }
                if (!context.computeOnClient(client -> {
                    if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList current)) {
                        return false;
                    }
                    return opened.id().equals(current.getSchematicId())
                            && current.isOwner() && current.isMainOwner()
                            && "Player0".equals(current.getOwnerName())
                            && current.isAllowSelfClaim()
                            && current.getMaterialList().getMaterialsAll().size() == 1;
                })) {
                    throw new AssertionError("材料清单的项目身份、负责人或条目数量不正确");
                }

                // 关闭 GUI：只释放 GUI 的 AREA_CONFIG，BASE_MASK 与后台模型必须存活。
                closeMaterialList(context);
                await(context, "关闭材料页后未回到 MATERIALS|TEAM 后台订阅",
                        () -> FoundationUiMigrationSupport.baseMask(server, opened.id()));
                if (!context.computeOnClient(client -> {
                    var view = ProjectViewClient.current().orElse(null);
                    var store = view == null ? null : view.projectStore().orElse(null);
                    var activeList = SyncMaterialClient.getActiveMaterialList();
                    MaterialListEntry entry = activeList == null ? null : findEntry(activeList, STONE);
                    return store != null && store.valid() && store.progress().isPresent()
                            && activeList != null && activeList.getMaterialsAll().size() == 1
                            && entry != null && entry.getStagingCount() == 16L
                            && entry.getWarehouseCount() == 24L
                            && entry.getCountMissing() == 16L;
                })) {
                    throw new AssertionError("关闭材料页后 Foundation 后台进度模型或数据未保留");
                }

                // 再次打开：真实请求重新叠加 GUI 订阅，数据仍来自同一服务端权威快照。
                context.runOnClient(client -> {
                    if (!SyncMaterialClient.requestMaterialList(fixtureProject.id())) {
                        throw new AssertionError("重新打开材料清单的真实请求未被接受");
                    }
                });
                context.waitForScreen(GuiMaterialList.class);
                await(context, "重新打开后 GUI 订阅未恢复",
                        () -> FoundationUiMigrationSupport.projectViewMask(server, opened.id(),
                                ProjectInterestLeases.BASE_MASK |
                                        net.syncmaterial.syncmaterial.core.InterestKind.AREA_CONFIG.bit()));
                await(context, "重新打开后材料数据不一致",
                        () -> context.computeOnClient(client -> {
                            if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList current)) {
                                return false;
                            }
                            MaterialListEntry entry = findEntry(current, STONE);
                            return entry != null && entry.getDatabaseId() == opened.materialId()
                                    && entry.getCountTotal() == 64L
                                    && entry.getStagingCount() == 16L
                                    && entry.getWarehouseCount() == 24L
                                    && entry.getCountMissing() == 16L;
                        }));
            } finally {
                context.runOnClient(client -> {
                    ClientScreenAccess.showScreen(client, null);
                    InventoryWatcher.clearContext();
                });
                if (project != null) {
                    FoundationStoreFixture.cleanup(server, project, areas);
                }
            }
        } finally {
            context.runOnClient(client -> InventoryWatcher.clearContext());
        }
    }

    private static void openMaterialList(ClientGameTestContext context,
            FoundationStoreFixture.Project project, String itemId, UUID playerId) {
        context.runOnClient(client -> {
            if (!SyncMaterialClient.requestMaterialList(project.id())) {
                throw new AssertionError("真实项目材料请求未建立");
            }
        });
        context.waitForScreen(GuiMaterialList.class);
        await(context, "材料清单未收到 Foundation 协议 5 权威进度",
                () -> context.computeOnClient(client -> {
                    if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui)) {
                        return false;
                    }
                    return gui.getMaterialList().hasProjectProgress()
                            && gui.getMaterialList().isPreparationKnown()
                            && findEntry(gui, itemId) != null;
                }));
        // 认领走生产 GUI 的续存路径，随后真实背包观测才计入 viewer 自己的进度。
        MaterialListEntry entry = context.computeOnClient(client -> {
            GuiMaterialList gui = (GuiMaterialList) ClientScreenAccess.currentScreen(client);
            return findEntry(gui, itemId);
        });
        context.runOnClient(client -> {
            ((GuiMaterialList) ClientScreenAccess.currentScreen(client)).getMaterialList().claimEntry(entry);
        });
        await(context, "材料认领未生效",
                () -> context.computeOnClient(client -> {
                    if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui)) {
                        return false;
                    }
                    MaterialListEntry current = findEntry(gui, itemId);
                    return current != null && current.isCurrentPlayerClaimed();
                }));
    }
}
