package net.syncmaterial.syncmaterial.gametest.foundation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelResource;
import net.syncmaterial.syncmaterial.gametest.common.LitematicFixtures;
import net.syncmaterial.syncmaterial.adapter.minecraft.FoundationAreaEvents;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.client.session.ClientConnectionSession;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaCatalog;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.core.ClaimSnapshot;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.ProjectSnapshot;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.core.TeamState;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.NetworkLifecycle;
import net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket;
import net.syncmaterial.syncmaterial.network.ProtocolHandshake;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/**
 * beta.9 生命周期回归：真实 DISCONNECT（连接关闭、服务器仍存活）与真实同存档关服重开。
 *
 * <p>两段证据严格分开：{@link #runDisconnectScenario} 只证明断开后客户端会话/背包/渲染
 * 与服务端连接/视图/订阅清理，以及同一 runtime 重连；{@link #runSameSaveReopenScenario}
 * 才证明 SERVER_STOPPING/STOPPED 后新 runtime、同存档路径、数据库持久性/租约和旧事件
 * 隔离。两段前置都用真实协议 5 建立项目、团队投递、typed 认领、取货与容器渲染；认领走
 * {@link net.syncmaterial.syncmaterial.client.session.ClientSessionManager#join}，不发送旧 JoinCollaboration 包。</p>
 */
public final class FoundationDisconnectReopenClientGameTest implements FabricClientGameTest {
    private static final String PLAYER_NAME = "Player0";
    private static final String STONE = "minecraft:stone";
    private static final long REQUIRED_STONE = 64L;
    private static final long STAGING_STONE = 32L;
    private static final long WAREHOUSE_STONE = 16L;
    private static final long CARRIED_STONE = 4L;
    private static final String LIFECYCLE_HASH = "00000000-0000-0000-0000-000000000001";

    @Override
    public void runTest(ClientGameTestContext context) {
        runDisconnectScenario(context);
        runSameSaveReopenScenario(context);
    }

    /** 连接关闭但专服仍活着：只断言 DISCONNECT 清理与同一 runtime 的重连代次。 */
    private static void runDisconnectScenario(ClientGameTestContext ctx) {
        String projectId = UUID.randomUUID().toString();
        Fixture fixture = null;
        ClientConnectionSession oldSession = null;
        Object oldConnection = null;
        long oldToken = -1L;
        long oldGeneration = -1L;
        try (var server = ctx.worldBuilder().createServer()) {
            var connection = server.connect();
            try {
                ctx.waitTicks(20);
                awaitProtocol5(ctx, server);
                fixture = seedProject(server, projectId);
                final Fixture initialFixture = fixture;
                oldSession = establishProject(ctx, server, projectId, initialFixture, true);
                oldConnection = oldSession.connection();
                oldToken = oldSession.token();
                oldGeneration = server.computeOnServer(instance ->
                        requireRuntime(instance).connection(initialFixture.playerId()));
                if (oldGeneration <= 0L) {
                    throw new AssertionError("真实协议5连接未建立服务端代次");
                }
                assertEstablishedServerState(server, projectId, initialFixture, oldGeneration);
            } finally {
                // 只关闭客户端连接，专服与 runtime 保持存活：这才是真实 DISCONNECT。
                connection.close();
            }

            ctx.waitTicks(20);
            assertDisconnectedClient(ctx, oldSession);
            assertDisconnectedServer(ctx, server, projectId, fixture);
            final Fixture establishedFixture = fixture;
            final ClientConnectionSession previousSession = oldSession;
            final Object previousConnection = oldConnection;
            final long previousToken = oldToken;

            try (var reconnected = server.connect()) {
                ctx.waitTicks(20);
                awaitProtocol5(ctx, server);
                if (ctx.computeOnClient(client -> ClientSessionManager.current().orElse(null) == previousSession)) {
                    throw new AssertionError("重连后仍暴露旧会话");
                }
                if (ctx.computeOnClient(client -> ClientSessionManager.isCurrent(previousConnection, previousToken))) {
                    throw new AssertionError("旧连接身份仍被重连会话接受");
                }
                if (ctx.computeOnClient(client -> ClientProtocolState.onHandshakeResponse(
                        previousConnection, previousToken,
                        ProtocolVersion.SCOPED_TEAM_MANAGEMENT, "stale", true))) {
                    throw new AssertionError("旧 Hello 被重连会话接受");
                }
                if (ctx.computeOnClient(client -> !ClientProtocolState.serverSupports(
                        ProtocolVersion.SCOPED_PROJECT_VIEWS))) {
                    throw new AssertionError("旧 Hello 改写了重连后的协议5能力");
                }
                long newGeneration = server.computeOnServer(instance ->
                        requireRuntime(instance).connection(establishedFixture.playerId()));
                if (newGeneration <= oldGeneration) {
                    throw new AssertionError("重连没有产生新的服务端连接代次");
                }
                openProjectList(ctx, projectId, establishedFixture.materialId());
                long views = server.computeOnServer(instance ->
                        requireRuntime(instance).views().viewCount());
                if (views <= 0) {
                    throw new AssertionError("重连后服务端项目视图未重建");
                }
            }

            Fixture current = fixture;
            server.computeOnServer(instance -> {
                cleanup(requireRuntime(instance), projectId, current);
                return null;
            });
        } finally {
            resetClient(ctx);
        }
    }

