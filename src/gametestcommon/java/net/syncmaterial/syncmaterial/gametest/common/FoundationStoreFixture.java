package net.syncmaterial.syncmaterial.gametest.common;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaInventoryView;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.core.MaterialSnapshot;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.ProjectSnapshot;
import net.syncmaterial.syncmaterial.core.TeamAction;
import net.syncmaterial.syncmaterial.core.TeamCommand;
import net.syncmaterial.syncmaterial.core.TeamOutcome;
import net.syncmaterial.syncmaterial.core.TeamState;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/**
 * 可复用的 Foundation 生产 store 夹具。
 *
 * <p>数据全部来自生产链路：真实 {@code syncmatica/placements.json} + 真实压缩 litematic 经
 * {@code PlacementsDiscovery -> IngestService -> SqliteProjectStore} 导入；区域与容器库存经
 * {@code AreaScanService} 扫描真实方块实体；玩家背包经真实 {@code InventoryUpdateC2SPacket}
 * 回流；团队经真实 {@code TeamManagementService}/{@code SqliteProjectStore}。
 * 不写旧库、不构造伪造网络包，也不直接向 store 插入行。</p>
 */
public final class FoundationStoreFixture {
    public static final String OWNER_NAME = "Player0";
    private static final int STEP_TICKS = 5;
    private static final int STEP_LIMIT = 240;

    private FoundationStoreFixture() {}

    /** 一个已经通过真实发现/导入提交的 Foundation 项目。 */
    public record Project(String id, String name, String itemId, long required, int materialId,
                          Path placementsFile, Path schematicFile) {}

    /** 项目备货区与全局仓库（含真实桶方块位置）。 */
    public record Areas(String world, int stagingId, int warehouseId,
                        BlockPos stagingPos, BlockPos warehousePos) {}

    /** 区域扫描得到的真实库存计数。 */
    public record Inventory(long staging, long warehouse) {}

