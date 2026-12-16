package net.syncmaterial.syncmaterial.gametest.common;

import java.util.List;
import java.util.UUID;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.TeamManagementClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.StagingAreaSelector;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.client.session.ClientConnectionSession;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/**
 * 真实 Foundation 断线清理场景（原 legacy DisconnectCleanupClientGameTest 的中立化迁移）。
 *
 * <p>项目、区域与仓库容器都来自真实生产链路；协议 5 建立在真实连接上。连接关闭后必须清空所有
 * 按服务器隔离的客户端状态，并且服务端连接/视图/兴趣归零、持久项目保留；重连必须产生新的服务端
 * 连接代次与客户端会话令牌，旧身份不得被接受。原测试的空断言逐项保留。</p>
 */
public final class DisconnectCleanupScenario {
    private static final long REQUIRED = 64L;
    private static final int WAIT_TICKS = 400;

    private DisconnectCleanupScenario() {}

    public static void run(ClientGameTestContext ctx) {
        FoundationStoreFixture.Project project = null;
        FoundationStoreFixture.Areas areas = null;
        try (var server = ctx.worldBuilder().createServer()) {
            UUID playerId;
            ClientConnectionSession oldSession;
            Object oldConnection;
            long oldToken;
            long oldGeneration;
            try (var connection = server.connect()) {
                ctx.waitTicks(20);
                final FoundationStoreFixture.Project created = FoundationStoreFixture.seedProject(
                        ctx, server, "disconnect-cleanup", Blocks.STONE, REQUIRED);
                project = created;
                areas = FoundationStoreFixture.addAreas(
                        ctx, server, created, Blocks.STONE, 32L, 16L);
                final UUID player = playerId(server);
                playerId = player;
                GuiMaterialList gui = openProject(ctx, created);
                claim(ctx, server, created, player);
                ctx.runOnClient(client -> {
                    if (!gui.togglePickupMode()) throw new AssertionError("真实取货模式未开启");
                    ProjectViewClient.current().orElseThrow().openEditor(created.id());
                    if (!gui.refreshStagingAreas()) throw new AssertionError("协议5区域重扫未发出");
                });
                // 前置断言：所有将被清理的状态必须真实铺满，否则"已清空"是假绿。
                awaitClient(ctx, "取货需求/仓库容器渲染前置未建立", client -> {
                    StagingAreaRenderer renderer = StagingAreaRenderer.getInstance();
                    var containers = renderer.getProjectWarehouseContainers(created.id());
                    return ClientSessionManager.pickup().isActive()
                            && ClientSessionManager.pickup().getNeeds()
                                    .getOrDefault(created.itemId(), 0L) > 0L
                            && containers != null && containers.loaded()
                            && !containers.entries().isEmpty();
                });
                awaitClient(ctx, "真实区域权威库存未回流", client -> {
                    var list = gui.getMaterialList();
                    return list.isPreparationKnown() && list.getMaterialsAll().stream()
                            .anyMatch(entry -> entry.getDatabaseId() == created.materialId()
                                    && entry.getStagingCount() == 32L
                                    && entry.getWarehouseCount() == 16L);
                });
                awaitClient(ctx, "协议5握手未建立", client -> ClientProtocolState.isUsable());
                oldSession = ctx.computeOnClient(client ->
                        ClientSessionManager.current().orElseThrow(
                                () -> new AssertionError("协议5客户端会话未建立")));
                oldConnection = oldSession.connection();
                oldToken = oldSession.token();
                oldGeneration = FoundationStoreFixture.connection(server, player);
                if (oldGeneration <= 0L) throw new AssertionError("真实协议5连接未建立服务端代次");
            }

            // 连接在此处关闭：真实 DISCONNECT，专服继续存活。
            ctx.waitTicks(20);
            assertDisconnectedClient(ctx, oldSession);
            assertDisconnectedServer(ctx, server, project, playerId);

            final FoundationStoreFixture.Project established = project;
            final ClientConnectionSession previousSession = oldSession;
            final Object previousConnection = oldConnection;
            final long previousToken = oldToken;
            final long previousGeneration = oldGeneration;
            final UUID player = playerId;
            try (var connection = server.connect()) {
                ctx.waitTicks(20);
                awaitClient(ctx, "重连后客户端会话未重建", client ->
                        ClientSessionManager.current().isPresent());
                if (ctx.computeOnClient(client ->
                        ClientSessionManager.current().orElse(null) == previousSession)) {
                    throw new AssertionError("重连后仍暴露旧客户端会话");
                }
                if (ctx.computeOnClient(client ->
                        ClientSessionManager.isCurrent(previousConnection, previousToken))) {
                    throw new AssertionError("旧连接身份仍被重连会话接受");
                }
                if (ctx.computeOnClient(client -> ClientProtocolState.onHandshakeResponse(
                        previousConnection, previousToken, ProtocolVersion.SCOPED_TEAM_MANAGEMENT,
                        "stale", true))) {
                    throw new AssertionError("旧 Hello 被重连会话接受");
                }
                long newGeneration = awaitConnection(ctx, server, player, previousGeneration);
                if (newGeneration <= previousGeneration) {
                    throw new AssertionError("重连没有产生新的服务端连接代次: "
                            + previousGeneration + " -> " + newGeneration);
                }
                if (server.computeOnServer(instance ->
                        ServerRuntimeRegistry.get(instance).store().findProject(established.id())
                                .join().isEmpty())) {
                    throw new AssertionError("断开/重连不应删除持久项目");
                }
            }
            FoundationStoreFixture.cleanup(server, project, areas);
        } finally {
            resetClient(ctx);
        }
    }

