package net.syncmaterial.syncmaterial.gametest.foundation;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.PickupHighlight;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaInventoryView;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.JoinCollaborationC2SPacket;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/**
 * Shared helpers for the migrated Foundation warehouse/pickup client scenarios.
 *
 * <p>Every fixture path here is production: the project is imported by real discovery,
 * warehouse areas are real store rows scanned from real block entities, claims travel
 * through the real C2S packet, and pickup mode is toggled by {@link GuiMaterialList}'s
 * production button method. Only world placement and polling helpers live in this class.</p>
 */
final class FoundationWarehouseScenarios {
    static final String PLAYER = FoundationStoreFixture.OWNER_NAME;
    static final int STEP_TICKS = 5;
    static final int STEP_LIMIT = 240;

    /** A real global warehouse row, its dimension and its inclusive corner order. */
    record Warehouse(String world, int id, BlockPos pos1, BlockPos pos2) {}

    private FoundationWarehouseScenarios() {}

    static void awaitHandshake(ClientGameTestContext ctx) {
        await(ctx, "protocol handshake", () -> ctx.computeOnClient(client ->
                ClientProtocolState.isUsable()));
    }

    static FoundationStoreFixture.Project seedProject(ClientGameTestContext ctx,
            TestDedicatedServerContext server, String label, long required) {
        return FoundationStoreFixture.seedProject(ctx, server, label, Blocks.STONE, required);
    }

    /** Places a real chest with the given slot stacks before its warehouse area is created. */
    static void placeChest(TestDedicatedServerContext server, BlockPos pos, List<ItemStack> stacks) {
        server.computeOnServer(instance -> {
            ServerLevel level = requirePlayer(instance).level();
            level.setBlockAndUpdate(pos, Blocks.CHEST.defaultBlockState());
            BlockEntity entity = level.getBlockEntity(pos);
            if (!(entity instanceof ChestBlockEntity chest)) {
                throw new AssertionError("仓库夹具箱子未创建: " + pos);
            }
            for (int slot = 0; slot < stacks.size(); slot++) {
                chest.setItem(slot, stacks.get(slot));
            }
            chest.setChanged();
            return null;
        });
    }

    static void setChestSlot(TestDedicatedServerContext server, BlockPos pos, int slot, ItemStack stack) {
        server.computeOnServer(instance -> {
            ServerLevel level = requirePlayer(instance).level();
            if (!(level.getBlockEntity(pos) instanceof ChestBlockEntity chest)) {
                throw new AssertionError("仓库箱子方块实体丢失: " + pos);
            }
            chest.setItem(slot, stack);
            chest.setChanged();
            return null;
        });
    }

    static Warehouse addWarehouse(TestDedicatedServerContext server, String projectId,
            String name, BlockPos pos1, BlockPos pos2, boolean referenced) {
        return server.computeOnServer(instance -> {
            ServerRuntime runtime = runtime(instance);
            String world = McCompat.dimensionId(requirePlayer(instance).level());
            var area = runtime.store().addArea(null, AreaKind.WAREHOUSE, new AreaSpec(name, world,
                    new AreaBounds(pos1.getX(), pos1.getY(), pos1.getZ(),
                            pos2.getX(), pos2.getY(), pos2.getZ()))).join();
            if (referenced) {
                runtime.store().addWarehouseReference(projectId, area.id()).join();
            }
            requestRescan(runtime, projectId);
            return new Warehouse(world, area.id(), pos1, pos2);
        });
    }

    /** Production rescan request plus a broadcast so authoritative area views re-publish. */
    static void requestRescan(TestDedicatedServerContext server, String projectId) {
        server.computeOnServer(instance -> {
            requestRescan(runtime(instance), projectId);
            return null;
        });
    }

    private static void requestRescan(ServerRuntime runtime, String projectId) {
        runtime.areas().rescan(projectId);
        runtime.requestBroadcast(projectId);
    }

