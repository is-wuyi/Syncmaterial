package net.syncmaterial.syncmaterial.gametest.common;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.ProjectSnapshot;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.core.TeamAction;
import net.syncmaterial.syncmaterial.core.TeamCommand;
import net.syncmaterial.syncmaterial.core.TeamOutcome;
import net.syncmaterial.syncmaterial.core.TeamState;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/**
 * 可复用的 Foundation 生产 store 夹具。
 *
 * <p>常规夹具数据全部来自生产链路：真实压缩 litematic 经生产 {@code IngestService} 解码并
 * 提交到 {@code SqliteProjectStore}（与 placements 发现链共用同一 ingest 服务）；区域与容器
 * 库存经 {@code AreaScanService} 扫描真实方块实体；玩家背包经真实
 * {@code InventoryUpdateC2SPacket} 回流；团队经真实
 * {@code TeamManagementService}/{@code SqliteProjectStore}。生产 litematic 无法表达的
 * 0 需求／长数量 UI 压力清单使用 {@code SqliteProjectStore.ingest} 的显式材料入口，后续
 * 协议5视图、区域、团队与进度仍走同一真实服务端链路。不写旧库、不构造伪造网络包。</p>
 */
public final class FoundationStoreFixture {
    public static final String OWNER_NAME = "Player0";
    private static final int STEP_TICKS = 5;
    private static final int STEP_LIMIT = 240;

    private FoundationStoreFixture() {}

    /** 一个已经通过生产 IngestService/真实解码提交的 Foundation 项目。 */
    public record Project(String id, String name, String itemId, long required, int materialId,
                          Path schematicFile) {}

    /** 项目备货区与全局仓库（含真实桶方块位置）。 */
    public record Areas(String world, int stagingId, int warehouseId,
                        BlockPos stagingPos, BlockPos warehousePos) {}

    /** 区域扫描得到的真实库存计数。 */
    public record Inventory(long staging, long warehouse) {}

    /**
     * 多材料 UI 夹具：项目行、材料清单均通过生产 {@code SqliteProjectStore.ingest} 写入。
     *
     * <p>生产 litematic 解码无法表达“需求为 0 的材料行”，而 12 材料全量生产 UI 回归需要
     * 保留旧场景的 11 UNKNOWN + 1 NO_DEMAND 边界；因此本夹具只把真实解码步骤换成
     * 生产 store 的显式材料清单入口，后续协议5视图、进度、区域、团队与 GUI 仍全部走真实
     * Foundation 服务端链路，不调用客户端合成进度入口。</p>
     */
    public record UiProject(String id, String name, PlayerIdentity owner,
                            Map<String, Integer> materialIds, Map<String, Long> required,
                            Path schematicFile) {}

    /** UI 夹具的真实备货区与全局仓库区域 id。 */
    public record UiAreas(String world, int stagingId, int warehouseId) {}