    private static void assertDisconnectedClient(ClientGameTestContext ctx,
            ClientConnectionSession oldSession) {
        awaitClient(ctx, "断开后客户端状态残留", client -> {
            String leaked = leakedClientState(client, oldSession);
            if (!leaked.isEmpty()) throw new AssertionError("断线后客户端状态残留：" + leaked);
            return true;
        });
    }

    private static String leakedClientState(Minecraft client, ClientConnectionSession oldSession) {
        StringBuilder leaked = new StringBuilder();
        if (SyncMaterialClient.getActiveMaterialList() != null) leaked.append("HUD 材料清单未清空；");
        if (InventoryWatcher.isWatching()) leaked.append("背包监听未解除（会朝新服发旧 schematicId）；");
        var pickup = ClientSessionManager.pickup();
        if (pickup.isActive() || !pickup.getNeeds().isEmpty()) leaked.append("取货模式状态未清空；");
        StagingAreaRenderer renderer = StagingAreaRenderer.getInstance();
        if (!renderer.getWarehouseAreas().isEmpty()) leaked.append("仓库线框数据未清空；");
        if (!renderer.getWarehouseContainers().isEmpty()) leaked.append("仓库容器数据未清空；");
        if (StagingAreaSelector.getInstance().isActive()) leaked.append("准星选区模式未退出；");
        if (ClientProtocolState.isUsable()) leaked.append("协议握手状态未重置；");
        if (ClientSessionManager.current().isPresent() || ClientSessionManager.isConnected()) {
            leaked.append("客户端会话未封闭；");
        }
        if (oldSession != null && (oldSession.isOpen()
                || oldSession.projectView().projectStore().isPresent())) {
            leaked.append("旧客户端会话仍开放；");
        }
        if (!leaked.isEmpty()) {
            leaked.append("连接代次=").append(TeamManagementClient.connectionToken())
                    .append("，当前界面=").append(ClientScreenAccess.currentScreen(client));
        }
        return leaked.toString();
    }

    private static void assertDisconnectedServer(ClientGameTestContext ctx,
            TestDedicatedServerContext server, FoundationStoreFixture.Project project, UUID playerId) {
        awaitServer(ctx, server, "断开后服务端连接/视图/订阅未清理", instance -> {
            ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
            return runtime != null && runtime.isOpen()
                    && runtime.connection(playerId) == 0L
                    && runtime.views().viewCount() == 0
                    && runtime.interests().interestCount() == 0
                    && runtime.subscribers(project.id()).isEmpty();
        });
    }