    /**
     * 真实同一存档关服重开：先经 SERVER_STOPPING/STOPPED 结束旧 runtime，再用公开的
     * {@link TestWorldSave#open()} 重开同一存档目录，断言新服务器/世界/runtime 身份、
     * 数据库持久性与租约，以及旧世界/网络事件不污染新 runtime。
     */
    private static void runSameSaveReopenScenario(ClientGameTestContext ctx) {
        String projectId = UUID.randomUUID().toString();
        var first = ctx.worldBuilder().create();
        TestWorldSave save = first.getWorldSave();
        Path saveDir = save.getSaveDirectory().toAbsolutePath().normalize();
        Fixture fixture = null;
        Capture captured = null;
        ClientConnectionSession oldSession = null;
        Object oldConnection = null;
        long oldToken = -1L;
        try {
            ctx.waitTicks(20);
            awaitProtocol5(ctx, first.getServer());
            fixture = seedProject(first.getServer(), projectId);
            oldSession = establishProject(ctx, first.getServer(), projectId, fixture, true);
            oldConnection = oldSession.connection();
            oldToken = oldSession.token();
            captured = first.getServer().computeOnServer(instance -> {
                ServerRuntime runtime = requireRuntime(instance);
                ServerPlayer player = requirePlayer(instance);
                ServerLevel level = player.level();
                LevelChunk chunk = level.getChunkSource().getChunkNow(
                        McCompat.chunkX(player.chunkPosition()), McCompat.chunkZ(player.chunkPosition()));
                if (chunk == null) {
                    throw new AssertionError("关服前旧世界当前区块未加载");
                }
                return new Capture(runtime, instance, player, level, chunk);
            });
            Path worldRoot = captured.server().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            if (!worldRoot.equals(saveDir)) {
                throw new AssertionError("单人生成存档路径与保存句柄不一致: " + worldRoot + " vs " + saveDir);
            }
        } finally {
            // 真实关服：SERVER_STOPPING/STOPPED 会封闭旧 runtime 并释放数据库路径租约。
            first.close();
        }
        if (fixture == null || captured == null || oldSession == null) {
            throw new AssertionError("同存档重开的前置状态未建立");
        }

        ctx.waitTicks(5);
        final Fixture reopenedFixture = fixture;
        final Capture previous = captured;
        final ClientConnectionSession previousSession = oldSession;
        final Object previousConnection = oldConnection;
        final long previousToken = oldToken;
        assertDisconnectedClient(ctx, oldSession);
        if (previous.runtime().isOpen()) {
            throw new AssertionError("关服后旧 runtime 仍开放");
        }
        if (previous.runtime().views().viewCount() != 0) {
            throw new AssertionError("关服后旧 runtime 视图仍驻留");
        }
        if (!previous.runtime().interests().isClosed()) {
            throw new AssertionError("关服后旧 runtime 兴趣注册表未封闭");
        }
        if (ServerRuntimeRegistry.get(previous.server()) != null) {
            throw new AssertionError("关服后旧 runtime 仍留在注册表");
        }
        if (ctx.computeOnClient(client -> previousSession.projectView().projectStore().isPresent())) {
            throw new AssertionError("关服后旧项目投递视图仍驻留");
        }

        var second = save.open();
        try {
            ctx.waitTicks(20);
            awaitProtocol5(ctx, second.getServer());
            var newSession = ctx.computeOnClient(client -> ClientSessionManager.current().orElseThrow());
            if (newSession == previousSession || newSession.token() == previousToken) {
                throw new AssertionError("同存档重开没有建立新客户端会话代次");
            }
            if (ctx.computeOnClient(client -> ClientSessionManager.isCurrent(previousConnection, previousToken))) {
                throw new AssertionError("重开后旧连接身份仍被接受");
            }
            if (ctx.computeOnClient(client -> ClientProtocolState.onHandshakeResponse(
                    previousConnection, previousToken,
                    ProtocolVersion.SCOPED_TEAM_MANAGEMENT, "stale", true))) {
                throw new AssertionError("重开后旧 Hello 被新会话接受");
            }

            second.getServer().computeOnServer(instance -> {
                ServerRuntime runtime = requireRuntime(instance);
                ServerPlayer player = requirePlayer(instance);
                if (instance == previous.server()) {
                    throw new AssertionError("同存档重开没有更换服务器身份");
                }
                if (runtime == previous.runtime()) {
                    throw new AssertionError("同存档重开没有更换 runtime");
                }
                if (!runtime.isOpen()) {
                    throw new AssertionError("重开后新 runtime 未开放");
                }
                if (runtime.epoch().equals(previous.runtime().epoch())) {
                    throw new AssertionError("重开后 runtime epoch 未更新");
                }
                if (player.level() == previous.level()) {
                    throw new AssertionError("同存档重开没有建立新的世界身份");
                }
                Path worldRoot = instance.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
                if (!worldRoot.equals(saveDir)) {
                    throw new AssertionError("重开占用了不同存档路径: " + worldRoot + " vs " + saveDir);
                }
                assertPersisted(runtime, projectId, reopenedFixture);
                return null;
            });

            GuiMaterialList gui = openProjectList(ctx, projectId, reopenedFixture.materialId());
            waitFor(ctx, () -> ctx.computeOnClient(client -> InventoryWatcher.isWatching()),
                    "重开后客户端背包监听未恢复");
            enablePickup(ctx, second.getServer(), gui, projectId, reopenedFixture);
            assertReopenedServerView(ctx, second.getServer(), projectId, reopenedFixture);

            // 代表性旧事件：迟到的世界区块事件与迟到的断开包只能命中旧服务器。
            second.getServer().computeOnServer(instance -> {
                ServerRuntime runtime = requireRuntime(instance);
                long connection = runtime.connection(reopenedFixture.playerId());
                NetworkLifecycle.onPlayerDisconnect(previous.player());
                FoundationAreaEvents.chunkLoaded(previous.level(), previous.chunk());
                FoundationAreaEvents.drain(previous.server());
                if (!runtime.isOpen()
                        || runtime.connection(reopenedFixture.playerId()) != connection
                        || runtime.views().viewCount() == 0
                        || !ProtocolHandshake.hasHandshaked(requirePlayer(instance))
                        || runtime.store().findProject(projectId).join().isEmpty()) {
                    throw new AssertionError("旧世界/网络事件污染了新 runtime");
                }
                return null;
            });
            if (ctx.computeOnClient(client -> ClientScreenAccess.currentScreen(client) != gui
                    || SyncMaterialClient.getActiveMaterialList() == null
                    || !ClientSessionManager.pickup().isActive())) {
                throw new AssertionError("旧事件清空了新客户端投递状态");
            }

            ServerRuntime runtime = second.getServer().computeOnServer(FoundationDisconnectReopenClientGameTest::requireRuntime);
            cleanup(runtime, projectId, reopenedFixture);
        } finally {
            try {
                resetClient(ctx);
            } finally {
                second.close();
            }
        }
    }

