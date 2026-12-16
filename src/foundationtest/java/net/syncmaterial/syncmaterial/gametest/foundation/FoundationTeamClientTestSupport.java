package net.syncmaterial.syncmaterial.gametest.foundation;

import com.mojang.authlib.GameProfile;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.level.GameType;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectViewAssembler;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.TeamManagementClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.MaterialListEntry;
import net.syncmaterial.syncmaterial.core.CollaborationOutcome;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.ProjectProgressSnapshot;
import net.syncmaterial.syncmaterial.core.ProjectViewAction;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.core.TeamAction;
import net.syncmaterial.syncmaterial.core.TeamCommand;
import net.syncmaterial.syncmaterial.core.TeamOutcome;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.NetworkLifecycle;
import net.syncmaterial.syncmaterial.network.ProjectViewPackets;
import net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket;
import net.syncmaterial.syncmaterial.network.ProjectViewS2CPacket;
import net.syncmaterial.syncmaterial.network.ProtocolHandshake;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.server.runtime.ProjectViewTracker;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/** Independent multi-connection helpers for the Foundation team migration group. */
final class FoundationTeamClientTestSupport {
    private static final int WAIT_LIMIT_TICKS = 200;

    private FoundationTeamClientTestSupport() {}

    static FoundationStoreFixture.Project seed(ClientGameTestContext context,
            TestDedicatedServerContext server, String label) {
        context.waitTicks(20);
        return FoundationStoreFixture.seedProject(context, server, label,
                net.minecraft.world.level.block.Blocks.DIRT, 64);
    }