    static void awaitWarehouseInventory(ClientGameTestContext ctx,
            TestDedicatedServerContext server, String projectId, Map<String, Long> expected) {
        AreaInventoryView last = null;
        for (int step = 0; step < STEP_LIMIT; step++) {
            AreaInventoryView current = server.computeOnServer(instance -> runtime(instance).store()
                    .areaInventoryView(projectId).join());
            last = current;
            if (current.known() && expected.entrySet().stream()
                    .allMatch(entry -> current.warehouse().getOrDefault(entry.getKey(), 0L)
                            .equals(entry.getValue()))) {
                return;
            }
            ctx.waitTicks(STEP_TICKS);
        }
        throw new AssertionError("Foundation 真实仓库扫描等待超时: expected=" + expected
                + ", known=" + (last != null && last.known())
                + ", warehouse=" + (last == null ? "null" : last.warehouse())
                + ", staging=" + (last == null ? "null" : last.staging())
                + ", freshness=" + (last == null ? "null" : last.freshness())
                + ", project=" + projectId);
    }

    static GuiMaterialList openMaterialList(ClientGameTestContext ctx, String projectId) {
        ctx.runOnClient(client -> {
            if (!SyncMaterialClient.requestMaterialList(projectId)) {
                throw new AssertionError("无法打开真实项目材料清单: " + projectId);
            }
        });
        ctx.waitForScreen(GuiMaterialList.class);
        return ctx.computeOnClient(client -> {
            if (!(ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui)) {
                throw new AssertionError("材料清单界面未打开");
            }
            return gui;
        });
    }

    /** Real C2S claim; the caller still awaits the authoritative material entry state. */
    static void claim(TestDedicatedServerContext server, ClientGameTestContext ctx,
            String projectId, int materialId) {
        ctx.runOnClient(client -> ClientPlayNetworking.send(
                new JoinCollaborationC2SPacket(projectId, materialId, Map.of())));
        await(ctx, "real collaboration claim", () -> server.computeOnServer(instance ->
                !runtime(instance).store().claims(projectId).join().isEmpty()));
    }

    static boolean entryWarehouseCount(ClientGameTestContext ctx, int materialId, long expected,
            boolean requireClaimed) {
        return ctx.computeOnClient(client -> {
            GuiMaterialList gui = activeMaterialList(client);
            if (gui == null) return false;
            var entry = entry(gui, materialId);
            return entry != null && entry.getWarehouseCount() == expected
                    && (!requireClaimed || entry.isCurrentPlayerClaimed());
        });
    }

    /** Production GuiMaterialList toggle; asserts the real button method accepted the target state. */
    static void togglePickup(ClientGameTestContext ctx, boolean expectedActive) {
        boolean next = ctx.computeOnClient(client -> {
            GuiMaterialList gui = activeMaterialList(client);
            if (gui == null) throw new AssertionError("材料清单未打开，无法切换取货模式");
            return gui.togglePickupMode();
        });
        if (next != expectedActive) {
            throw new AssertionError("生产 togglePickupMode 返回 " + next + "，期望 " + expectedActive);
        }
    }

    static boolean pickupActive(ClientGameTestContext ctx) {
        return ctx.computeOnClient(client -> ClientSessionManager.pickup().isActive());
    }

    static Map<String, Long> pickupNeeds(ClientGameTestContext ctx) {
        return ctx.computeOnClient(client -> Map.copyOf(ClientSessionManager.pickup().getNeeds()));
    }

    static List<net.syncmaterial.syncmaterial.network.WarehouseContainerResponseS2CPacket.ContainerEntry>
            warehouseContainers(ClientGameTestContext ctx) {
        return ctx.computeOnClient(client -> StagingAreaRenderer.getInstance().getWarehouseContainers());
    }

    static boolean describesContainer(ClientGameTestContext ctx, BlockPos pos, String itemId) {
        return warehouseContainers(ctx).stream().anyMatch(container ->
                container.posX() == pos.getX() && container.posY() == pos.getY()
                        && container.posZ() == pos.getZ() && container.itemIds().contains(itemId));
    }

    static void openChestMenu(TestDedicatedServerContext server, BlockPos pos) {
        server.computeOnServer(instance -> {
            ServerPlayer player = requirePlayer(instance);
            ServerLevel level = player.level();
            var provider = level.getBlockState(pos).getMenuProvider(level, pos);
            if (provider == null) throw new AssertionError("箱子未提供 MenuProvider: " + pos);
            player.openMenu(provider);
            return null;
        });
    }