    /** 生产仓储种项目与一个带真实容器的仓库引用；同时返回玩家身份。 */
    private static Fixture seedProject(TestServerContext server, String projectId) {
        return server.computeOnServer(instance -> {
            ServerRuntime runtime = requireRuntime(instance);
            ServerPlayer player = requirePlayer(instance);
            Path schematicFile = FabricLoader.getInstance().getGameDir().resolve("syncmatics")
                    .resolve(LIFECYCLE_HASH + ".litematic").toAbsolutePath().normalize();
            try {
                Files.createDirectories(schematicFile.getParent());
                LitematicFixtures.writeSchematic(schematicFile, Blocks.STONE, (int) REQUIRED_STONE);
            } catch (java.io.IOException error) {
                throw new AssertionError("无法写入生命周期 litematic 夹具", error);
            }
            FoundationLitematicFixtures.registerPlacement(instance, player, schematicFile,
                    UUID.fromString(projectId), UUID.fromString(LIFECYCLE_HASH), "生命周期重开");
            PlayerIdentity owner = new PlayerIdentity(player.getUUID(), player.getName().getString());
            runtime.store().ingest(new SchematicMetadata(projectId, "生命周期重开",
                            schematicFile, LIFECYCLE_HASH, owner),
                    List.of(new MaterialCount(STONE, REQUIRED_STONE)), runtime.interpretationId()).join();
            ProjectSnapshot project = runtime.store().findProject(projectId).join()
                    .orElseThrow(() -> new AssertionError("生命周期项目未写入"));
            int materialId = project.materials().stream()
                    .filter(material -> material.itemId().equals(STONE))
                    .findFirst().orElseThrow().id();

            ServerLevel level = player.level();
            int x = (player.getBlockX() >> 4) << 4;
            int z = (player.getBlockZ() >> 4) << 4;
            int y = player.getBlockY() + 3;
            BlockPos stagingPos = new BlockPos(x + 2, y, z + 2);
            BlockPos warehousePos = new BlockPos(x + 6, y, z + 2);
            level.setBlockAndUpdate(stagingPos, Blocks.BARREL.defaultBlockState());
            level.setBlockAndUpdate(warehousePos, Blocks.BARREL.defaultBlockState());
            Container staging = (Container) level.getBlockEntity(stagingPos);
            Container warehouse = (Container) level.getBlockEntity(warehousePos);
            if (staging == null || warehouse == null) {
                throw new AssertionError("生命周期容器方块实体未创建");
            }
            staging.setItem(0, new ItemStack(Items.STONE, (int) STAGING_STONE));
            warehouse.setItem(0, new ItemStack(Items.STONE, (int) WAREHOUSE_STONE));
            String world = McCompat.dimensionId(level);
            runtime.store().addArea(projectId, AreaKind.STAGING_AREA,
                    new AreaSpec("生命周期备货区", world,
                            new AreaBounds(x + 1, y, z + 1, x + 3, y, z + 3))).join();
            var warehouseArea = runtime.store().addArea(null, AreaKind.WAREHOUSE,
                    new AreaSpec("生命周期仓库 " + projectId, world,
                            new AreaBounds(x + 5, y, z + 1, x + 7, y, z + 3))).join();
            runtime.store().addWarehouseReference(projectId, warehouseArea.id()).join();
            runtime.requestBroadcast(projectId);
            return new Fixture(materialId, warehouseArea.id(), player.getUUID());
        });
    }

