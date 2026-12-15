package net.syncmaterial.syncmaterial.gametest.foundation;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.adapter.minecraft.FoundationAreaEvents;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.ProjectProgressSnapshot;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.gametest.common.ClientProjectionRecorder;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/** Real dimension teleport must rebuild pickup contents and visible outlines for the same project. */
public final class FoundationDimensionPickupClientGameTest implements FabricClientGameTest {
    private static final String OVERWORLD = "minecraft:overworld";
    private static final String NETHER = "minecraft:the_nether";
    private static final String STONE = "minecraft:stone";

    @Override
    public void runTest(ClientGameTestContext context) {
        String projectId = "foundation-dimension-pickup-" + UUID.randomUUID();
        try (var server = context.worldBuilder().createServer();
             var connection = server.connect()) {
            Objects.requireNonNull(connection, "dimension test client connection");
            try {
                await(context, () -> context.computeOnClient(client -> ClientProtocolState.isUsable()),
                        "protocol handshake");
                Fixture overworld = prepareOverworld(server, projectId);
                await(context, () -> server.computeOnServer(instance -> {
                    ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
                    var inventory = runtime.store().snapshot(projectId).join().orElseThrow().inventory();
                    return inventory.known() && runtime.areas().isInventoryCurrent(projectId, inventory)
                            && inventory.warehouse().getOrDefault(STONE, 0L) == 16;
                }), "initial overworld scan");

                context.runOnClient(client -> {
                    if (!SyncMaterialClient.requestMaterialList(projectId)) {
                        throw new AssertionError("Unable to open the real project material list");
                    }
                });
                context.waitForScreen(GuiMaterialList.class);
                context.runOnClient(client -> {
                    ProjectViewClient.current().orElseThrow().setOutlines(projectId, true);
                    GuiMaterialList gui = (GuiMaterialList) ClientScreenAccess.currentScreen(client);
                    if (!gui.togglePickupMode()) {
                        throw new AssertionError("Unable to enable the real pickup mode");
                    }
                });
                await(context, () -> context.computeOnClient(client ->
                        hasWarehouse(client, projectId, OVERWORLD, overworld.container(), 16)
                                && hasVisibleArea(client, projectId, "Overworld staging", OVERWORLD)),
                        "overworld pickup and outline");
                var oldView = context.computeOnClient(client -> ProjectViewClient.current().orElseThrow()
                        .viewToken(ProjectViewScope.project(projectId)));

                Fixture nether = prepareNether(server, projectId);
                teleportToNether(server);
                await(context, () -> context.computeOnClient(client -> {
                    if (client.player == null || !NETHER.equals(McCompat.dimensionId(client.player.level()))) {
                        return false;
                    }
                    var current = ProjectViewClient.current().orElseThrow()
                            .viewToken(ProjectViewScope.project(projectId));
                    return current != null && current.generation() > oldView.generation();
                }), "client dimension and view-generation transition");
                context.computeOnClient(client -> {
                    assertNoContainer(client, projectId, overworld.container());
                    return null;
                });

                await(context, () -> context.computeOnClient(client ->
                        hasWarehouse(client, projectId, NETHER, nether.container(), 32)
                                && hasVisibleArea(client, projectId, "Nether staging", NETHER)
                                && !hasVisibleArea(client, projectId, "Overworld staging", NETHER)),
                        "nether pickup and outline recovery without reopening the GUI");
                long recoveredGeneration = context.computeOnClient(client -> ProjectViewClient.current()
                        .orElseThrow().viewToken(ProjectViewScope.project(projectId)).generation());

                // 旧维度事件必须先由服务端落定、再以客户端真实收到新发布为证据后才断言隔离。
                // 固定 waitTicks 后直接断言没有变化会在广播尚未到达时空过，不能作为隔离证据。
                long baselinePublication = context.computeOnClient(client -> ProjectViewClient.current()
                        .flatMap(ProjectViewClient::projectStore)
                        .flatMap(store -> store.progress())
                        .map(ProjectProgressSnapshot::publicationSequence).orElse(-1L));
                long revisionBeforeOldWorld = server.computeOnServer(instance -> {
                    ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
                    return runtime.store().snapshot(projectId).join().orElseThrow().inventory().revision();
                });
                ProjectViewClient view = context.computeOnClient(client ->
                        ProjectViewClient.current().orElseThrow());
                try (ClientProjectionRecorder recorder = ClientProjectionRecorder.install(view, projectId)) {
                    server.computeOnServer(instance -> {
                        ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
                        ServerLevel level = instance.getLevel(Level.OVERWORLD);
                        FoundationAreaEvents.containerChanged(level, overworld.container());
                        FoundationAreaEvents.chunkLoaded(level, level.getChunkAt(overworld.container()));
                        runtime.requestBroadcast(projectId);
                        return null;
                    });
                    await(context, () -> server.computeOnServer(instance -> {
                        ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
                        var inventory = runtime.store().snapshot(projectId).join()
                                .orElseThrow().inventory();
                        return !runtime.areas().hasPendingWork()
                                && inventory.revision() > revisionBeforeOldWorld
                                && runtime.areas().isInventoryCurrent(projectId, inventory);
                    }), "old-world event must settle on the server before client assertions");

                    long settledPublication = recorder.allEvents().stream()
                            .mapToLong(ClientProjectionRecorder.Event::progressSequence)
                            .max().orElse(baselinePublication);
                    int settledEvents = recorder.size();
                    server.computeOnServer(instance -> {
                        ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
                        runtime.requestBroadcast(projectId);
                        return null;
                    });
                    recorder.awaitAfter(context, settledEvents,
                            event -> event.progressSequence() > settledPublication, 400,
                            "old-world event must reach the client as a new publication");

                    context.computeOnClient(client -> {
                        var current = ProjectViewClient.current().orElseThrow()
                                .viewToken(ProjectViewScope.project(projectId));
                        if (current == null || current.generation() != recoveredGeneration) {
                            throw new AssertionError(
                                    "old-world event changed the recovered view generation");
                        }
                        if (!hasWarehouse(client, projectId, NETHER, nether.container(), 32)) {
                            throw new AssertionError(
                                    "old-world event corrupted the nether pickup snapshot");
                        }
                        if (!hasVisibleArea(client, projectId, "Nether staging", NETHER)) {
                            throw new AssertionError(
                                    "old-world event removed the nether staging outline");
                        }
                        if (hasVisibleArea(client, projectId, "Overworld staging", NETHER)) {
                            throw new AssertionError(
                                    "old-world staging outline leaked into the nether view");
                        }
                        assertNoContainer(client, projectId, overworld.container());
                        return null;
                    });
                }
            } finally {
                context.runOnClient(client -> {
                    ProjectViewClient.current().ifPresent(view -> {
                        view.setPickup(projectId, false);
                        view.setOutlines(projectId, false);
                    });
                    ClientSessionManager.pickup().setActive(false);
                    InventoryWatcher.clearContext();
                    ClientScreenAccess.showScreen(client, null);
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

    private static Fixture prepareOverworld(TestDedicatedServerContext server, String projectId) {
        return server.computeOnServer(instance -> {
            ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
            var player = instance.getPlayerList().getPlayers().getFirst();
            ServerLevel level = player.level();
            BlockPos staging = player.blockPosition().offset(2, 2, 2);
            BlockPos warehouse = player.blockPosition().offset(5, 2, 5);
            runtime.store().ingest(new SchematicMetadata(projectId, "Dimension pickup",
                            Path.of("dimension-pickup.litematic"), "dimension-pickup",
                            new PlayerIdentity(player.getUUID(), player.getName().getString())),
                    List.of(new MaterialCount(STONE, 64)), runtime.interpretationId()).join();
            Fixture fixture = createFixture(runtime, level, projectId, "Overworld", staging, warehouse, 16);
            runtime.areas().rescan(projectId);
            runtime.requestBroadcast(projectId);
            return fixture;
        });
    }

    private static Fixture prepareNether(TestDedicatedServerContext server, String projectId) {
        return server.computeOnServer(instance -> {
            ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
            ServerLevel level = instance.getLevel(Level.NETHER);
            BlockPos staging = new BlockPos(102, 201, 102);
            BlockPos warehouse = new BlockPos(105, 201, 105);
            Fixture fixture = createFixture(runtime, level, projectId, "Nether", staging, warehouse, 32);
            runtime.areas().rescan(projectId);
            runtime.requestBroadcast(projectId);
            return fixture;
        });
    }

    private static Fixture createFixture(ServerRuntime runtime, ServerLevel level, String projectId,
            String prefix, BlockPos staging, BlockPos warehouse, int count) {
        String world = McCompat.dimensionId(level);
        level.setBlockAndUpdate(staging, Blocks.BARREL.defaultBlockState());
        level.setBlockAndUpdate(warehouse, Blocks.BARREL.defaultBlockState());
        ((Container) level.getBlockEntity(staging)).setItem(0, new ItemStack(Items.STONE, 8));
        ((Container) level.getBlockEntity(warehouse)).setItem(0, new ItemStack(Items.STONE, count));
        int stagingId = runtime.store().addArea(projectId, AreaKind.STAGING_AREA,
                new AreaSpec(prefix + " staging", world, bounds(staging))).join().id();
        int warehouseId = runtime.store().addArea(null, AreaKind.WAREHOUSE,
                new AreaSpec(prefix + " warehouse", world, bounds(warehouse))).join().id();
        runtime.store().addWarehouseReference(projectId, warehouseId).join();
        return new Fixture(stagingId, warehouseId, staging, warehouse);
    }

    private static AreaBounds bounds(BlockPos pos) {
        return new AreaBounds(pos.getX(), pos.getY(), pos.getZ(), pos.getX(), pos.getY(), pos.getZ());
    }

    private static void teleportToNether(TestDedicatedServerContext server) {
        server.runOnServer(instance -> {
            var player = instance.getPlayerList().getPlayers().getFirst();
            ServerLevel nether = instance.getLevel(Level.NETHER);
            int baseY = 200;
            for (int dx = -1; dx <= 3; dx++) {
                for (int dz = -1; dz <= 3; dz++) {
                    nether.setBlock(new BlockPos(100 + dx, baseY - 1, 100 + dz),
                            Blocks.STONE.defaultBlockState(), 3);
                    for (int dy = 0; dy <= 2; dy++) {
                        nether.setBlock(new BlockPos(100 + dx, baseY + dy, 100 + dz),
                                Blocks.AIR.defaultBlockState(), 3);
                    }
                }
            }
            player.teleportTo(nether, 100.5, baseY, 100.5, java.util.Set.of(), 0f, 0f, true);
        });
    }

    private static boolean hasWarehouse(Minecraft client, String projectId, String world,
            BlockPos container, long count) {
        if (!ClientSessionManager.pickup().isActive()) return false;
        var store = ProjectViewClient.current().flatMap(ProjectViewClient::projectStore).orElse(null);
        if (store == null || !store.hasWarehouseSnapshot() || store.warehouseUnavailable()
                || !world.equals(store.warehouseWorld())) return false;
        boolean authoritative = store.warehouse().stream().anyMatch(observation ->
                observation.key().world().equals(world)
                        && observation.key().x() == container.getX()
                        && observation.key().y() == container.getY()
                        && observation.key().z() == container.getZ()
                        && observation.counts().getOrDefault(STONE, 0L) == count);
        var rendered = StagingAreaRenderer.getInstance().getProjectWarehouseContainers(projectId);
        return authoritative && rendered != null && rendered.loaded() && world.equals(rendered.world())
                && rendered.entries().stream().anyMatch(entry -> entry.posX() == container.getX()
                && entry.posY() == container.getY() && entry.posZ() == container.getZ());
    }

    private static void assertNoContainer(Minecraft client, String projectId, BlockPos container) {
        var rendered = StagingAreaRenderer.getInstance().getProjectWarehouseContainers(projectId);
        if (rendered != null && rendered.entries().stream().anyMatch(entry ->
                entry.posX() == container.getX() && entry.posY() == container.getY()
                        && entry.posZ() == container.getZ())) {
            throw new AssertionError("Old-dimension pickup container survived the view transition");
        }
    }

    private static boolean hasVisibleArea(Minecraft client, String projectId, String name, String world) {
        var state = ClientSessionManager.current().orElseThrow().rendering();
        if (!state.isRenderEnabled(projectId)) return false;
        return state.allProjectAreas().stream()
                .filter(snapshot -> snapshot.projectId().equals(projectId))
                .flatMap(snapshot -> snapshot.areas().stream())
                .anyMatch(area -> area.name().equals(name) && world.equals(area.world()));
    }

    private static void await(ClientGameTestContext context, BooleanSupplier condition, String message) {
        for (int tick = 0; tick < 400; tick++) {
            if (condition.getAsBoolean()) return;
            context.waitTicks(1);
        }
        String detail = context.computeOnClient(client -> ProjectViewClient.current()
                .flatMap(ProjectViewClient::projectStore).map(store -> "scope=" + store.scope()
                        + ", generation=" + ProjectViewClient.current().orElseThrow()
                        .viewToken(store.scope()) + ", world=" + store.warehouseWorld()
                        + ", unavailable=" + store.warehouseUnavailable()
                        + ", containers=" + store.warehouse()
                        + ", configuredAreas=" + store.configuration("LIST")
                        + ", rendered=" + StagingAreaRenderer.getInstance().getWarehouseContainers()
                        + ", renderEnabled=" + ClientSessionManager.current().orElseThrow().rendering()
                        .isRenderEnabled(store.scope().projectId())
                        + ", projectedAreas=" + ClientSessionManager.current().orElseThrow().rendering()
                        .allProjectAreas())
                .orElse("no project view"));
        throw new AssertionError(message + "; " + detail);
    }

    private record Fixture(int stagingId, int warehouseId, BlockPos staging, BlockPos container) {}
}
