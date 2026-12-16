package net.syncmaterial.syncmaterial.gametest.foundation;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.MaterialListEntry;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.network.WarehouseContainerResponseS2CPacket;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationUiMigrationSupport.*;

/**
 * 仓库容器批量脏标记压力场景的 Foundation 生产链路迁移。
 *
 * <p>一个 tick 内 200 个真实箱子同时进入脏集合，Foundation 生产扫描必须全部消化并通过
 * 协议 5 仓库快照推送：客户端容器列表恰好 200 个、坐标与放置一一对应、没有丢失或重复。
 * 预算沿用“每箱 5 tick”的规模上限并打印实际耗时；不把墙钟阈值当正确性断言。</p>
 */
public final class FoundationStressContainerPushClientGameTest implements FabricClientGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("syncmaterial-stress-push");
    private static final String STONE = "minecraft:stone";
    private static final int CHEST_COUNT = 200;
    private static final int TIMEOUT_TICKS_PER_CHEST = 5;

    @Override
    public void runTest(ClientGameTestContext context) {
        FoundationStoreFixture.Project project = null;
        int warehouseId = -1;
        try (var server = context.worldBuilder().createServer(serverProperties());
             var connection = server.connect()) {
            Objects.requireNonNull(connection, "压力推送场景客户端连接未建立");
            context.waitFor(client -> ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS));
            try {
                project = FoundationStoreFixture.seedProject(context, server,
                        "stress-push-" + UUID.randomUUID(), Blocks.STONE, 128);
                final FoundationStoreFixture.Project fixtureProject = project;
                List<BlockPos> positions = server.computeOnServer(instance -> {
                    var runtime = ServerRuntimeRegistry.get(instance);
                    var player = instance.getPlayerList().getPlayers().getFirst();
                    var level = player.level();
                    BlockPos base = player.blockPosition();
                    var placed = new java.util.ArrayList<BlockPos>();
                    for (int dx = -4; dx <= 5 && placed.size() < CHEST_COUNT; dx++) {
                        for (int dz = -9; dz <= 10 && placed.size() < CHEST_COUNT; dz++) {
                            BlockPos pos = base.offset(dx, 0, dz);
                            level.setBlock(pos, Blocks.CHEST.defaultBlockState(), 3);
                            if (!(level.getBlockEntity(pos) instanceof ChestBlockEntity chest)) {
                                throw new AssertionError("压力箱子放置失败: " + pos);
                            }
                            chest.setChanged();
                            placed.add(pos);
                        }
                    }
                    if (placed.size() != CHEST_COUNT) {
                        throw new AssertionError("箱子数应为 " + CHEST_COUNT + "，实际 " + placed.size());
                    }
                    var warehouse = runtime.store().addArea(null, AreaKind.WAREHOUSE,
                            new AreaSpec("Foundation stress warehouse " + fixtureProject.id(),
                                    McCompat.dimensionId(level), new AreaBounds(
                                    base.getX() - 5, base.getY() - 2, base.getZ() - 11,
                                    base.getX() + 6, base.getY() + 3, base.getZ() + 11))).join();
                    runtime.store().addWarehouseReference(fixtureProject.id(), warehouse.id()).join();
                    runtime.areas().rescan(fixtureProject.id());
                    runtime.requestBroadcast(fixtureProject.id());
                    return List.copyOf(placed);
                });
                warehouseId = server.computeOnServer(instance -> ServerRuntimeRegistry.get(instance)
                        .store().areaCatalog().join().areas().stream()
                        .filter(area -> area.kind() == AreaKind.WAREHOUSE
                                && area.projectId() == null)
                        .map(net.syncmaterial.syncmaterial.core.AreaDefinition::id)
                        .findFirst().orElse(-1));

                context.runOnClient(client -> {
                    if (!SyncMaterialClient.requestMaterialList(fixtureProject.id())) {
                        throw new AssertionError("压力场景真实项目材料请求未建立");
                    }
                });
                context.waitForScreen(GuiMaterialList.class);
                MaterialListEntry entry = awaitMaterialEntry(context, project.materialId());
                context.runOnClient(client -> {
                    GuiMaterialList gui = (GuiMaterialList) ClientScreenAccess.currentScreen(client);
                    gui.getMaterialList().claimEntry(entry);
                    gui.getSelectedMaterialIds().add(fixtureProject.materialId());
                });
                await(context, "压力场景材料认领未生效",
                        () -> context.computeOnClient(client -> {
                            if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui)) {
                                return false;
                            }
                            MaterialListEntry current = findEntry(gui, STONE);
                            return current != null && current.isCurrentPlayerClaimed();
                        }));
                context.runOnClient(client -> {
                    if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui)) {
                        throw new AssertionError("材料清单未打开，无法开启生产取货模式");
                    }
                    gui.togglePickupMode();
                });
                // 空仓库阶段 pickupMissing 合法地等于 0（需求量只算仓库可取部分），不能把
                // “needs>0”当作取货订阅建立条件；订阅由服务端兴趣与真实快照单独断言。
                await(context, "生产取货模式未激活",
                        () -> context.computeOnClient(client -> ClientSessionManager.pickup().isActive()),
                        () -> "pickup=" + context.computeOnClient(client ->
                                ClientSessionManager.pickup().isActive()));
                await(context, "服务端未建立 WAREHOUSE_CONTENTS 兴趣",
                        () -> server.computeOnServer(instance -> {
                            var runtime = ServerRuntimeRegistry.get(instance);
                            var player = instance.getPlayerList().getPlayers().getFirst();
                            long token = runtime.connection(player.getUUID());
                            return token > 0L && runtime.views().hasAnyInterest(player.getUUID(),
                                    token, ProjectViewScope.project(fixtureProject.id()),
                                    InterestKind.WAREHOUSE_CONTENTS);
                        }));
                await(context, "初始空仓库未建立可用的客户端仓库快照",
                        () -> context.computeOnClient(client ->
                                StagingAreaRenderer.getInstance().getWarehouseContainers() != null));
                long initialWithStone = context.computeOnClient(client ->
                        StagingAreaRenderer.getInstance().getWarehouseContainers().stream()
                                .filter(container -> container.itemIds().contains(STONE)).count());
                if (initialWithStone != 0L) {
                    throw new AssertionError("初始应为 0 个含石头的箱子，实际 " + initialWithStone);
                }

                // ===== 同一 tick 内给 200 个箱子都塞入石头并批量变脏 =====
                server.computeOnServer(instance -> {
                    var level = instance.getPlayerList().getPlayers().getFirst().level();
                    for (BlockPos pos : positions) {
                        if (level.getBlockEntity(pos) instanceof ChestBlockEntity chest) {
                            chest.setItem(0, new ItemStack(Items.STONE, 64));
                            chest.setChanged();
                        }
                    }
                    return null;
                });
                long deadlineTicks = 20L + (long) CHEST_COUNT * TIMEOUT_TICKS_PER_CHEST;
                long startTick = context.computeOnClient(client ->
                        client.player == null ? -1L : client.player.tickCount);
                boolean arrivedInTime = waitFor(context,
                        () -> context.computeOnClient(client ->
                                StagingAreaRenderer.getInstance().getWarehouseContainers().stream()
                                        .filter(container -> container.itemIds().contains(STONE)).count()
                                        == CHEST_COUNT),
                        (int) deadlineTicks);
                long elapsed = context.computeOnClient(client ->
                        client.player == null ? -1L : client.player.tickCount) - startTick;
                LOGGER.info("[FoundationStressPush] {} 个容器推送到位耗时 {} tick", CHEST_COUNT, elapsed);
                if (!arrivedInTime) {
                    long arrived = context.computeOnClient(client ->
                            StagingAreaRenderer.getInstance().getWarehouseContainers().stream()
                                    .filter(container -> container.itemIds().contains(STONE)).count());
                    throw new AssertionError("超时仍未推满: 期望 " + CHEST_COUNT + "，实际 " + arrived
                            + "（耗时 " + elapsed + " tick，预算 " + deadlineTicks + "）");
                }
                List<BlockPos> arrived = context.computeOnClient(client ->
                        StagingAreaRenderer.getInstance().getWarehouseContainers().stream()
                                .filter(container -> container.itemIds().contains(STONE))
                                .map(container -> new BlockPos(container.posX(), container.posY(),
                                        container.posZ()))
                                .toList());
                if (arrived.size() != positions.size()) {
                    throw new AssertionError("推送坐标数不匹配: " + arrived.size() + " vs "
                            + positions.size());
                }
                Set<BlockPos> unique = new HashSet<>(arrived);
                if (unique.size() != CHEST_COUNT || !unique.containsAll(positions)) {
                    throw new AssertionError("推送坐标与放置坐标不完全一致（错位或重复）");
                }
                await(context, "协议 5 材料进度未汇总 200 箱仓库存量",
                        () -> context.computeOnClient(client -> {
                            if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui)) {
                                return false;
                            }
                            MaterialListEntry current = findEntry(gui, STONE);
                            return current != null && current.getWarehouseCount()
                                    == (long) CHEST_COUNT * 64L
                                    && gui.getMaterialList().isPreparationKnown();
                        }));
            } finally {
                context.runOnClient(client -> {
                    ClientScreenAccess.showScreen(client, null);
                    ClientSessionManager.pickup().setActive(false);
                    StagingAreaRenderer.getInstance().clearWarehouseContainers();
                    InventoryWatcher.clearContext();
                });
                if (warehouseId > 0) {
                    final int removeWarehouse = warehouseId;
                    server.computeOnServer(instance -> {
                        var runtime = ServerRuntimeRegistry.get(instance);
                        if (runtime != null && runtime.isOpen()) {
                            runtime.store().removeArea(null, AreaKind.WAREHOUSE, removeWarehouse).join();
                        }
                        return null;
                    });
                }
                if (project != null) {
                    FoundationStoreFixture.cleanup(server, project, null);
                }
            }
        }
    }

    private static MaterialListEntry awaitMaterialEntry(ClientGameTestContext context, int materialId) {
        await(context, "材料清单未收到 Foundation 协议 5 权威进度",
                () -> context.computeOnClient(client -> {
                    if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui)) {
                        return false;
                    }
                    return gui.getMaterialList().hasProjectProgress()
                            && gui.getMaterialList().isPreparationKnown()
                            && findEntry(gui, STONE) != null;
                }));
        return context.computeOnClient(client -> {
            GuiMaterialList gui = (GuiMaterialList) ClientScreenAccess.currentScreen(client);
            MaterialListEntry entry = findEntry(gui, STONE);
            if (entry == null || entry.getDatabaseId() != materialId) {
                throw new AssertionError("材料清单条目与真实 materialId 不一致");
            }
            return entry;
        });
    }
}