    /** 真实协议5：项目清单/团队投递、typed 认领、背包观测、取货与容器渲染前置。 */
    private static ClientConnectionSession establishProject(ClientGameTestContext ctx, TestServerContext server,
            String projectId, Fixture fixture, boolean pickup) {
        GuiMaterialList gui = openProjectList(ctx, projectId, fixture.materialId());
        waitFor(ctx, () -> ctx.computeOnClient(client -> InventoryWatcher.isWatching()),
                "客户端背包监听未启用");
        long requestId = ctx.computeOnClient(client -> ProjectViewClient.current().orElseThrow()
                .join(projectId, fixture.materialId(), List.of(
                        new ProjectViewCommandC2SPacket.InventoryCount(fixture.materialId(), 0L))));
        if (requestId <= 0L) {
            throw new AssertionError("协议5 typed 认领请求未发出");
        }
        waitFor(ctx, () -> server.computeOnServer(instance -> requireRuntime(instance)
                .store().claims(projectId).join().stream().anyMatch(claim ->
                        claim.materialId() == fixture.materialId()
                                && claim.player().uuid().equals(fixture.playerId()))),
                "协议5 typed 认领未落库");
        server.runCommand("give @a " + STONE + " " + CARRIED_STONE);
        waitFor(ctx, () -> server.computeOnServer(instance -> requireRuntime(instance)
                .inventoryCount(fixture.playerId(), projectId, fixture.materialId()) == CARRIED_STONE),
                "真实背包观测未回流");
        if (pickup) {
            enablePickup(ctx, server, gui, projectId, fixture);
        }
        return ctx.computeOnClient(client -> ClientSessionManager.current().orElseThrow());
    }

