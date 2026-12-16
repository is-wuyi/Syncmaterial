package net.syncmaterial.syncmaterial.gametest.foundation;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.Container;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.syncmaterial.syncmaterial.adapter.minecraft.FoundationAreaEvents;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.gametest.common.ClientProjectionRecorder;
import net.syncmaterial.syncmaterial.gametest.common.ClientProjectionRecorder.Event;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/**
 * 协议 5 取货新鲜度：用真实发布事件断言，不再每 tick 轮询瞬时联结。
 *
 * <p>稳定 opaque 未知场景先证明真实 togglePickupMode、unavailable 撤高亮、最近观测保留、
 * 服务器静默时客户端自动重试，以及源恢复后收到 32。随后 dirty 场景只断言终态与每条真实
 * 发布的跨渠道不变量，不再依赖撤回、旧观测与警告恰好同 tick 可观测。</p>
 *
 * <p>瞬态判断全部来自 ClientProjectionRecorder 记录的真实发布：观察者在生产协调器之后、
 * 客户端线程逐次快照。测试只在记录与服务器已落定的状态上断言，超时仍然失败。</p>
 */
public final class FoundationPickupFreshnessClientGameTest implements FabricClientGameTest {
    private static final String STONE = "minecraft:stone";

    @Override
    public void runTest(ClientGameTestContext context) {
        String projectId = "foundation-pickup-freshness-" + UUID.randomUUID();
        try (var server = context.worldBuilder().createServer();
             var connection = server.connect()) {
            Objects.requireNonNull(connection, "pickup freshness client connection");
            try {
                waitFor(context, () -> context.computeOnClient(client ->
                        ClientProtocolState.isUsable()), "protocol handshake before project request");
                Fixture fixture = prepareFixture(server, projectId);
                // 记录器必须先于材料清单请求安装：首个权威进度（初始 16）可能在任何 tick
                // 边界之前落地，安装晚了首个 await 就会漏事件；scope 过滤仍在记录器内保持不变。
                ProjectViewClient view = context.computeOnClient(client ->
                        ProjectViewClient.current().orElseThrow());
                try (ClientProjectionRecorder recorder = ClientProjectionRecorder.install(view, projectId)) {
                    context.runOnClient(client -> {
                        if (!SyncMaterialClient.requestMaterialList(projectId)) {
                            throw new AssertionError("Unable to open the real project view");
                        }
                    });
                    context.waitForScreen(GuiMaterialList.class);
                    runStableUnknownScenario(context, server, projectId, fixture, recorder);
                    runDirtyRefreshScenario(context, server, projectId, fixture, recorder);
                }
            } finally {
                context.runOnClient(client -> {
                    ProjectViewClient.current().ifPresent(view -> view.setPickup(projectId, false));
                    ClientSessionManager.pickup().setActive(false);
                    InventoryWatcher.clearContext();
                });
                server.computeOnServer(instance -> {
                    ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
                    if (runtime != null) runtime.store().removeProject(projectId).join();
                    return null;
                });
            }
        } finally {
            context.runOnClient(client -> InventoryWatcher.clearContext());
        }
    }

    /**
     * 稳定未知：真实开启取货并看到 16 高亮，再把被引用容器变成扫描器只读的 opaque 源。
     * 服务端落定后任何仓库读取都必然不是 current，因此 unavailable、撤高亮与最近观测
     * 都是可重复的真实发布，而不是扫描速度的竞态。
     */
    private static void runStableUnknownScenario(ClientGameTestContext context,
            TestDedicatedServerContext server, String projectId, Fixture fixture,
            ClientProjectionRecorder recorder) {
        recorder.await(context, event -> event.preparationKnown()
                        && event.materialWarehouseCount(STONE) == 16L,
                600, "initial known warehouse observation");

        context.runOnClient(client -> {
            GuiMaterialList gui = (GuiMaterialList) ClientScreenAccess.currentScreen(client);
            if (gui == null || !gui.togglePickupMode()) {
                throw new AssertionError("Unable to enable the real pickup mode");
            }
        });
        Event highlighted = recorder.await(context, event -> event.pickupActive()
                        && event.hasWarehouseSnapshot() && !event.warehouseUnavailable()
                        && event.retainedCount(STONE) == 16L
                        && event.renderedContains(fixture.container().getX(),
                        fixture.container().getY(), fixture.container().getZ()),
                600, "pickup highlight for the known source");
        assertRenderedConsistent("known pickup highlight", highlighted);

        int opaqueStart = recorder.size();
        server.computeOnServer(instance -> {
            Container barrel = barrel(instance, fixture.container());
            if (!(barrel instanceof RandomizableContainer randomizable)) {
                throw new AssertionError("pickup freshness fixture barrel is not randomizable");
            }
            randomizable.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON);
            FoundationAreaEvents.containerChanged(instance.getPlayerList().getPlayers().get(0).level(),
                    fixture.container());
            return null;
        });
        awaitServer(context, server, projectId, instance -> stableUnknownSettled(instance, projectId),
                600, "server must settle into a stable opaque/unknown inventory");

