package net.syncmaterial.syncmaterial.gametest.foundation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.MaterialListEntry;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaInventoryView;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationUiMigrationSupport.*;

/**
 * 备货区扫描性能与重复扫描稳定性的 Foundation 生产链路迁移。
 *
 * <p>保留规模与行为断言：真实放置 100 个满箱（6400 石头），生产区域扫描必须覆盖全部容器并
 * 得出权威存量；重复扫描后项目库存聚合（备货区／仓库／新鲜度／known／overlap）、每个物理容器
 * 的实际计数、以及客户端渲染快照（区域投影与材料页进度字段）必须与首次扫描完全一致。
 * 耗时不再硬编码墙钟阈值——以日志输出实际扫描稳定耗时与 tick 数，作为趋势证据。</p>
 */
public final class FoundationStagingAreaScanPerfClientGameTest implements FabricClientGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("syncmaterial-scan-perf");
    private static final String STONE = "minecraft:stone";
    private static final int CHEST_COUNT = 100;
    private static final long STONE_PER_CHEST = 64L;
    private static final long EXPECTED_STONE = (long) CHEST_COUNT * STONE_PER_CHEST;
    private static final int SETTLE_BUDGET_TICKS = 1200;

    @Override
    public void runTest(ClientGameTestContext context) {
        FoundationStoreFixture.Project project = null;
        try (var server = context.worldBuilder().createServer(serverProperties());
             var connection = server.connect()) {
            Objects.requireNonNull(connection, "扫描性能场景客户端连接未建立");
            context.waitFor(client -> ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS));
            try {
                project = FoundationStoreFixture.seedProject(context, server,
                        "perf-scan-" + UUID.randomUUID(), Blocks.STONE, EXPECTED_STONE);
                final FoundationStoreFixture.Project fixtureProject = project;
                List<BlockPos> positions = server.computeOnServer(instance -> {
                    var runtime = ServerRuntimeRegistry.get(instance);
                    var player = instance.getPlayerList().getPlayers().getFirst();
                    var level = player.level();
                    BlockPos base = player.blockPosition();
                    List<BlockPos> placed = new ArrayList<>();
                    for (int dx = -5; dx <= 4; dx++) {
                        for (int dz = -5; dz <= 4; dz++) {
                            BlockPos pos = base.offset(dx, 0, dz);
                            level.setBlock(pos, Blocks.CHEST.defaultBlockState(), 3);
                            if (!(level.getBlockEntity(pos) instanceof ChestBlockEntity chest)) {
                                throw new AssertionError("扫描性能箱子放置失败: " + pos);
                            }
                            chest.setItem(0, new ItemStack(Items.STONE, (int) STONE_PER_CHEST));
                            chest.setChanged();
                            placed.add(pos);
                        }
                    }
                    if (placed.size() != CHEST_COUNT) {
                        throw new AssertionError("扫描性能箱子数应为 " + CHEST_COUNT + "，实际 "
                                + placed.size());
                    }
                    var area = runtime.store().addArea(fixtureProject.id(), AreaKind.STAGING_AREA,
                            new AreaSpec("Foundation perf scan", McCompat.dimensionId(level),
                                    new AreaBounds(base.getX() - 5, base.getY() - 2, base.getZ() - 5,
                                            base.getX() + 5, base.getY() + 3, base.getZ() + 5))).join();
                    if (area.id() <= 0) throw new AssertionError("扫描性能备货区创建失败");
                    runtime.areas().refreshConfiguration();
                    return List.copyOf(placed);
                });

                // 第一次全量扫描：测到生产扫描完成并给出权威存量的稳定耗时。
                long[] first = rescanAndMeasure(context, server, fixtureProject.id());
                LOGGER.info("[FoundationScanPerf] {} 个满箱 / {} 石头：首次 rescan 稳定耗时 {} ms（{} tick，无硬阈值，仅趋势证据）",
                        CHEST_COUNT, EXPECTED_STONE, first[0], first[1]);

                // 打开真实材料页，等待首次扫描的协议 5 进度与区域渲染投影落地，作为稳定性基线。
                context.runOnClient(client -> {
                    if (!SyncMaterialClient.requestMaterialList(fixtureProject.id())) {
                        throw new AssertionError("扫描性能场景真实项目材料请求未建立");
                    }
                });
                context.waitForScreen(GuiMaterialList.class);
                await(context, "客户端材料页未收到 6400 备货区存量与零缺口",
                        () -> context.computeOnClient(client -> {
                            if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui)) {
                                return false;
                            }
                            MaterialListEntry entry = findEntry(gui, STONE);
                            return entry != null
                                    && entry.getDatabaseId() == fixtureProject.materialId()
                                    && entry.getCountTotal() == EXPECTED_STONE
                                    && entry.getStagingCount() == EXPECTED_STONE
                                    && entry.getCountMissing() == 0L
                                    && gui.getMaterialList().isPreparationKnown();
                        }));
                await(context, "客户端尚未收到备货区渲染投影",
                        () -> {
                            var snapshot = renderingAreas(context, fixtureProject.id());
                            return snapshot != null && !snapshot.areas().isEmpty();
                        });
                ServerSnapshot firstServer = captureServerSnapshot(server, fixtureProject.id(), positions);
                ClientSnapshot firstClient = captureClientSnapshot(context, fixtureProject.id());
                assertFirstScan(firstServer, firstClient);

                // 重复扫描：同一规模结果不得漂移，也不得走缓存假绿。
                long[] second = rescanAndMeasure(context, server, fixtureProject.id());
                LOGGER.info("[FoundationScanPerf] 重复 rescan 稳定耗时 {} ms（{} tick）", second[0], second[1]);
                // rescanAndMeasure 已等到本次扫描真实应用（库存 revision 前进且回到 known）。
                // 客户端的陈旧标记与新快照是独立渠道：必须再等它恢复 fresh 后才比较稳定值，
                // 不能用固定 tick 猜测窗口，也不能把合法瞬时 preparationKnown=false 当回归。
                await(context, "重复扫描后客户端材料页未恢复新鲜 6400 存量", () -> context.computeOnClient(client -> {
                    if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui)) {
                        return false;
                    }
                    MaterialListEntry entry = findEntry(gui, STONE);
                    return entry != null
                            && entry.getCountTotal() == EXPECTED_STONE
                            && entry.getStagingCount() == EXPECTED_STONE
                            && entry.getCountMissing() == 0L
                            && gui.getMaterialList().isPreparationKnown();
                }));
                ServerSnapshot secondServer = captureServerSnapshot(server, fixtureProject.id(), positions);
                ClientSnapshot secondClient = captureClientSnapshot(context, fixtureProject.id());
                assertRepeatedScanStable(firstServer, secondServer, firstClient, secondClient);
            } finally {
                context.runOnClient(client -> {
                    ClientScreenAccess.showScreen(client, null);
                    InventoryWatcher.clearContext();
                });
                if (project != null) {
                    FoundationStoreFixture.cleanup(server, project, null);
                }
            }
        }
    }

    /** 首次扫描必须得到完整、明确的权威库存与每个物理容器的真实计数。 */
    private static void assertFirstScan(ServerSnapshot server, ClientSnapshot client) {
        AreaInventoryView inventory = server.inventory();
        if (!inventory.known()) {
            throw new AssertionError("首次扫描后项目库存不是 known: " + inventory);
        }
        if (!inventory.freshness().isEmpty()) {
            throw new AssertionError("首次扫描后存在新鲜度警告: " + inventory.freshness());
        }
        if (!inventory.staging().equals(Map.of(STONE, EXPECTED_STONE))) {
            throw new AssertionError("首次扫描备货区存量不符: " + inventory.staging());
        }
        if (!inventory.warehouse().isEmpty()) {
            throw new AssertionError("首次扫描不应出现仓库存量: " + inventory.warehouse());
        }
        if (server.containerCounts().size() != CHEST_COUNT) {
            throw new AssertionError("首次扫描物理容器数应为 " + CHEST_COUNT + "，实际 "
                    + server.containerCounts().size());
        }
        long total = 0L;
        for (int index = 0; index < server.containerCounts().size(); index++) {
            long count = server.containerCounts().get(index);
            if (count != STONE_PER_CHEST) {
                throw new AssertionError("首次扫描物理容器 " + index + " 石头数应为 " + STONE_PER_CHEST
                        + "，实际 " + count);
            }
            total += count;
        }
        if (total != EXPECTED_STONE) {
            throw new AssertionError("首次扫描物理容器计数合计应为 " + EXPECTED_STONE + "，实际 " + total);
        }
        if (!client.preparationKnown() || client.total() != EXPECTED_STONE
                || client.staging() != EXPECTED_STONE || client.warehouse() != 0L
                || client.missing() != 0L) {
            throw new AssertionError("首次扫描客户端材料页渲染字段不符: " + client);
        }
        if (client.areas().isEmpty()) {
            throw new AssertionError("首次扫描客户端区域渲染快照为空");
        }
    }

    /** 重复扫描后项目库存、各物理容器计数与渲染快照必须与首次扫描完全一致。 */
    private static void assertRepeatedScanStable(ServerSnapshot firstServer, ServerSnapshot secondServer,
            ClientSnapshot firstClient, ClientSnapshot secondClient) {
        AreaInventoryView first = firstServer.inventory();
        AreaInventoryView second = secondServer.inventory();
        if (!first.staging().equals(second.staging()) || !first.warehouse().equals(second.warehouse())
                || !first.freshness().equals(second.freshness())
                || first.known() != second.known() || first.overlap() != second.overlap()) {
            throw new AssertionError("重复扫描后项目库存不一致: first=" + first + ", second=" + second);
        }
        if (!firstServer.containerCounts().equals(secondServer.containerCounts())) {
            throw new AssertionError("重复扫描后各物理容器计数不一致: first="
                    + firstServer.containerCounts() + ", second=" + secondServer.containerCounts());
        }
        // inventory revision 是观测代次，不是库存值；重扫允许递增，但不得倒退。
        if (second.revision() < first.revision()) {
            throw new AssertionError("重复扫描后项目库存观测代次倒退: " + first.revision() + " -> "
                    + second.revision());
        }
        if (!firstClient.areas().equals(secondClient.areas())) {
            throw new AssertionError("重复扫描后客户端区域渲染快照不一致: first=" + firstClient.areas()
                    + ", second=" + secondClient.areas());
        }
        if (!firstClient.equals(secondClient)) {
            throw new AssertionError("重复扫描后客户端材料页渲染字段不一致: first=" + firstClient
                    + ", second=" + secondClient);
        }
    }

    private static ServerSnapshot captureServerSnapshot(
            net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext server,
            String projectId, List<BlockPos> positions) {
        // 项目库存与每个物理容器计数在同一次服务端任务内采样，避免跨 tick 拼出混合状态。
        return server.computeOnServer(instance -> {
            AreaInventoryView inventory = ServerRuntimeRegistry.get(instance).store()
                    .areaInventoryView(projectId).join();
            var level = instance.getPlayerList().getPlayers().getFirst().level();
            List<Long> counts = new ArrayList<>();
            for (BlockPos pos : positions) {
                if (!(level.getBlockEntity(pos) instanceof Container container)) {
                    throw new AssertionError("物理容器已丢失: " + pos);
                }
                long stone = 0L;
                for (int slot = 0; slot < container.getContainerSize(); slot++) {
                    ItemStack stack = container.getItem(slot);
                    if (stack.getItem() == Items.STONE) stone += stack.getCount();
                }
                counts.add(stone);
            }
            return new ServerSnapshot(inventory, List.copyOf(counts));
        });
    }

    private static ClientSnapshot captureClientSnapshot(ClientGameTestContext context, String projectId) {
        StagingAreaRenderer.State.ProjectAreasSnapshot projection = renderingAreas(context, projectId);
        List<StagingAreaRenderer.State.ProjectArea> areas = projection == null
                ? List.of() : projection.areas();
        return context.computeOnClient(client -> {
            if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui)) {
                throw new AssertionError("捕获渲染快照时材料页不在前台");
            }
            MaterialListEntry entry = findEntry(gui, STONE);
            if (entry == null) throw new AssertionError("捕获渲染快照时缺少石头条目");
            return new ClientSnapshot(areas, entry.getCountTotal(), entry.getStagingCount(),
                    entry.getWarehouseCount(), entry.getCountMissing(), entry.getCountAvailable(),
                    gui.getMaterialList().isPreparationKnown());
        });
    }

    /** 触发一次真实生产重扫，轮询到权威基础库存稳定后返回 {毫秒, tick}。 */
    private static long[] rescanAndMeasure(ClientGameTestContext context,
            net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext server,
            String projectId) {
        long startNanos = System.nanoTime();
        long startTick = context.computeOnClient(client ->
                client.player == null ? -1L : client.player.tickCount);
        long revisionBefore = server.computeOnServer(instance -> ServerRuntimeRegistry.get(instance)
                .store().areaInventoryView(projectId).join().revision());
        server.computeOnServer(instance -> {
            ServerRuntimeRegistry.get(instance).areas().rescan(projectId);
            return null;
        });
        for (int elapsed = 0; elapsed < SETTLE_BUDGET_TICKS; elapsed++) {
            boolean settled = server.computeOnServer(instance -> {
                var runtime = ServerRuntimeRegistry.get(instance);
                var view = runtime.store().areaInventoryView(projectId).join();
                return !runtime.areas().hasPendingWork()
                        && view.revision() > revisionBefore
                        && view.known()
                        && view.freshness().isEmpty()
                        && view.staging().getOrDefault(STONE, 0L) == EXPECTED_STONE
                        && runtime.store().findProject(projectId).join()
                                .map(runtime::isMaterialSnapshotCurrent).orElse(false);
            });
            if (settled) {
                long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
                long endTick = context.computeOnClient(client ->
                        client.player == null ? -1L : client.player.tickCount);
                return new long[] {elapsedMs, Math.max(0L, endTick - startTick)};
            }
            context.waitTicks(1);
        }
        throw new AssertionError("备货区扫描在 " + SETTLE_BUDGET_TICKS + " tick 内未收敛到权威存量 "
                + EXPECTED_STONE + ": " + server.computeOnServer(instance -> {
                    var runtime = ServerRuntimeRegistry.get(instance);
                    var view = runtime.store().areaInventoryView(projectId).join();
                    return "known=" + view.known() + ", staging=" + view.staging()
                            + ", pending=" + runtime.areas().hasPendingWork();
                }));
    }

    private record ServerSnapshot(AreaInventoryView inventory, List<Long> containerCounts) {}

    /** 渲染快照排除配置代次等易变元数据，只比较用户可见的区域与材料页渲染字段。 */
    private record ClientSnapshot(List<StagingAreaRenderer.State.ProjectArea> areas,
            long total, long staging, long warehouse, long missing, long available,
            boolean preparationKnown) {}
}