    private static GuiMaterialList openProjectList(ClientGameTestContext ctx, String projectId, int materialId) {
        ctx.runOnClient(client -> {
            if (!SyncMaterialClient.requestMaterialList(projectId)) {
                throw new AssertionError("协议5项目视图请求未被接受: " + projectId);
            }
        });
        ctx.waitForScreen(GuiMaterialList.class);
        GuiMaterialList gui = ctx.computeOnClient(client ->
                (GuiMaterialList) ClientScreenAccess.currentScreen(client));
        waitFor(ctx, () -> ctx.computeOnClient(client -> {
            if (ClientScreenAccess.currentScreen(client) != gui) return false;
            var list = gui.getMaterialList();
            return list.hasProjectProgress()
                    && gui.getTeamState() != null
                    && projectId.equals(gui.getTeamState().projectId())
                    && list.getMaterialsAll().stream().anyMatch(entry ->
                            entry.getDatabaseId() == materialId && entry.getCountTotal() == REQUIRED_STONE);
        }), "项目进度/团队投递未建立: " + projectId);
        return gui;
    }

    /** 真实取货兴趣与仓库容器渲染数据；这是断线清理需要覆盖的高亮前置。 */
    private static void enablePickup(ClientGameTestContext ctx, TestServerContext server, GuiMaterialList gui,
            String projectId, Fixture fixture) {
        ctx.runOnClient(client -> {
            var view = ProjectViewClient.current().orElseThrow();
            view.openEditor(projectId);
            if (!gui.refreshStagingAreas()) {
                throw new AssertionError("协议5区域重扫未发出");
            }
        });
        waitFor(ctx, () -> ctx.computeOnClient(client -> {
            if (ClientScreenAccess.currentScreen(client) != gui) return false;
            var list = gui.getMaterialList();
            return list.isPreparationKnown() && list.getMaterialsAll().stream().anyMatch(entry ->
                    entry.getDatabaseId() == fixture.materialId()
                            && entry.getStagingCount() == STAGING_STONE
                            && entry.getWarehouseCount() == WAREHOUSE_STONE);
        }), "仓库权威库存未回流");
        ctx.runOnClient(client -> {
            if (!gui.togglePickupMode()) {
                throw new AssertionError("取货模式未开启");
            }
        });
        waitFor(ctx, () -> {
            long generation = server.computeOnServer(instance ->
                    requireRuntime(instance).connection(fixture.playerId()));
            return generation > 0L
                    && ctx.computeOnClient(client -> ClientSessionManager.pickup().isActive()
                            && ClientSessionManager.pickup().getNeeds().getOrDefault(STONE, 0L) > 0L
                            && StagingAreaRenderer.getInstance().getWarehouseContainers().stream()
                                    .anyMatch(container -> container.itemIds().contains(STONE)));
        }, "取货需求/仓库容器渲染前置未建立");
        boolean interest = server.computeOnServer(instance -> {
            ServerRuntime runtime = requireRuntime(instance);
            return runtime.views().hasAnyInterest(fixture.playerId(), runtime.connection(fixture.playerId()),
                    ProjectViewScope.project(projectId), InterestKind.WAREHOUSE_CONTENTS);
        });
        if (!interest) {
            throw new AssertionError("服务端取货兴趣未建立");
        }
    }