        Event unavailable = recorder.awaitAfter(context, opaqueStart,
                event -> event.warehouseUnavailable() && !event.hasWarehouseSnapshot(),
                600, "unavailable completion after the source became opaque");
        if (!unavailable.renderedEmpty()) {
            throw new AssertionError("unavailable must withdraw the rendered pickup highlight: "
                    + unavailable);
        }
        if (unavailable.retainedWarehouse().isEmpty() || unavailable.retainedCount(STONE) != 16L) {
            throw new AssertionError("unavailable must retain the last container observation 16: "
                    + unavailable.retainedWarehouse());
        }

        Event unknown = recorder.awaitAfter(context, opaqueStart,
                event -> !event.preparationKnown(), 600,
                "unknown area inventory must be surfaced instead of presented as known");
        for (Event event : recorder.eventsAfter(opaqueStart)) {
            assertRenderedConsistent("unknown window", event);
            if (event.preparationKnown() && event.materialWarehouseCount(STONE) == 0L) {
                throw new AssertionError("unknown inventory must not be presented as a known zero: "
                        + event);
            }
            if (event.warehouseUnavailable() && event.retainedWarehouse().isEmpty()) {
                throw new AssertionError("withdrawing the highlight must not discard the last obs: "
                        + event);
            }
        }
        if (unavailable.index() < unknown.index()
                && unavailable.materialWarehouseCount(STONE) != 16L) {
            throw new AssertionError("before the unknown progress publication, the material page must"
                    + " keep the last observation 16: " + unavailable.materialWarehouseCounts());
        }

        awaitServer(context, server, projectId, instance ->
                        !runtime(instance).areas().hasPendingWork(),
                600, "server must be quiescent before client retry evidence");
        long revisionBeforeRetry = inventoryRevision(server, projectId);
        int retryStart = recorder.size();
        // 只接受刷新后的新视图代次：同代次的 unavailable 可能仍是落定广播的迟到投递，
        // 不能当作客户端重试证据；重试在 opaque 持续期间每 40 tick 重复，不会漏掉。
        Event retried = recorder.awaitAfter(context, retryStart,
                event -> event.warehouseUnavailable()
                        && event.generation() > unavailable.generation(),
                240, "client must retry pickup refresh while the server publishes nothing");
        long revisionAfterRetry = inventoryRevision(server, projectId);
        if (revisionAfterRetry != revisionBeforeRetry) {
            throw new AssertionError("server inventory changed while proving retry: "
                    + revisionBeforeRetry + " -> " + revisionAfterRetry);
        }
        if (retried.generation() <= unavailable.generation()) {
            throw new AssertionError("automatic retry must refresh the project view generation: "
                    + unavailable.generation() + " -> " + retried.generation());
        }

        // 恢复发布可能在等待服务端落定期间就全部到达，起点必须先于触发记录，否则会漏掉真实发布。
        int recoveryStart = recorder.size();
        server.computeOnServer(instance -> {
            Container barrel = barrel(instance, fixture.container());
            if (barrel instanceof RandomizableContainer randomizable) {
                randomizable.setLootTable(null);
            }
            barrel.setItem(0, new ItemStack(Items.STONE, 32));
            FoundationAreaEvents.containerChanged(instance.getPlayerList().getPlayers().get(0).level(),
                    fixture.container());
            return null;
        });
        awaitServer(context, server, projectId, instance -> recoveredSettled(instance, projectId),
                600, "recovered current inventory with 32 stone");
        Event recovered = recorder.awaitAfter(context, recoveryStart, event ->
                        event.preparationKnown() && !event.warehouseUnavailable()
                        && event.hasWarehouseSnapshot() && event.retainedCount(STONE) == 32L
                        && event.materialWarehouseCount(STONE) == 32L
                        && event.renderedContains(fixture.container().getX(),
                        fixture.container().getY(), fixture.container().getZ()),
                600, "recovered pickup snapshot with 32 stone");
        assertRenderedConsistent("recovered pickup", recovered);