    private static long awaitConnection(ClientGameTestContext ctx, TestDedicatedServerContext server,
            UUID playerId, long previous) {
        for (int elapsed = 0; elapsed <= WAIT_TICKS; elapsed += 5) {
            long connection = FoundationStoreFixture.connection(server, playerId);
            if (connection > previous) return connection;
            if (elapsed == WAIT_TICKS) break;
            ctx.waitTicks(5);
        }
        return FoundationStoreFixture.connection(server, playerId);
    }

    private static GuiMaterialList openProject(ClientGameTestContext ctx,
            FoundationStoreFixture.Project project) {
        if (!ctx.computeOnClient(client -> SyncMaterialClient.requestMaterialList(project.id()))) {
            throw new AssertionError("协议5项目视图请求未被接受: " + project.id());
        }
        ctx.waitForScreen(GuiMaterialList.class);
        GuiMaterialList gui = ctx.computeOnClient(client ->
                (GuiMaterialList) ClientScreenAccess.currentScreen(client));
        awaitClient(ctx, "协议5真实项目进度/材料未交付: " + project.id(), client -> {
            if (ClientScreenAccess.currentScreen(client) != gui) return false;
            var list = gui.getMaterialList();
            return list.hasProjectProgress() && list.getMaterialsAll().stream().anyMatch(entry ->
                    entry.getDatabaseId() == project.materialId()
                            && entry.itemId().equals(project.itemId())
                            && entry.getCountTotal() == project.required());
        });
        return gui;
    }

    private static void claim(ClientGameTestContext ctx, TestDedicatedServerContext server,
            FoundationStoreFixture.Project project, UUID playerId) {
        long requestId = ctx.computeOnClient(client -> ProjectViewClient.current()
                .orElseThrow(() -> new AssertionError("协议5客户端视图未建立"))
                .join(project.id(), project.materialId(), List.of(
                        new ProjectViewCommandC2SPacket.InventoryCount(project.materialId(), 0L))));
        if (requestId <= 0L) throw new AssertionError("协议5 typed 认领请求未发出");
        awaitServer(ctx, server, "协议5 typed 认领未落库", instance -> {
            ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
            return runtime != null && runtime.store().claims(project.id()).join().stream()
                    .anyMatch(claim -> claim.materialId() == project.materialId()
                            && claim.player().uuid().equals(playerId));
        });
    }

    private static UUID playerId(TestDedicatedServerContext server) {
        return server.computeOnServer(instance -> {
            ServerPlayer player = instance.getPlayerList().getPlayerByName(FoundationStoreFixture.OWNER_NAME);
            if (player == null) throw new AssertionError("测试玩家不在线");
            return player.getUUID();
        });
    }

    private static void awaitClient(ClientGameTestContext ctx, String message,
            java.util.function.Predicate<Minecraft> condition) {
        for (int elapsed = 0; elapsed <= WAIT_TICKS; elapsed += 5) {
            if (Boolean.TRUE.equals(ctx.computeOnClient(condition::test))) return;
            if (elapsed == WAIT_TICKS) break;
            ctx.waitTicks(5);
        }
        throw new AssertionError(message);
    }

    private static void awaitServer(ClientGameTestContext ctx, TestDedicatedServerContext server,
            String message, java.util.function.Predicate<net.minecraft.server.MinecraftServer> condition) {
        for (int elapsed = 0; elapsed <= WAIT_TICKS; elapsed += 5) {
            if (Boolean.TRUE.equals(server.computeOnServer(condition::test))) return;
            if (elapsed == WAIT_TICKS) break;
            ctx.waitTicks(5);
        }
        throw new AssertionError(message);
    }

    private static void resetClient(ClientGameTestContext ctx) {
        ctx.runOnClient(client -> {
            if (ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui) gui.closeGui(false);
            ProjectViewClient.current().ifPresent(view -> view.closeProject(true));
            InventoryWatcher.clearContext();
            ClientSessionManager.pickup().clear();
            StagingAreaRenderer.getInstance().clearWarehouseContainers();
            StagingAreaRenderer.getInstance().clearWarehouseAreas();
        });
    }
}