    private static void assertEstablishedServerState(TestServerContext server, String projectId,
            Fixture fixture, long generation) {
        server.computeOnServer(instance -> {
            ServerRuntime runtime = requireRuntime(instance);
            ProjectViewScope scope = ProjectViewScope.project(projectId);
            if (!runtime.views().hasAnyInterest(fixture.playerId(), generation, scope,
                    InterestKind.MATERIALS, InterestKind.WAREHOUSE_CONTENTS)) {
                throw new AssertionError("服务端项目视图兴趣未建立");
            }
            if (!runtime.subscribers(projectId).contains(fixture.playerId())) {
                throw new AssertionError("服务端材料订阅未建立");
            }
            if (runtime.inventoryCount(fixture.playerId(), projectId, fixture.materialId()) != CARRIED_STONE) {
                throw new AssertionError("服务端背包观测未建立");
            }
            return null;
        });
    }

    private static void assertReopenedServerView(ClientGameTestContext ctx, TestServerContext server,
            String projectId, Fixture fixture) {
        waitFor(ctx, () -> server.computeOnServer(instance -> {
            ServerRuntime runtime = requireRuntime(instance);
            long connection = runtime.connection(fixture.playerId());
            return connection > 0L
                    && runtime.views().hasAnyInterest(fixture.playerId(), connection,
                            ProjectViewScope.project(projectId),
                            InterestKind.MATERIALS, InterestKind.WAREHOUSE_CONTENTS)
                    && runtime.subscribers(projectId).contains(fixture.playerId());
        }), "重开后服务端视图/订阅未建立");
    }

    private static void assertDisconnectedClient(ClientGameTestContext ctx, ClientConnectionSession oldSession) {
        if (oldSession == null) {
            throw new AssertionError("断开后的旧客户端会话未捕获");
        }
        waitFor(ctx, () -> ctx.computeOnClient(client ->
                        !oldSession.isOpen()
                                && ClientSessionManager.current().isEmpty()
                                && !ClientSessionManager.isConnected()
                                && SyncMaterialClient.getActiveMaterialList() == null
                                && !InventoryWatcher.isWatching()
                                && !oldSession.pickup().isActive()
                                && oldSession.pickup().getNeeds().isEmpty()
                                && StagingAreaRenderer.getInstance().getWarehouseAreas().isEmpty()
                                && StagingAreaRenderer.getInstance().getWarehouseContainers().isEmpty()
                                && !ClientProtocolState.isUsable()
                                && oldSession.projectView().projectStore().isEmpty()),
                "断开后客户端会话/背包/高亮状态未清空");
    }

    private static void assertDisconnectedServer(ClientGameTestContext ctx, TestServerContext server,
            String projectId, Fixture fixture) {
        waitFor(ctx, () -> server.computeOnServer(instance -> {
            ServerRuntime runtime = requireRuntime(instance);
            return runtime.isOpen()
                    && runtime.connection(fixture.playerId()) == 0L
                    && runtime.views().viewCount() == 0
                    && runtime.interests().interestCount() == 0
                    && runtime.subscribers(projectId).isEmpty()
                    && runtime.inventoryCount(fixture.playerId(), projectId, fixture.materialId()) == 0L;
        }), "断开后服务端连接/视图/订阅未清理");
        server.computeOnServer(instance -> {
            ServerRuntime runtime = requireRuntime(instance);
            if (runtime.store().findProject(projectId).join().isEmpty()) {
                throw new AssertionError("断开不应删除持久项目");
            }
            if (runtime.store().claims(projectId).join().stream().noneMatch(claim ->
                    claim.materialId() == fixture.materialId()
                            && claim.player().uuid().equals(fixture.playerId()))) {
                throw new AssertionError("断开不应删除持久认领");
            }
            return null;
        });
    }