        // 重试会创建新的视图代次；同一视图内，服务端仍可能发布后续暂态 unknown。
        // 成功必须停止“新的重试代次”，但不能把同代次的合法迟到广播误判为客户端重试。
        context.waitTicks(160);
        for (Event event : recorder.eventsAfter(recovered.index())) {
            if (event.warehouseUnavailable() && event.generation() > recovered.generation()) {
                throw new AssertionError("fresh completion must stop all later retries: " + event);
            }
        }
    }

    /**
     * dirty 场景只保留真实终态与每条发布的跨渠道不变量：终态必须 fresh 24 且渲染匹配；
     * 每条 unavailable 发布必须渲染为空并保留最近观测；未知不得被展示为已知零。
     * 撤回高亮的瞬时语义由稳定未知场景与客户端单测承担，不再轮询同 tick 联结。
     */
    private static void runDirtyRefreshScenario(ClientGameTestContext context,
            TestDedicatedServerContext server, String projectId, Fixture fixture,
            ClientProjectionRecorder recorder) {
        int dirtyStart = recorder.size();
        server.computeOnServer(instance -> {
            barrel(instance, fixture.container()).setItem(0, new ItemStack(Items.STONE, 24));
            FoundationAreaEvents.containerChanged(instance.getPlayerList().getPlayers().get(0).level(),
                    fixture.container());
            return null;
        });
        Event terminal = recorder.awaitAfter(context, dirtyStart, event ->
                        event.preparationKnown() && event.hasWarehouseSnapshot()
                        && !event.warehouseUnavailable() && event.retainedCount(STONE) == 24L
                        && event.materialWarehouseCount(STONE) == 24L
                        && event.renderedContains(fixture.container().getX(),
                        fixture.container().getY(), fixture.container().getZ()),
                600, "dirty interval must end in a fresh 24 pickup snapshot");
        assertRenderedConsistent("dirty terminal", terminal);

        for (Event event : recorder.eventsAfter(dirtyStart)) {
            assertRenderedConsistent("dirty interval", event);
            if (event.preparationKnown() && event.materialWarehouseCount(STONE) == 0L) {
                throw new AssertionError("dirty unknown must not be presented as a known zero: "
                        + event);
            }
            if (event.warehouseUnavailable() && event.retainedWarehouse().isEmpty()) {
                throw new AssertionError("dirty withdrawal must keep the last observation: " + event);
            }
        }
    }

    /** store 可用时渲染容器必须来自同一次快照；unavailable 或没有快照时必须不渲染。 */
    private static void assertRenderedConsistent(String phase, Event event) {
        if (event.warehouseUnavailable() || !event.hasWarehouseSnapshot()
                || event.retainedWarehouse().isEmpty()) {
            if (!event.renderedEmpty()) {
                throw new AssertionError(phase
                        + ": stale rendered highlight without an available snapshot: "
                        + event.rendered() + "; " + event);
            }
            return;
        }
        if (event.renderedEmpty()) {
            throw new AssertionError(phase + ": available snapshot is not rendered: " + event);
        }
        for (ClientProjectionRecorder.RenderedContainer rendered : event.rendered()) {
            boolean matched = event.retainedWarehouse().stream().anyMatch(retained ->
                    retained.x() == rendered.x() && retained.y() == rendered.y()
                            && retained.z() == rendered.z());
            if (!matched) {
                throw new AssertionError(phase
                        + ": rendered container is absent from the store snapshot: "
                        + rendered + "; " + event);
            }
        }
    }

    private static Fixture prepareFixture(TestDedicatedServerContext server, String projectId) {
        return server.computeOnServer(instance -> {
            ServerRuntime runtime = runtime(instance);
            var player = instance.getPlayerList().getPlayers().get(0);
            var level = player.level();
            BlockPos container = player.blockPosition().offset(3, 2, 3);
            level.setBlockAndUpdate(container, Blocks.BARREL.defaultBlockState());
            ((Container) level.getBlockEntity(container)).setItem(0, new ItemStack(Items.STONE, 16));
            runtime.store().ingest(new SchematicMetadata(projectId, "Pickup freshness",
                            Path.of("freshness.litematic"), "freshness",
                            new PlayerIdentity(player.getUUID(), player.getName().getString())),
                    List.of(new MaterialCount(STONE, 64)), runtime.interpretationId()).join();
            int warehouse = runtime.store().addArea(null, AreaKind.WAREHOUSE,
                    new AreaSpec("Freshness warehouse", McCompat.dimensionId(level),
                            new AreaBounds(container.getX(), container.getY(), container.getZ(),
                                    container.getX(), container.getY(), container.getZ()))).join().id();
            runtime.store().addWarehouseReference(projectId, warehouse).join();
            return new Fixture(warehouse, container);
        });
    }

    private static Container barrel(MinecraftServer instance, BlockPos pos) {
        var player = instance.getPlayerList().getPlayers().get(0);
        var blockEntity = player.level().getBlockEntity(pos);
        if (!(blockEntity instanceof Container container)) {
            throw new AssertionError("pickup freshness fixture barrel is missing at " + pos);
        }
        return container;
    }

    private static boolean stableUnknownSettled(MinecraftServer instance, String projectId) {
        ServerRuntime runtime = runtime(instance);
        var snapshot = runtime.store().snapshot(projectId).join().orElse(null);
        if (snapshot == null) return false;
        var inventory = snapshot.inventory();
        String world = serverWorld(instance);
        boolean opaqueWarning = runtime.store().warehouseContainers(projectId, world).join().stream()
                .anyMatch(observation -> !observation.warning().isBlank());
        return !runtime.areas().hasPendingWork() && !inventory.known() && opaqueWarning
                && !runtime.areas().isInventoryCurrent(projectId, inventory, world);
    }

    private static boolean recoveredSettled(MinecraftServer instance, String projectId) {
        ServerRuntime runtime = runtime(instance);
        var snapshot = runtime.store().snapshot(projectId).join().orElse(null);
        if (snapshot == null) return false;
        var inventory = snapshot.inventory();
        String world = serverWorld(instance);
        return !runtime.areas().hasPendingWork() && inventory.known()
                && runtime.areas().isInventoryCurrent(projectId, inventory, world)
                && inventory.warehouse().getOrDefault(STONE, 0L) == 32L;
    }

    private static ServerRuntime runtime(MinecraftServer instance) {
        return Objects.requireNonNull(ServerRuntimeRegistry.get(instance),
                "Foundation runtime is not initialised");
    }

    private static String serverWorld(MinecraftServer instance) {
        return McCompat.dimensionId(instance.getPlayerList().getPlayers().get(0).level());
    }

    private static long inventoryRevision(TestDedicatedServerContext server, String projectId) {
        return server.computeOnServer(instance -> runtime(instance).store().snapshot(projectId)
                .join().orElseThrow().inventory().revision());
    }

    private static String inventorySummary(TestDedicatedServerContext server, String projectId) {
        return server.computeOnServer(instance -> runtime(instance).store().snapshot(projectId)
                .join().map(snapshot -> snapshot.inventory().toString()).orElse("missing"));
    }

    private static void waitFor(ClientGameTestContext context, BooleanSupplier condition,
            String message) {
        for (int tick = 0; tick < 300; tick++) {
            if (condition.getAsBoolean()) return;
            context.waitTicks(1);
        }
        throw new AssertionError(message);
    }

    private static void awaitServer(ClientGameTestContext context, TestDedicatedServerContext server,
            String projectId, Function<MinecraftServer, Boolean> condition, int maxTicks,
            String message) {
        for (int tick = 0; ; tick++) {
            if (Boolean.TRUE.equals(server.computeOnServer(condition::apply))) return;
            if (tick >= maxTicks) break;
            context.waitTicks(1);
        }
        throw new AssertionError(message + "; server pending="
                + server.computeOnServer(instance -> runtime(instance).areas().hasPendingWork())
                + ", inventory=" + inventorySummary(server, projectId));
    }

    private record Fixture(int warehouseId, BlockPos container) {}
}