    /**
     * 写入真实 placements/litematic 并等待生产发现导入提交；只断言文件与发现结果，不动 store。
     */
    public static Project seedProject(ClientGameTestContext ctx, TestDedicatedServerContext server,
            String label, Block block, long required) {
        String projectId = "foundation-" + label + "-" + UUID.randomUUID();
        String displayName = "Foundation " + label;
        String itemId = itemId(block);
        String hash = UUID.randomUUID().toString();
        Path schematicFile = FabricLoader.getInstance().getGameDir().resolve("syncmatics")
                .toAbsolutePath().normalize().resolve(hash + ".litematic");
        String placementsText = placementsDocument(projectId, hash, displayName);
        server.computeOnServer(instance -> {
            try {
                Files.createDirectories(schematicFile.getParent());
                LitematicFixtures.writeSchematic(schematicFile, block, Math.toIntExact(required));
                Path placementsFile = placementsFile(runtime(instance));
                Files.createDirectories(placementsFile.getParent());
                if (Files.isRegularFile(placementsFile)) {
                    assertEmptyWorld(placementsFile);
                }
                Files.writeString(placementsFile, placementsText);
            } catch (IOException error) {
                throw new AssertionError("无法写入 Foundation 真实发现夹具", error);
            }
            return null;
        });
        await(ctx, "真实 placements 发现导入", () -> server.computeOnServer(instance -> {
            ServerRuntime runtime = runtime(instance);
            return runtime.store().findProject(projectId).join()
                    .filter(project -> project.hash().equals(hash))
                    .filter(runtime::isMaterialSnapshotCurrent)
                    .isPresent();
        }));
        MaterialSnapshot material = server.computeOnServer(instance -> {
            ProjectSnapshot project = runtime(instance).store().findProject(projectId).join()
                    .orElseThrow(() -> new AssertionError("真实发现的项目不存在: " + projectId));
            TeamState team = runtime(instance).store().teamState(projectId).join()
                    .orElseThrow(() -> new AssertionError("真实导入缺少团队状态: " + projectId));
            if (team.owner() == null || !OWNER_NAME.equals(team.owner().name())) {
                throw new AssertionError("真实导入的团队负责人不是 " + OWNER_NAME + ": " + team);
            }
            return project.materials().stream()
                    .filter(value -> value.itemId().equals(itemId))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("真实导入缺少材料 " + itemId));
        });
        Path placementsFile = server.computeOnServer(instance -> placementsFile(runtime(instance)));
        return new Project(projectId, displayName, itemId, required, material.id(),
                placementsFile, schematicFile);
    }

    /**
     * 用真实方块实体创建项目备货区与全局仓库，触发生产区域扫描并等待权威库存。
     */
    public static Areas addAreas(ClientGameTestContext ctx, TestDedicatedServerContext server,
            Project project, Block block, long stagingCount, long warehouseCount) {
        Item item = item(block);
        Areas areas = server.computeOnServer(instance -> {
            ServerRuntime runtime = runtime(instance);
            ServerPlayer player = requirePlayer(instance);
            ServerLevel level = player.level();
            int x = (player.getBlockX() >> 4) << 4;
            int z = (player.getBlockZ() >> 4) << 4;
            int y = player.getBlockY() + 3;
            BlockPos stagingPos = new BlockPos(x + 2, y, z + 2);
            BlockPos warehousePos = new BlockPos(x + 6, y, z + 2);
            fillBarrel(level, stagingPos, item, stagingCount);
            fillBarrel(level, warehousePos, item, warehouseCount);
            String world = McCompat.dimensionId(level);
            var staging = runtime.store().addArea(project.id(), AreaKind.STAGING_AREA,
                    new AreaSpec("Fixture staging " + project.id(), world,
                            new AreaBounds(x + 1, y, z + 1, x + 3, y, z + 3))).join();
            var warehouse = runtime.store().addArea(null, AreaKind.WAREHOUSE,
                    new AreaSpec("Fixture warehouse " + project.id(), world,
                            new AreaBounds(x + 5, y, z + 1, x + 7, y, z + 3))).join();
            runtime.store().addWarehouseReference(project.id(), warehouse.id()).join();
            runtime.areas().rescan(project.id());
            runtime.requestBroadcast(project.id());
            return new Areas(world, staging.id(), warehouse.id(), stagingPos, warehousePos);
        });
        await(ctx, "真实区域扫描库存", () -> server.computeOnServer(instance -> {
            AreaInventoryView view = runtime(instance).store().areaInventoryView(project.id()).join();
            return view.known()
                    && view.staging().getOrDefault(project.itemId(), 0L) == stagingCount
                    && view.warehouse().getOrDefault(project.itemId(), 0L) == warehouseCount;
        }));
        return areas;
    }

    /** 生产 store 里某玩家对该项目材料的持久化背包行（包含显式 0 观测）。 */
    public static Map<Integer, Long> persistedInventory(TestDedicatedServerContext server,
            Project project, UUID playerId) {
        return server.computeOnServer(instance -> runtime(instance).store()
                .inventory(project.id(), identity(instance, playerId)).join());
    }

    /** 运行期在线背包观测值（连接代次、新鲜度不满足时返回 0）。 */
    public static long onlineCount(TestDedicatedServerContext server, Project project, UUID playerId) {
        return server.computeOnServer(instance ->
                runtime(instance).inventoryCount(playerId, project.id(), project.materialId()));
    }

    /** 当前服务端连接代次；断开后为 0。 */
    public static long connection(TestDedicatedServerContext server, UUID playerId) {
        return server.computeOnServer(instance -> runtime(instance).connection(playerId));
    }

    /** 生产团队状态（真实 ingest 建立的负责人 + 后续命令提交）。 */
    public static TeamState teamState(TestDedicatedServerContext server, Project project) {
        return server.computeOnServer(instance -> runtime(instance).store()
                .teamState(project.id()).join()
                .orElseThrow(() -> new AssertionError("项目没有团队状态: " + project.id())));
    }

    /** 通过生产 TeamManagementService 分配材料，供多人/仓库线复用。 */
    public static TeamOutcome assign(TestDedicatedServerContext server, Project project,
            List<Integer> materialIds, String targetName) {
        return server.computeOnServer(instance -> {
            ServerRuntime runtime = runtime(instance);
            TeamState state = runtime.store().teamState(project.id()).join()
                    .orElseThrow(() -> new AssertionError("项目没有团队状态: " + project.id()));
            PlayerIdentity actor = state.owner();
            TeamCommand command = new TeamCommand(project.id(), 1L, TeamAction.ASSIGN, -1L,
                    materialIds, List.of(new PlayerIdentity(null, targetName)));
            return runtime.teams().execute(command, actor, () -> true).join();
        });
    }

    /** 删除项目、全局仓库与真实文件；可重复调用。 */
    public static void cleanup(TestDedicatedServerContext server, Project project, Areas areas) {
        server.computeOnServer(instance -> {
            ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
            if (runtime != null && runtime.isOpen()) {
                if (areas != null) {
                    runtime.store().removeArea(null, AreaKind.WAREHOUSE, areas.warehouseId()).join();
                }
                runtime.removeProject(project.id()).join();
                runtime.requestBroadcast(project.id());
            }
            deleteQuietly(project.placementsFile());
            deleteQuietly(project.schematicFile());
            return null;
        });
    }

    private static ServerRuntime runtime(MinecraftServer server) {
        ServerRuntime runtime = ServerRuntimeRegistry.get(server);
        if (runtime == null) throw new AssertionError("Foundation runtime 未安装");
        return runtime;
    }

    private static void await(ClientGameTestContext ctx, String phase, BooleanSupplier condition) {
        for (int step = 0; step < STEP_LIMIT; step++) {
            if (condition.getAsBoolean()) return;
            ctx.waitTicks(STEP_TICKS);
        }
        throw new AssertionError("Foundation 生产 store 夹具等待超时: " + phase);
    }

    private static Path placementsFile(ServerRuntime runtime) {
        return runtime.worldRoot().resolve("syncmatica").resolve("placements.json");
    }

    private static void assertEmptyWorld(Path placements) throws IOException {
        String text = Files.readString(placements);
        if (text.isBlank()) return;
        JsonObject root;
        try {
            root = JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException error) {
            throw new AssertionError("Foundation 夹具要求干净世界，placements 无法解析", error);
        }
        JsonArray entries = root.getAsJsonArray("placements");
        if (entries == null || !entries.isEmpty()) {
            throw new AssertionError("Foundation 夹具要求干净世界，placements 非空: " + text);
        }
    }

    private static String placementsDocument(String projectId, String hash, String displayName) {
        JsonObject entry = new JsonObject();
        entry.addProperty("id", projectId);
        entry.addProperty("hash", hash);
        entry.addProperty("display_name", displayName);
        JsonObject owner = new JsonObject();
        owner.addProperty("name", OWNER_NAME);
        entry.add("owner", owner);
        JsonArray entries = new JsonArray();
        entries.add(entry);
        JsonObject root = new JsonObject();
        root.add("placements", entries);
        return root.toString();
    }

    private static String itemId(Block block) {
        return BuiltInRegistries.ITEM.getKey(item(block)).toString();
    }

    private static Item item(Block block) {
        Item item = block.asItem();
        if (item == Items.AIR) throw new AssertionError("夹具方块没有对应物品: " + block);
        return item;
    }

    private static ServerPlayer requirePlayer(MinecraftServer server) {
        ServerPlayer player = server.getPlayerList().getPlayerByName(OWNER_NAME);
        if (player == null) throw new AssertionError("测试玩家 " + OWNER_NAME + " 不在线");
        return player;
    }

    private static PlayerIdentity identity(MinecraftServer server, UUID playerId) {
        ServerPlayer player = server.getPlayerList().getPlayer(playerId);
        String name = player == null ? OWNER_NAME : player.getName().getString();
        return new PlayerIdentity(playerId, name);
    }

    private static void fillBarrel(ServerLevel level, BlockPos pos, Item item, long count) {
        level.setBlockAndUpdate(pos, Blocks.BARREL.defaultBlockState());
        Container container = (Container) level.getBlockEntity(pos);
        if (container == null) throw new AssertionError("夹具容器方块实体未创建: " + pos);
        long remaining = count;
        int slot = 0;
        while (remaining > 0 && slot < container.getContainerSize()) {
            int stack = (int) Math.min(remaining, 64L);
            container.setItem(slot++, new ItemStack(item, stack));
            remaining -= stack;
        }
        if (remaining > 0) throw new AssertionError("夹具容器容量不足: " + count);
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 运行目录由测试运行器清理；这里不因删除夹具失败改变测试结论。
        }
    }
}