    private static void assertPersisted(ServerRuntime runtime, String projectId, Fixture fixture) {
        ProjectSnapshot project = runtime.store().findProject(projectId).join()
                .orElseThrow(() -> new AssertionError("重开后项目未持久化"));
        if (!"生命周期重开".equals(project.name())) {
            throw new AssertionError("重开后项目名称未持久化: " + project.name());
        }
        var material = project.materials().stream()
                .filter(entry -> entry.itemId().equals(STONE))
                .findFirst().orElseThrow(() -> new AssertionError("重开后材料未持久化"));
        if (material.required() != REQUIRED_STONE) {
            throw new AssertionError("重开后材料需求未持久化: " + material.required());
        }
        List<ClaimSnapshot> claims = runtime.store().claims(projectId).join();
        if (claims.stream().noneMatch(claim -> claim.materialId() == fixture.materialId()
                && claim.player().uuid().equals(fixture.playerId()))) {
            throw new AssertionError("重开后认领未持久化");
        }
        TeamState team = runtime.store().teamState(projectId).join()
                .orElseThrow(() -> new AssertionError("重开后团队未持久化"));
        if (!team.isMainOwner(new PlayerIdentity(fixture.playerId(), PLAYER_NAME))) {
            throw new AssertionError("重开后主负责人身份未持久化");
        }
        AreaCatalog catalog = runtime.store().areaCatalog().join();
        if (catalog.areas().stream().noneMatch(area -> area.id() == fixture.warehouseId()
                && area.kind() == AreaKind.WAREHOUSE)) {
            throw new AssertionError("重开后仓库区域未持久化");
        }
        if (!catalog.warehouseReferences().getOrDefault(projectId, Set.of()).contains(fixture.warehouseId())) {
            throw new AssertionError("重开后仓库引用未持久化");
        }
    }

    private static void awaitProtocol5(ClientGameTestContext ctx, TestServerContext server) {
        waitFor(ctx, () -> ctx.computeOnClient(client -> ClientProtocolState.isUsable()
                        && ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS)),
                "客户端协议5握手未完成");
        waitFor(ctx, () -> server.computeOnServer(instance -> {
            ServerPlayer player = instance.getPlayerList().getPlayerByName(PLAYER_NAME);
            return player != null && ProtocolHandshake.hasHandshaked(player)
                    && ProtocolHandshake.supports(player, ProtocolVersion.SCOPED_PROJECT_VIEWS);
        }), "服务端协议5握手未完成");
    }

    private static void cleanup(ServerRuntime runtime, String projectId, Fixture fixture) {
        if (runtime == null || !runtime.isOpen()) return;
        runtime.removeProject(projectId).join();
        if (fixture.warehouseId() > 0) {
            runtime.store().removeArea(null, AreaKind.WAREHOUSE, fixture.warehouseId()).join();
        }
    }

    private static ServerRuntime requireRuntime(MinecraftServer server) {
        ServerRuntime runtime = ServerRuntimeRegistry.get(server);
        if (runtime == null) {
            throw new AssertionError("Foundation runtime 未安装");
        }
        return runtime;
    }

    private static ServerPlayer requirePlayer(MinecraftServer server) {
        ServerPlayer player = server.getPlayerList().getPlayerByName(PLAYER_NAME);
        if (player == null) {
            throw new AssertionError("离线测试玩家 Player0 不在线");
        }
        return player;
    }

    private static void resetClient(ClientGameTestContext ctx) {
        ctx.runOnClient(client -> {
            if (ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui) {
                gui.closeGui(false);
            }
            InventoryWatcher.clearContext();
            ClientSessionManager.pickup().clear();
            StagingAreaRenderer.getInstance().clearWarehouseContainers();
            StagingAreaRenderer.getInstance().clearWarehouseAreas();
        });
    }

    private static void waitFor(ClientGameTestContext ctx, BooleanSupplier condition, String message) {
        for (int waited = 0; waited <= 400; waited += 5) {
            if (condition.getAsBoolean()) return;
            if (waited == 400) break;
            ctx.waitTicks(5);
        }
        throw new AssertionError(message);
    }

    private record Fixture(int materialId, int warehouseId, UUID playerId) {}

    private record Capture(ServerRuntime runtime, MinecraftServer server, ServerPlayer player,
                           ServerLevel level, LevelChunk chunk) {}
}