    /**
     * 写入真实压缩 litematic，经生产 {@code IngestService} 解码并提交到 {@code SqliteProjectStore}。
     *
     * <p>不手写 placements 文件：真实 Syncmatica 服务端会按自身 manager 状态重写
     * {@code placements.json}，手写文档会被覆盖成完整空清单并触发发现链删除，导致夹具在
     * 断线/重连等长时序中丢失。这里走发现链同一个 ingest 服务，避免伪造外部状态。</p>
     */
    public static Project seedProject(ClientGameTestContext ctx, TestDedicatedServerContext server,
            String label, Block block, long required) {
        String projectId = "foundation-" + label + "-" + UUID.randomUUID();
        String displayName = "Foundation " + label;
        String itemId = itemId(block);
        String hash = UUID.randomUUID().toString();
        Path schematicFile = FabricLoader.getInstance().getGameDir().resolve("syncmatics")
                .toAbsolutePath().normalize().resolve(hash + ".litematic");
        server.computeOnServer(instance -> {
            try {
                Files.createDirectories(schematicFile.getParent());
                LitematicFixtures.writeSchematic(schematicFile, block, Math.toIntExact(required));
            } catch (IOException error) {
                throw new AssertionError("无法写入 Foundation litematic 夹具", error);
            }
            ServerPlayer player = requirePlayer(instance);
            PlayerIdentity owner = new PlayerIdentity(player.getUUID(), player.getName().getString());
            runtime(instance).ingest(new SchematicMetadata(projectId, displayName, schematicFile,
                    hash, owner)).join();
            return null;
        });
        await(ctx, "生产 IngestService 导入", () -> server.computeOnServer(instance -> {
            ServerRuntime runtime = runtime(instance);
            return runtime.store().findProject(projectId).join()
                    .filter(project -> project.hash().equals(hash))
                    .filter(runtime::isMaterialSnapshotCurrent)
                    .isPresent();
        }));
        MaterialSnapshot material = server.computeOnServer(instance -> {
            ProjectSnapshot project = runtime(instance).store().findProject(projectId).join()
                    .orElseThrow(() -> new AssertionError("生产导入的项目不存在: " + projectId));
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
        return new Project(projectId, displayName, itemId, required, material.id(), schematicFile);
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

    /**
     * 通过生产 store ingest 建立带显式材料清单的 UI 项目（含 0 需求材料行与长数量材料）。
     * 项目、材料、团队与后续进度都由真实 Foundation 服务端持有，GUI 只接收协议5快照。
     */
    public static UiProject seedUiProject(ClientGameTestContext ctx, TestDedicatedServerContext server,
            String label, String displayName, List<MaterialCount> materials) {
        if (materials == null || materials.isEmpty()) {
            throw new IllegalArgumentException("UI 夹具至少需要一种材料");
        }
        String projectId = "foundation-ui-" + label + "-" + UUID.randomUUID();
        String hash = UUID.randomUUID().toString();
        Path schematicFile = FabricLoader.getInstance().getGameDir().resolve("syncmatics")
                .toAbsolutePath().normalize().resolve(hash + ".litematic");
        Map<String, Long> required = new LinkedHashMap<>();
        for (MaterialCount material : materials) {
            if (required.put(material.itemId(), material.count()) != null) {
                throw new IllegalArgumentException("UI 夹具材料重复: " + material.itemId());
            }
        }
        PlayerIdentity owner = server.computeOnServer(instance -> {
            ServerPlayer player = requirePlayer(instance);
            PlayerIdentity identity = new PlayerIdentity(player.getUUID(), player.getName().getString());
            runtime(instance).store().ingest(new SchematicMetadata(projectId, displayName, schematicFile,
                    hash, identity), materials, runtime(instance).interpretationId()).join();
            runtime(instance).requestBroadcast(projectId);
            return identity;
        });
        await(ctx, "UI 生产 store 项目材料", () -> server.computeOnServer(instance ->
                runtime(instance).store().findProject(projectId).join()
                        .filter(project -> project.name().equals(displayName))
                        .filter(project -> project.materials().size() == required.size())
                        .isPresent()));
        Map<String, Integer> materialIds = server.computeOnServer(instance -> {
            ProjectSnapshot project = runtime(instance).store().findProject(projectId).join()
                    .orElseThrow(() -> new AssertionError("UI 夹具项目不存在: " + projectId));
            Map<String, Integer> ids = new LinkedHashMap<>();
            for (var material : project.materials()) {
                ids.put(material.itemId(), material.id());
            }
            for (String itemId : required.keySet()) {
                if (!ids.containsKey(itemId)) {
                    throw new AssertionError("UI 夹具材料清单缺少 " + itemId + ": " + ids);
                }
            }
            return ids;
        });
        return new UiProject(projectId, displayName, owner, materialIds, required, schematicFile);
    }

    /**
     * 在已加载区块放置真实容器并写入多材料计数，再经生产区域扫描形成权威库存。
     * 备货区与全局仓库各一个桶；所有计数按真实方块实体读取，不直接写快照。
     */
    public static UiAreas addUiAreas(ClientGameTestContext ctx, TestDedicatedServerContext server,
            UiProject project, Map<String, Long> stagingCounts, Map<String, Long> warehouseCounts) {
        UiAreas areas = server.computeOnServer(instance -> {
            ServerRuntime runtime = runtime(instance);
            ServerPlayer player = requirePlayer(instance);
            ServerLevel level = player.level();
            int x = (player.getBlockX() >> 4) << 4;
            int z = (player.getBlockZ() >> 4) << 4;
            int y = player.getBlockY() + 3;
            BlockPos stagingPos = new BlockPos(x + 2, y, z + 2);
            BlockPos warehousePos = new BlockPos(x + 7, y, z + 2);
            fillBarrel(level, stagingPos, stagingCounts);
            fillBarrel(level, warehousePos, warehouseCounts);
            String world = McCompat.dimensionId(level);
            var staging = runtime.store().addArea(project.id(), AreaKind.STAGING_AREA,
                    new AreaSpec("UI staging " + project.id(), world,
                            new AreaBounds(x + 1, y, z + 1, x + 3, y, z + 3))).join();
            var warehouse = runtime.store().addArea(null, AreaKind.WAREHOUSE,
                    new AreaSpec("UI warehouse " + project.id(), world,
                            new AreaBounds(x + 6, y, z + 1, x + 8, y, z + 3))).join();
            runtime.store().addWarehouseReference(project.id(), warehouse.id()).join();
            runtime.areas().rescan(project.id());
            runtime.requestBroadcast(project.id());
            return new UiAreas(world, staging.id(), warehouse.id());
        });
        await(ctx, "UI 真实区域扫描库存", () -> server.computeOnServer(instance -> {
            AreaInventoryView view = runtime(instance).store().areaInventoryView(project.id()).join();
            return view.known() && matches(view.staging(), stagingCounts)
                    && matches(view.warehouse(), warehouseCounts);
        }));
        return areas;
    }

    /** 追加一个与已加载备货区重叠的真实 staging 区域，用于权威 overlap 提示回归。 */
    public static int addOverlappingUiArea(ClientGameTestContext ctx,
            TestDedicatedServerContext server, UiProject project) {
        int id = server.computeOnServer(instance -> {
            ServerRuntime runtime = runtime(instance);
            ServerPlayer player = requirePlayer(instance);
            ServerLevel level = player.level();
            int x = (player.getBlockX() >> 4) << 4;
            int z = (player.getBlockZ() >> 4) << 4;
            int y = player.getBlockY() + 3;
            var area = runtime.store().addArea(project.id(), AreaKind.STAGING_AREA,
                    new AreaSpec("UI overlap staging " + project.id(), McCompat.dimensionId(level),
                            new AreaBounds(x + 1, y, z + 1, x + 3, y, z + 3))).join();
            runtime.areas().refreshConfiguration();
            runtime.requestBroadcast(project.id());
            return area.id();
        });
        await(ctx, "UI 重叠区域警告", () -> server.computeOnServer(instance ->
                runtime(instance).store().areaInventoryView(project.id()).join().overlap()));
        return id;
    }

    /** 给 UI 项目追加未加载维度的备货区，用真实扫描边界制造 UNKNOWN/过期警告。 */
    public static List<Integer> addUnknownUiAreas(ClientGameTestContext ctx,
            TestDedicatedServerContext server, UiProject project, int count) {
        List<Integer> ids = server.computeOnServer(instance -> {
            ServerRuntime runtime = runtime(instance);
            List<Integer> added = new ArrayList<>();
            for (int index = 0; index < count; index++) {
                var area = runtime.store().addArea(project.id(), AreaKind.STAGING_AREA,
                        new AreaSpec("UI 未加载备货区 " + index, "minecraft:the_nether",
                                new AreaBounds(100000 + index * 16, 64, 100000,
                                        100002 + index * 16, 66, 100002))).join();
                added.add(area.id());
            }
            runtime.areas().refreshConfiguration();
            runtime.requestBroadcast(project.id());
            return added;
        });
        await(ctx, "UI 未加载区域警告", () -> server.computeOnServer(instance ->
                !runtime(instance).store().areaInventoryView(project.id()).join().known()));
        return ids;
    }

    /** 分配当前玩家材料认领；与生产 TeamManagementService 同一事务/幂等校验。 */
    public static TeamOutcome assignUi(TestDedicatedServerContext server, UiProject project,
            List<Integer> materialIds, String targetName) {
        return assignProject(server, project.id(), materialIds, targetName);
    }

    /** 通过生产 TeamManagementService 转移负责人；目标离线身份先进入玩家目录。 */
    public static TeamOutcome transferUiOwnership(TestDedicatedServerContext server, String projectId,
            PlayerIdentity actor, PlayerIdentity target) {
        return server.computeOnServer(instance -> {
            ServerRuntime runtime = runtime(instance);
            runtime.store().reconcilePlayers(List.of(target)).join();
            TeamCommand command = new TeamCommand(projectId, 1L, TeamAction.TRANSFER, -1L,
                    List.of(), List.of(target));
            return runtime.teams().execute(command, actor, () -> true).join();
        });
    }

    /** 成员相位使用的离线成员身份；名字/ UUID 固定以便协议5团队推送核对。 */
    public static PlayerIdentity uiMemberOwner(String projectId) {
        return new PlayerIdentity(UUID.nameUUIDFromBytes(
                (projectId + "-new-owner").getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "FoundationMemberOwner");
    }

    /** 删除 UI 项目、全局仓库与夹具路径；可重复调用。 */
    public static void cleanupUi(TestDedicatedServerContext server, UiProject project, UiAreas areas) {
        if (project == null) return;
        server.computeOnServer(instance -> {
            ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
            if (runtime != null && runtime.isOpen()) {
                if (areas != null) {
                    runtime.store().removeArea(null, AreaKind.WAREHOUSE, areas.warehouseId()).join();
                }
                runtime.removeProject(project.id()).join();
                runtime.requestBroadcast(project.id());
            }
            deleteQuietly(project.schematicFile());
            return null;
        });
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
        return assignProject(server, project.id(), materialIds, targetName);
    }

    private static TeamOutcome assignProject(TestDedicatedServerContext server, String projectId,
            List<Integer> materialIds, String targetName) {
        return server.computeOnServer(instance -> {
            ServerRuntime runtime = runtime(instance);
            TeamState state = runtime.store().teamState(projectId).join()
                    .orElseThrow(() -> new AssertionError("项目没有团队状态: " + projectId));
            PlayerIdentity actor = state.owner();
            TeamCommand command = new TeamCommand(projectId, 1L, TeamAction.ASSIGN, -1L,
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

    private static void fillBarrel(ServerLevel level, BlockPos pos, Map<String, Long> counts) {
        level.setBlockAndUpdate(pos, Blocks.BARREL.defaultBlockState());
        Container container = (Container) level.getBlockEntity(pos);
        if (container == null) throw new AssertionError("夹具容器方块实体未创建: " + pos);
        int slot = 0;
        for (Map.Entry<String, Long> entry : counts.entrySet()) {
            long remaining = entry.getValue();
            if (remaining <= 0) continue;
            Item item = item(entry.getKey());
            while (remaining > 0) {
                if (slot >= container.getContainerSize()) {
                    throw new AssertionError("夹具容器容量不足: " + counts);
                }
                int stack = (int) Math.min(remaining, 64L);
                container.setItem(slot++, new ItemStack(item, stack));
                remaining -= stack;
            }
        }
    }

    private static Item item(String itemId) {
        for (Item candidate : BuiltInRegistries.ITEM) {
            if (itemId.equals(BuiltInRegistries.ITEM.getKey(candidate).toString())) {
                return candidate;
            }
        }
        throw new AssertionError("夹具材料没有对应物品: " + itemId);
    }
    private static boolean matches(Map<String, Long> actual, Map<String, Long> expected) {
        for (Map.Entry<String, Long> entry : expected.entrySet()) {
            if (actual.getOrDefault(entry.getKey(), 0L).longValue() != entry.getValue().longValue()) {
                return false;
            }
        }
        return true;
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
