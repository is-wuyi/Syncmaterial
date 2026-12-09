package net.syncmaterial.syncmaterial.gametest.foundation;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.adapter.minecraft.FoundationAreaEvents;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/** Protocol-5 pickup must withdraw unavailable containers and recover a fresh projection. */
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
                context.runOnClient(client -> {
                    if (!SyncMaterialClient.requestMaterialList(projectId)) {
                        throw new AssertionError("Unable to open the real project view");
                    }
                });
                context.waitForScreen(GuiMaterialList.class);
                waitFor(context, () -> context.computeOnClient(client -> {
                    if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui)) {
                        return false;
                    }
                    return gui.getMaterialList().isPreparationKnown()
                            && gui.getMaterialList().getMaterialsAll().stream().anyMatch(entry ->
                            entry.getWarehouseCount() == 16);
                }), "initial scanned warehouse");

                // First enable pickup while the existing source is already dirty. The server
                // rejects that revision; the client itself must retry while pickup remains on.
                server.computeOnServer(instance -> {
                    var level = instance.getPlayerList().getPlayers().get(0).level();
                    ((Container) level.getBlockEntity(fixture.container())).setItem(0,
                            new ItemStack(Items.STONE, 24));
                    FoundationAreaEvents.containerChanged(level, fixture.container());
                    return null;
                });
                context.runOnClient(client -> {
                    GuiMaterialList gui = (GuiMaterialList) ClientScreenAccess.currentScreen(client);
                    if (!gui.togglePickupMode()) {
                        throw new AssertionError("Unable to enable the real pickup mode");
                    }
                });
                waitFor(context, () -> context.computeOnClient(client ->
                        ProjectViewClient.current().flatMap(ProjectViewClient::projectStore)
                                .map(store -> store.warehouseUnavailable()
                                        && !store.hasWarehouseSnapshot())
                                .orElse(false)), "unavailable response for initial pickup");
                waitFor(context, () -> hasContainerCount(projectId, 24),
                        "automatic retry after scanner recovery without another user action");

                // A later dirty interval must remove the previous highlighter immediately,
                // not retain it until a newer COMPLETE arrives. Observe the actual failed
                // completion instead of assuming a slow scanner leaves a polling window.
                try (WithdrawalObserver withdrew = observeWithdrawal(projectId)) {
                    server.computeOnServer(instance -> {
                        var level = instance.getPlayerList().getPlayers().get(0).level();
                        ((Container) level.getBlockEntity(fixture.container())).setItem(0,
                                new ItemStack(Items.STONE, 32));
                        FoundationAreaEvents.containerChanged(level, fixture.container());
                        return null;
                    });
                    waitFor(context, () -> context.computeOnClient(client -> {
                        if (!withdrew.isWithdrawn()) return false;
                        if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui)) {
                            return false;
                        }
                        return gui.getMaterialList().getMaterialsAll().stream().anyMatch(entry ->
                                entry.getWarehouseCount() == 24)
                                && !gui.getFreshnessWarnings().isEmpty();
                    }), "withdraw stale highlight while retaining last-known material observation");
                    waitFor(context, () -> hasContainerCount(projectId, 32),
                            "fresh highlighter after a later scan");
                }
            } finally {
                context.runOnClient(client -> {
                    ProjectViewClient.current().ifPresent(view -> view.setPickup(projectId, false));
                    net.syncmaterial.syncmaterial.client.session.ClientSessionManager.pickup().setActive(false);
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

    private static Fixture prepareFixture(TestDedicatedServerContext server, String projectId) {
        return server.computeOnServer(instance -> {
            ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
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

    /** Observes the real post-coordinator withdrawal without replacing any production listener. */
    private static WithdrawalObserver observeWithdrawal(String projectId) {
        AtomicBoolean withdrew = new AtomicBoolean();
        AutoCloseable registration = ProjectViewClient.current().orElseThrow().addStateObserver(store -> {
            if (store.scope() != null && projectId.equals(store.scope().projectId())
                    && store.warehouseUnavailable()
                    && StagingAreaRenderer.getInstance().getWarehouseContainers().isEmpty()) {
                withdrew.set(true);
            }
        });
        return new WithdrawalObserver(withdrew, registration);
    }

    private record WithdrawalObserver(AtomicBoolean withdrew, AutoCloseable registration)
            implements AutoCloseable {
        private boolean isWithdrawn() {
            return withdrew.get();
        }

        @Override
        public void close() {
            try {
                registration.close();
            } catch (Exception failure) {
                throw new AssertionError("Unable to unregister pickup state observer", failure);
            }
        }
    }

    private static boolean hasContainerCount(String projectId, long count) {
        if (!net.syncmaterial.syncmaterial.client.session.ClientSessionManager.pickup().isActive()) {
            return false;
        }
        return ProjectViewClient.current().flatMap(ProjectViewClient::projectStore)
                .map(store -> store.scope() != null && projectId.equals(store.scope().projectId())
                        && !store.warehouseUnavailable() && store.hasWarehouseSnapshot()
                        && store.warehouse().stream().anyMatch(observation ->
                        observation.counts().getOrDefault(STONE, 0L) == count))
                .orElse(false)
                && StagingAreaRenderer.getInstance().getWarehouseContainers().stream()
                .anyMatch(entry -> ProjectViewClient.current()
                        .flatMap(ProjectViewClient::projectStore).stream()
                        .flatMap(store -> store.warehouse().stream())
                        .filter(observation -> observation.key().x() == entry.posX()
                                && observation.key().y() == entry.posY()
                                && observation.key().z() == entry.posZ())
                        .findFirst().map(observation -> observation.presentItemIds().stream()
                                .map(String::valueOf).allMatch(entry.itemIds()::contains))
                        .orElse(false));
    }

    private static net.minecraft.client.Minecraft client() {
        return net.minecraft.client.Minecraft.getInstance();
    }

    private static void waitFor(ClientGameTestContext context, BooleanSupplier condition,
            String message) {
        for (int tick = 0; tick < 300; tick++) {
            if (condition.getAsBoolean()) return;
            context.waitTicks(1);
        }
        String detail = context.computeOnClient(client -> ProjectViewClient.current()
                .flatMap(ProjectViewClient::projectStore).map(store -> "scope=" + store.scope()
                        + ", unavailable=" + store.warehouseUnavailable()
                        + ", snapshot=" + store.hasWarehouseSnapshot()
                        + ", containers=" + store.warehouse()
                        + ", rendered=" + StagingAreaRenderer.getInstance().getWarehouseContainers())
                .orElse("no current project view"));
        throw new AssertionError(message + "; " + detail);
    }

    private record Fixture(int warehouseId, BlockPos container) {}
}
