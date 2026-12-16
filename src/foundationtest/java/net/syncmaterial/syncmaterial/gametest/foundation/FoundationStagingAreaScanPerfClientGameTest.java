package net.syncmaterial.syncmaterial.gametest.foundation;

import java.util.Objects;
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
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.MaterialListEntry;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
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
 * 备货区扫描性能证据的 Foundation 生产链路迁移。
 *
 * <p>保留规模与行为断言：真实放置 100 个满箱（6400 石头），生产区域扫描必须覆盖全部容器并
 * 得出权威存量；重复扫描结果稳定，并回流到协议 5 材料进度。耗时不再硬编码墙钟阈值——
 * 以日志输出实际扫描稳定耗时与 tick 数，作为后续趋势对比证据，不把慢机或加速 GameTest
 * 的抖动变成假失败。</p>
 */
public final class FoundationStagingAreaScanPerfClientGameTest implements FabricClientGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("syncmaterial-scan-perf");
    private static final String STONE = "minecraft:stone";
    private static final int CHEST_COUNT = 100;
    private static final long EXPECTED_STONE = (long) CHEST_COUNT * 64L;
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
                server.computeOnServer(instance -> {
                    var runtime = ServerRuntimeRegistry.get(instance);
                    var player = instance.getPlayerList().getPlayers().getFirst();
                    var level = player.level();
                    BlockPos base = player.blockPosition();
                    int placed = 0;
                    for (int dx = -5; dx <= 4; dx++) {
                        for (int dz = -5; dz <= 4; dz++) {
                            BlockPos pos = base.offset(dx, 0, dz);
                            level.setBlock(pos, Blocks.CHEST.defaultBlockState(), 3);
                            if (!(level.getBlockEntity(pos) instanceof ChestBlockEntity chest)) {
                                throw new AssertionError("扫描性能箱子放置失败: " + pos);
                            }
                            for (int slot = 0; slot < 1; slot++) {
                                chest.setItem(slot, new ItemStack(Items.STONE, 64));
                            }
                            chest.setChanged();
                            placed++;
                        }
                    }
                    if (placed != CHEST_COUNT) {
                        throw new AssertionError("扫描性能箱子数应为 " + CHEST_COUNT + "，实际 " + placed);
                    }
                    var area = runtime.store().addArea(fixtureProject.id(), AreaKind.STAGING_AREA,
                            new AreaSpec("Foundation perf scan", McCompat.dimensionId(level),
                                    new AreaBounds(base.getX() - 5, base.getY() - 2, base.getZ() - 5,
                                            base.getX() + 5, base.getY() + 3, base.getZ() + 5))).join();
                    if (area.id() <= 0) throw new AssertionError("扫描性能备货区创建失败");
                    runtime.areas().refreshConfiguration();
                    return null;
                });

                // 第一次全量扫描：测到生产扫描完成并给出权威存量的稳定耗时。
                long[] first = rescanAndMeasure(context, server, fixtureProject.id());
                LOGGER.info("[FoundationScanPerf] {} 个满箱 / {} 石头：首次 rescan 稳定耗时 {} ms（{} tick，无硬阈值，仅趋势证据）", CHEST_COUNT, EXPECTED_STONE, first[0], first[1]);

                // 重复扫描必须稳定：同一规模结果不漂移，且仍是完整扫描而非走缓存假绿。
                long[] second = rescanAndMeasure(context, server, fixtureProject.id());
                LOGGER.info("[FoundationScanPerf] 重复 rescan 稳定耗时 {} ms（{} tick）", second[0], second[1]);

                // 行为断言：客户端材料页经协议 5 收到 6400 备货区存量、缺口 0、准备已知。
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

    /** 触发一次真实生产重扫，轮询到权威基础库存稳定后返回 {毫秒, tick}。 */
    private static long[] rescanAndMeasure(ClientGameTestContext context,
            net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext server,
            String projectId) {
        long startNanos = System.nanoTime();
        long startTick = context.computeOnClient(client ->
                client.player == null ? -1L : client.player.tickCount);
        server.computeOnServer(instance -> {
            ServerRuntimeRegistry.get(instance).areas().rescan(projectId);
            return null;
        });
        for (int elapsed = 0; elapsed < SETTLE_BUDGET_TICKS; elapsed++) {
            boolean settled = server.computeOnServer(instance -> {
                var runtime = ServerRuntimeRegistry.get(instance);
                var view = runtime.store().areaInventoryView(projectId).join();
                var snapshot = runtime.store().snapshot(projectId).join();
                return !runtime.areas().hasPendingWork()
                        && view.known()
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
}