    static GuiMaterialList openMaterialList(ClientGameTestContext context,
            FoundationStoreFixture.Project project) {
        context.waitFor(client -> ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS));
        context.runOnClient(client -> {
            if (!SyncMaterialClient.requestMaterialList(project.id())) {
                throw new AssertionError("Foundation 项目视图未能建立: " + project.id());
            }
        });
        context.waitForScreen(GuiMaterialList.class);
        GuiMaterialList gui = context.computeOnClient(client ->
                (GuiMaterialList) ClientScreenAccess.currentScreen(client));
        await(context, "真实材料列表与 typed 初始快照", () -> context.computeOnClient(client ->
                ClientScreenAccess.currentScreen(client) == gui
                        && gui.getMaterialList().hasProjectProgress()
                        && gui.getMaterialList().getMaterialsAll().stream()
                        .anyMatch(entry -> entry.getDatabaseId() == project.materialId())));
        return gui;
    }

    static MaterialListEntry entry(GuiMaterialList gui, int materialId) {
        return gui.getMaterialList().getMaterialsAll().stream()
                .filter(entry -> entry.getDatabaseId() == materialId)
                .findFirst().orElseThrow(() -> new AssertionError("材料行不存在: " + materialId));
    }

    static int participantCount(ClientGameTestContext context, GuiMaterialList gui, int materialId) {
        return context.computeOnClient(client -> entry(gui, materialId).getParticipants().size());
    }

    static boolean hasParticipant(ClientGameTestContext context, GuiMaterialList gui,
            int materialId, String playerName) {
        return context.computeOnClient(client -> entry(gui, materialId).getParticipants().stream()
                .anyMatch(participant -> participant.playerName().equals(playerName)));
    }

    static ServerRuntime runtime(TestDedicatedServerContext server) {
        return server.computeOnServer(instance -> {
            ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
            if (runtime == null || !runtime.isOpen()) {
                throw new AssertionError("Foundation runtime 未安装或已关闭");
            }
            return runtime;
        });
    }

    static PlayerIdentity owner(TestDedicatedServerContext server,
            FoundationStoreFixture.Project project) {
        return FoundationStoreFixture.teamState(server, project).owner();
    }

    static TeamOutcome team(ServerRuntime runtime, FoundationStoreFixture.Project project,
            long requestId, TeamAction action, PlayerIdentity actor, List<Integer> materials,
            List<PlayerIdentity> targets) {
        TeamCommand command = new TeamCommand(project.id(), requestId, action, -1, materials, targets);
        TeamOutcome outcome = runtime.teams().execute(command, actor, () -> true).join();
        if (outcome == null) throw new AssertionError("团队生产命令没有结果: " + action);
        return outcome;
    }

    static long claimCount(TestDedicatedServerContext server, FoundationStoreFixture.Project project,
            PlayerIdentity player) {
        return server.computeOnServer(instance -> ServerRuntimeRegistry.get(instance).store()
                .claims(project.id()).join().stream()
                .filter(claim -> claim.materialId() == project.materialId())
                .filter(claim -> sameIdentity(claim.player(), player)).count());
    }

    static long totalClaimCount(TestDedicatedServerContext server,
            FoundationStoreFixture.Project project) {
        return server.computeOnServer(instance -> ServerRuntimeRegistry.get(instance).store()
                .claims(project.id()).join().stream()
                .filter(claim -> claim.materialId() == project.materialId()).count());
    }

    static boolean sameIdentity(PlayerIdentity left, PlayerIdentity right) {
        if (left.hasUuid() && right.hasUuid()) return left.uuid().equals(right.uuid());
        return left.name().equals(right.name());
    }

    static ViewRef view(TestDedicatedServerContext server, FoundationStoreFixture.Project project,
            UUID playerId) {
        return server.computeOnServer(instance -> ServerRuntimeRegistry.get(instance).views()
                .views(project.id(), InterestKind.MATERIALS).stream()
                .filter(view -> view.playerId().equals(playerId)).findFirst()
                .map(view -> new ViewRef(view.viewId(), view.generation())).orElse(null));
    }

    static boolean unsubscribed(TestDedicatedServerContext server,
            FoundationStoreFixture.Project project, UUID playerId) {
        return server.computeOnServer(instance -> {
            ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
            long connection = runtime.connection(playerId);
            boolean noView = runtime.views().views(project.id(), InterestKind.MATERIALS).stream()
                    .noneMatch(view -> view.playerId().equals(playerId));
            boolean noInterests = connection <= 0
                    || runtime.interests().interests(playerId, connection).isEmpty();
            return noView && noInterests && !runtime.subscribers(project.id()).contains(playerId);
        });
    }

    static void injectStaleOperation(ClientGameTestContext context,
            FoundationStoreFixture.Project project, ViewRef view, long requestId, ProjectViewAction action) {
        context.runOnClient(client -> {
            CollaborationOutcome outcome = new CollaborationOutcome(
                    action == ProjectViewAction.JOIN ? CollaborationOutcome.Action.JOIN
                            : CollaborationOutcome.Action.LEAVE,
                    CollaborationOutcome.Status.APPLIED, project.id(), project.materialId());
            ProjectViewS2CPacket stale = ProjectViewPackets.operation(
                    ProjectViewScope.project(project.id()), requestId, view.viewId(), view.generation(), outcome);
            ProjectViewClient session = ProjectViewClient.current().orElseThrow(() ->
                    new AssertionError("项目视图会话缺失，无法注入迟到回包"));
            session.onPacket(client.getConnection(), TeamManagementClient.connectionToken(), stale);
        });
    }

    static void await(ClientGameTestContext context, String phase, BooleanSupplier condition) {
        for (int elapsed = 0; elapsed < WAIT_LIMIT_TICKS; elapsed += 5) {
            if (condition.getAsBoolean()) return;
            context.waitTicks(5);
        }
        throw new AssertionError("Foundation 客户端场景等待超时: " + phase);
    }

    static void cleanup(TestDedicatedServerContext server, FoundationStoreFixture.Project project) {
        if (project == null) return;
        try {
            FoundationStoreFixture.cleanup(server, project, null);
        } catch (RuntimeException ignored) {
            // The dedicated test server may already be closing.
        }
    }

    static void resetClient(ClientGameTestContext context) {
        context.runOnClient(client -> {
            ClientScreenAccess.showScreen(client, null);
            InventoryWatcher.clearContext();
        });
    }

    record ViewRef(long viewId, long generation) {}

    /** A real additional ServerPlayer/connection with a production MATERIALS view. */
    static final class Bot implements AutoCloseable {
        private final TestDedicatedServerContext server;
        private final MinecraftServer minecraftServer;
        private final ServerPlayer player;
        private final PlayerIdentity identity;
        private final List<Object> outbound;
        private final ProjectViewScope scope;
        private final long connectionGeneration;
        private final long viewId = 1L;
        private final long viewGeneration = 1L;
        private boolean closed;

        private Bot(TestDedicatedServerContext server, MinecraftServer minecraftServer, ServerPlayer player,
                List<Object> outbound, ProjectViewScope scope, long connectionGeneration) {
            this.server = server;
            this.minecraftServer = minecraftServer;
            this.player = player;
            this.identity = new PlayerIdentity(player.getUUID(), player.getName().getString());
            this.outbound = outbound;
            this.scope = scope;
            this.connectionGeneration = connectionGeneration;
        }

        static Bot spawn(TestDedicatedServerContext server, String name,
                FoundationStoreFixture.Project project) {
            if (name.length() > 16) throw new AssertionError("假人名超过 Minecraft 16 字符限制: " + name);
            return server.computeOnServer(instance -> {
                ServerLevel level = instance.overworld();
                GameProfile profile = new GameProfile(UUID.randomUUID(), name);
                CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile, false);
                ServerPlayer bot = new ServerPlayer(instance, level, cookie.gameProfile(),
                        cookie.clientInformation()) {
                    @Override
                    public GameType gameMode() {
                        return GameType.CREATIVE;
                    }
                };
                ServerPlayer anchor = instance.getPlayerList().getPlayerByName(FoundationStoreFixture.OWNER_NAME);
                if (anchor == null) throw new AssertionError("真实玩家不在线，无法选择已加载的假人位置");
                bot.setPos(anchor.getX(), anchor.getY(), anchor.getZ());
                List<Object> captured = new CopyOnWriteArrayList<>();
                Connection connection = new Connection(PacketFlow.SERVERBOUND) {
                    private Channel outboundChannel;

                    @Override
                    public void channelActive(ChannelHandlerContext context) throws Exception {
                        super.channelActive(context);
                        outboundChannel = context.channel();
                    }

                    @Override
                    public void send(Packet<?> packet, ChannelFutureListener listener, boolean flush) {
                        captured.add(packet);
                        var future = flush ? outboundChannel.writeAndFlush(packet)
                                : outboundChannel.write(packet);
                        if (listener != null) future.addListener(listener);
                    }
                };
                new EmbeddedChannel(connection);
                instance.getPlayerList().placeNewPlayer(connection, bot, cookie);
                if (!ProtocolHandshake.recordHandshake(instance, bot, ProtocolVersion.CURRENT,
                        "foundation-team-bot")) {
                    throw new AssertionError("假人协议5握手失败");
                }
                ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
                runtime.connected(bot.getUUID(), bot.connection);
                long generation = runtime.connection(bot.getUUID());
                if (generation <= 0) throw new AssertionError("假人没有真实 Foundation 连接代次");
                ProjectViewScope scope = ProjectViewScope.project(project.id());
                ProjectViewTracker.View view = runtime.views().open(bot.getUUID(), generation, scope,
                        1L, 1L, InterestKind.MATERIALS.bit());
                if (view == null) throw new AssertionError("假人 MATERIALS 视图未建立");
                runtime.requestBroadcast(project.id());
                return new Bot(server, instance, bot, captured, scope, generation);
            });
        }

        PlayerIdentity identity() {
            return identity;
        }

        UUID playerId() {
            return player.getUUID();
        }

        String name() {
            return identity.name();
        }

        /** Sends a real C2S packet through this connection's production packet listener. */
        void sendCollaboration(ProjectViewAction action, long requestId, int materialId) {
            List<ProjectViewCommandC2SPacket.InventoryCount> inventory = action == ProjectViewAction.JOIN
                    ? List.of(new ProjectViewCommandC2SPacket.InventoryCount(materialId, 0L)) : List.of();
            ProjectViewCommandC2SPacket command = new ProjectViewCommandC2SPacket(scope, requestId,
                    viewId, viewGeneration, action, null, materialId, 0, 0,
                    java.util.Optional.empty(), inventory);
            ServerboundCustomPayloadPacket packet = new ServerboundCustomPayloadPacket(command);
            minecraftServer.execute(() -> {
                if (player.connection == null) throw new AssertionError("假人连接已关闭，无法发送 C2S");
                packet.handle(player.connection);
            });
        }

        boolean operationSucceeded(long requestId) {
            ProjectViewS2CPacket operation = operation(requestId);
            return operation != null && operation.success();
        }

        boolean operationsSettled(List<Long> requestIds) {
            return requestIds.stream().allMatch(requestId -> {
                ProjectViewS2CPacket operation = operation(requestId);
                return operation != null && (operation.success() || "SUPERSEDED".equals(operation.message()));
            });
        }

        private ProjectViewS2CPacket operation(long requestId) {
            for (int index = outbound.size() - 1; index >= 0; index--) {
                Object message = outbound.get(index);
                if (message instanceof ClientboundCustomPayloadPacket packet
                        && packet.payload() instanceof ProjectViewS2CPacket view
                        && view.result() == ProjectViewS2CPacket.Result.OPERATION
                        && view.requestId() == requestId) {
                    return view;
                }
            }
            return null;
        }

        boolean isOnline() {
            return Boolean.TRUE.equals(server.computeOnServer(instance ->
                    instance.getPlayerList().getPlayer(player.getUUID()) == player));
        }

        ProjectProgressSnapshot latestProgress() {
            ProjectViewAssembler assembler = new ProjectViewAssembler();
            if (!assembler.openView(player.connection, connectionGeneration, scope, viewId, viewGeneration)) {
                throw new AssertionError("假人 typed 组装视图未能建立");
            }
            ProjectProgressSnapshot latest = null;
            for (Object message : outbound) {
                if (!(message instanceof ClientboundCustomPayloadPacket packet)
                        || !(packet.payload() instanceof ProjectViewS2CPacket view)
                        || view.result() != ProjectViewS2CPacket.Result.PROGRESS_PART) continue;
                ProjectViewAssembler.Outcome outcome = assembler.accept(
                        player.connection, connectionGeneration, view);
                if (outcome instanceof ProjectViewAssembler.Failed failure) {
                    throw new AssertionError("假人 typed 分片组装失败: " + failure);
                }
                if (outcome instanceof ProjectViewAssembler.Complete complete) {
                    latest = complete.view().snapshot();
                }
            }
            return latest;
        }

        int latestParticipantCount(int materialId) {
            ProjectProgressSnapshot progress = latestProgress();
            if (progress == null) return -1;
            return progress.material(materialId).orElseThrow().participants().size();
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                server.computeOnServer(instance -> {
                    ServerPlayer current = instance.getPlayerList().getPlayer(player.getUUID());
                    if (current != null) {
                        NetworkLifecycle.onPlayerDisconnect(current);
                        instance.getPlayerList().remove(current);
                    }
                    return null;
                });
            } catch (RuntimeException ignored) {
                // The dedicated test server may already be closing.
            }
        }
    }
}