    static void waitForContainerScreen(ClientGameTestContext ctx) {
        await(ctx, "real container screen", () -> ctx.computeOnClient(client ->
                ClientScreenAccess.currentScreen(client)
                        instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?>));
    }

    static void closeScreen(ClientGameTestContext ctx) {
        ctx.runOnClient(client -> ClientScreenAccess.showScreen(client, null));
        ctx.waitTicks(2);
    }

    static void cleanup(TestDedicatedServerContext server, FoundationStoreFixture.Project project,
            Warehouse... warehouses) {
        server.computeOnServer(instance -> {
            ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
            if (runtime != null && runtime.isOpen()) {
                var catalog = runtime.store().areaCatalog().join();
                for (Warehouse warehouse : warehouses) {
                    if (warehouse != null && catalog.findArea(warehouse.id()).isPresent()) {
                        runtime.store().removeArea(null, AreaKind.WAREHOUSE, warehouse.id()).join();
                    }
                }
                runtime.requestBroadcast(project.id());
            }
            return null;
        });
        FoundationStoreFixture.cleanup(server, project, null);
    }

    static void clearClientState(ClientGameTestContext ctx) {
        ctx.runOnClient(client -> {
            ClientScreenAccess.showScreen(client, null);
            ClientSessionManager.pickup().clear();
            PickupHighlight.invalidate();
            StagingAreaRenderer.getInstance().clearWarehouseContainers();
            InventoryWatcher.clearContext();
        });
    }

    static void await(ClientGameTestContext ctx, String phase, BooleanSupplier condition) {
        for (int step = 0; step < STEP_LIMIT; step++) {
            if (condition.getAsBoolean()) return;
            ctx.waitTicks(STEP_TICKS);
        }
        throw new AssertionError("Foundation 场景等待超时: " + phase);
    }

    static net.syncmaterial.syncmaterial.core.AreaDefinition area(
            TestDedicatedServerContext server, int areaId) {
        return server.computeOnServer(instance -> runtime(instance).store().areaCatalog().join()
                .findArea(areaId).orElse(null));
    }

    static boolean projectReferencesWarehouse(TestDedicatedServerContext server,
            String projectId, int warehouseId) {
        return server.computeOnServer(instance -> runtime(instance).store().areaCatalog().join()
                .referencedWarehouseIds(projectId).contains(warehouseId));
    }

    static boolean anyProjectReferencesWarehouse(TestDedicatedServerContext server, int warehouseId) {
        return server.computeOnServer(instance -> runtime(instance).store().areaCatalog().join()
                .warehouseReferences().values().stream().anyMatch(ids -> ids.contains(warehouseId)));
    }

    static BlockPos interiorPoint(net.syncmaterial.syncmaterial.core.AreaDefinition area) {
        var bounds = area.bounds();
        return new BlockPos((bounds.minX() + bounds.maxX()) / 2, bounds.minY(),
                (bounds.minZ() + bounds.maxZ()) / 2);
    }

    static ServerRuntime runtime(MinecraftServer server) {
        ServerRuntime runtime = ServerRuntimeRegistry.get(server);
        if (runtime == null) throw new AssertionError("Foundation runtime 未安装");
        return runtime;
    }

    static ServerPlayer requirePlayer(MinecraftServer server) {
        ServerPlayer player = server.getPlayerList().getPlayerByName(PLAYER);
        if (player == null) throw new AssertionError("测试玩家 " + PLAYER + " 不在线");
        return player;
    }

    static GuiMaterialList activeMaterialList(net.minecraft.client.Minecraft client) {
        return ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui ? gui : null;
    }

    static net.syncmaterial.syncmaterial.client.gui.MaterialListEntry entry(GuiMaterialList gui,
            int materialId) {
        for (var entry : gui.getMaterialList().getMaterialsAll()) {
            if (entry.getDatabaseId() == materialId) return entry;
        }
        return null;
    }

    static ItemStack stack(net.minecraft.world.item.Item item, int count) {
        return new ItemStack(item, count);
    }

    static final String STONE = "minecraft:stone";
    static final String DIRT = "minecraft:dirt";
    static final net.minecraft.world.item.Item STONE_ITEM = Items.STONE;
    static final net.minecraft.world.item.Item DIRT_ITEM = Items.DIRT;
}