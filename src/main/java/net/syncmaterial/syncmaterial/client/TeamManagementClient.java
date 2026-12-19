package net.syncmaterial.syncmaterial.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

import fi.dy.masa.malilib.gui.Message.MessageType;
import fi.dy.masa.malilib.util.InfoUtils;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.GuiPlayerSelectDialog;
import net.syncmaterial.syncmaterial.client.gui.MaterialSelection;
import net.syncmaterial.syncmaterial.client.gui.SyncMaterialList;
import net.syncmaterial.syncmaterial.client.session.ClientConnectionSession;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.TeamAction;
import net.syncmaterial.syncmaterial.core.TeamCommand;
import net.syncmaterial.syncmaterial.core.TeamLimits;
import net.syncmaterial.syncmaterial.core.TeamResponse;
import net.syncmaterial.syncmaterial.core.TeamState;
import net.syncmaterial.syncmaterial.network.BatchAssignC2SPacket;
import net.syncmaterial.syncmaterial.network.BatchAssignResponseS2CPacket;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.KickFromMaterialC2SPacket;
import net.syncmaterial.syncmaterial.network.KickFromMaterialResponseS2CPacket;
import net.syncmaterial.syncmaterial.network.OwnerActionC2SPacket;
import net.syncmaterial.syncmaterial.network.OwnerActionResponseS2CPacket;
import net.syncmaterial.syncmaterial.network.PlayerListRequestC2SPacket;
import net.syncmaterial.syncmaterial.network.PlayerListResponseS2CPacket.PlayerInfo;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.network.TeamCommandC2SPacket;

/**
 * 项目级团队管理的客户端关联层（协议 4）。
 *
 * <p>所有管理请求都在发起时捕获四样东西：连接代次、项目、原始材料列表界面、
 * 发起请求的弹窗。响应只按 requestId 回到这份捕获，不按"当前屏幕是什么类型"
 * 猜归属；断线、换项目、原理图删除、列表或弹窗关闭都会使捕获失效。requestId 为 0
 * 的包是服务端主动推送的权威团队状态，只更新已知角色，绝不打开界面、绝不清空
 * 材料目录或区域库存状态。</p>
 *
 * <p>旧服务端（协议 &lt; 4）继续使用冻结的 Phase 4 包。旧响应没有 requestId 与
 * 项目字段，只能靠"同一项目 + 每种包 FIFO"关联；因此不支持并发的跨项目请求，
 * 也不会把任何没有对应请求的广播套到当前界面上。旧服务端仍可能向订阅者广播
 * 额外响应，这种无法消除的错配风险在旧模式中明确保留，不假装可以完全关联。</p>
 *
 * <p>本类的全部可变状态都由 {@link SessionState} 持有，并随
 * {@link ClientConnectionSession} 一同创建、关闭；连接生命周期（代次、当前连接、
 * 是否已连接、延迟清理）唯一委托 {@link ClientSessionManager}。静态方法只是当前
 * 会话状态的访问入口，不再内置第二套连接状态。</p>
 */
public final class TeamManagementClient {
    private static String tr(String key, Object... args) {
        return fi.dy.masa.malilib.util.StringUtils.translate(key, args);
    }

    private enum LegacyKind {
        OWNER_ACTION,
        ASSIGN,
        KICK,
        PLAYERS
    }

    private static final class PendingRequest {
        final long requestId;
        final String projectId;
        final TeamAction action;
        final long generation;
        final GuiMaterialList list;
        final GuiPlayerSelectDialog dialog;
        final OperationGroup group;
        /** 客户端 tick 有界寿命；由会话 tick 递减，归零即超时解绑。 */
        int ticksRemaining = REQUEST_LIFETIME_TICKS;

        PendingRequest(long requestId, String projectId, TeamAction action, long generation,
                       GuiMaterialList list, GuiPlayerSelectDialog dialog, OperationGroup group) {
            this.requestId = requestId;
            this.projectId = projectId;
            this.action = action;
            this.generation = generation;
            this.list = list;
            this.dialog = dialog;
            this.group = group;
        }

        boolean isPlayersRequest() {
            return this.action == TeamAction.PLAYERS;
        }
    }

    private static final class OperationGroup {
        final String projectId;
        final long generation;
        final GuiMaterialList list;
        final GuiPlayerSelectDialog dialog;
        final TeamAction action;
        final List<Integer> materialIds;
        final MaterialSelection.Snapshot selectionSnapshot;
        final List<PlayerIdentity> allTargets;
        final Deque<PlayerIdentity> remaining = new ArrayDeque<>();
        final boolean singleRequest;
        final boolean scoped;
        boolean awaiting;
        boolean finished;
        boolean anySuccess;
        int failures;
        final List<PlayerIdentity> succeededTargets = new ArrayList<>();
        final List<PlayerIdentity> failedTargets = new ArrayList<>();
        final List<String> successMessages = new ArrayList<>();
        final List<String> failureMessages = new ArrayList<>();
        long processedTotal;
        long changedTotal;
        boolean countsKnown;
        String failureMessage = "";

        OperationGroup(String projectId, long generation, GuiMaterialList list,
                       GuiPlayerSelectDialog dialog, TeamAction action, List<Integer> materialIds,
                       List<PlayerIdentity> targets, boolean singleRequest, boolean scoped,
                       MaterialSelection.Snapshot selectionSnapshot) {
            this.projectId = projectId;
            this.generation = generation;
            this.list = list;
            this.dialog = dialog;
            this.action = action;
            this.materialIds = List.copyOf(materialIds);
            this.selectionSnapshot = selectionSnapshot == null ? MaterialSelection.Snapshot.empty() : selectionSnapshot;
            this.allTargets = List.copyOf(targets);
            this.singleRequest = singleRequest;
            this.scoped = scoped;
            if (!singleRequest) {
                this.remaining.addAll(targets);
            }
        }
    }

    private static final class LegacyPending {
        final LegacyKind kind;
        final String projectId;
        final long generation;
        final GuiMaterialList list;
        final GuiPlayerSelectDialog dialog;
        final OperationGroup group;
        /** 客户端 tick 有界寿命；由会话 tick 递减，归零即换成不持 screen 的占位。 */
        int ticksRemaining = REQUEST_LIFETIME_TICKS;
        /** 过期占位：继续占据 FIFO 队头阻断同类新 write，直到迟回包被消费或连接重建。 */
        final boolean expired;

        LegacyPending(LegacyKind kind, String projectId, long generation,
                      GuiMaterialList list, GuiPlayerSelectDialog dialog, OperationGroup group) {
            this(kind, projectId, generation, list, dialog, group, false);
        }

        LegacyPending(LegacyKind kind, String projectId, long generation,
                      GuiMaterialList list, GuiPlayerSelectDialog dialog, OperationGroup group,
                      boolean expired) {
            this.kind = kind;
            this.projectId = projectId;
            this.generation = generation;
            this.list = list;
            this.dialog = dialog;
            this.group = group;
            this.expired = expired;
        }
    }

    private static final Consumer<CustomPacketPayload> DEFAULT_TRANSPORT =
            payload -> ClientPlayNetworking.send(payload);

    /**
     * 一个 {@link ClientConnectionSession} 独占的团队管理状态：待处理请求、旧服务端
     * FIFO、已知角色状态与序号、当前项目/界面绑定，以及传输和身份/屏幕提供者。
     * 关闭会话时 {@link #clear()} 静默丢弃全部捕获，不伪造任何团队操作结果。
     */
    public static final class SessionState {
        private final Map<Long, PendingRequest> PENDING = new LinkedHashMap<>();
        private final Map<LegacyKind, Deque<LegacyPending>> LEGACY_QUEUES =
                new EnumMap<>(LegacyKind.class);
        private final Map<String, TeamState> TEAM_STATES = new HashMap<>();
        private final Map<String, Long> TEAM_SEQUENCES = new HashMap<>();
        private Consumer<CustomPacketPayload> transport = DEFAULT_TRANSPORT;
        private Supplier<PlayerIdentity> identityProvider = TeamManagementClient::minecraftIdentity;
        private Supplier<Screen> screenProvider = TeamManagementClient::minecraftScreen;
        /** Scope of the captured management UI, not a second material-project owner. */
        private String activeProject;
        private GuiMaterialList activeGui;

        public SessionState() {
        }

        /**
         * 绑定归属会话的发送端口：请求只经原连接的 transport 发出，
         * 旧会话的延迟发送不可能落到新连接。生产由 ClientConnectionSession 构造时调用。
         */
        public void bindTransport(Consumer<CustomPacketPayload> ownerTransport) {
            if (ownerTransport != null) {
                this.transport = ownerTransport;
            }
        }

        /** 当前待处理请求计数（协议 4）；测试与诊断用。 */
        public int pendingRequestCount() {
            return this.PENDING.size();
        }

        /** 连接关闭：丢弃所有待处理请求与角色状态，并恢复生产提供者。 */
        public void clear() {
            this.PENDING.clear();
            this.LEGACY_QUEUES.clear();
            this.TEAM_STATES.clear();
            this.TEAM_SEQUENCES.clear();
            this.activeProject = null;
            this.activeGui = null;
            this.transport = DEFAULT_TRANSPORT;
            this.identityProvider = TeamManagementClient::minecraftIdentity;
            this.screenProvider = TeamManagementClient::minecraftScreen;
        }
    }

    private static final AtomicLong NEXT_REQUEST_ID = new AtomicLong(1);

    /** 测试专用的新会话默认提供者；生产环境始终为 null。 */
    private static Consumer<CustomPacketPayload> testTransport;
    private static Supplier<PlayerIdentity> testIdentityProvider;
    private static Supplier<Screen> testScreenProvider;

    private TeamManagementClient() {
    }

    private static SessionState currentState() {
        return ClientSessionManager.current()
                .filter(ClientConnectionSession::isOpen)
                .map(ClientConnectionSession::teamManagement)
                .orElse(null);
    }

    private static void applyTestProviders(SessionState state) {
        if (testTransport != null) {
            state.transport = testTransport;
        }
        if (testIdentityProvider != null) {
            state.identityProvider = testIdentityProvider;
        }
        if (testScreenProvider != null) {
            state.screenProvider = testScreenProvider;
        }
    }

    // ========== 生命周期 ==========

    /** 进入服务器：开启新的连接代次，旧连接的所有关联与状态全部作废。 */
    public static void onJoin() {
        onJoin(new Object());
    }

    public static void onJoin(Object connection) {
        ClientConnectionSession session = ClientSessionManager.join(connection);
        applyTestProviders(session.teamManagement());
        // requestId 在进程内保持单调递增，不随连接重置：连接代次已经负责隔离旧回包。
    }

    /** Client-thread convenience; networking callbacks invalidate the original connection only. */
    public static void onDisconnect() {
        finishDisconnect(invalidateConnection());
    }

    /** Netty may invalidate the connection, but only the client thread owns mutable maps. */
    public static long invalidateConnection() {
        return ClientSessionManager.invalidateConnection();
    }

    public static long invalidateConnection(Object connection) {
        return ClientSessionManager.invalidateConnection(connection);
    }

    /** Client ticks own this backstop because Minecraft.disconnect may cancel queued tasks. */
    public static boolean finishPendingDisconnect() {
        return ClientSessionManager.finishPendingDisconnect();
    }

    public static boolean finishDisconnect(long token) {
        return ClientSessionManager.finishDisconnect(token);
    }

    // ========== 客户端 tick：请求的 200 tick 有界寿命 ==========

    /**
     * 客户端 tick 驱动的请求寿命：协议 4 PENDING 与旧协议 FIFO 请求超过
     * {@link #REQUEST_LIFETIME_TICKS} 无回包即超时。主线程从 SyncMaterialClient 的
     * END_CLIENT_TICK 调用；只在当前可用会话内推进，断线待清理的旧会话不参与。
     */
    public static void tick() {
        SessionState state = currentState();
        if (state != null) {
            tickSessionState(state);
        }
    }

    static void tickSessionState(SessionState state) {
        if (state.PENDING.isEmpty() && state.LEGACY_QUEUES.isEmpty()) {
            return;
        }
        var scoped = state.PENDING.entrySet().iterator();
        while (scoped.hasNext()) {
            PendingRequest pending = scoped.next().getValue();
            if (pending.ticksRemaining > 0) {
                pending.ticksRemaining--;
            }
            if (pending.ticksRemaining > 0) {
                continue;
            }
            scoped.remove();
            expirePending(pending.group, pending.dialog);
        }
        for (Map.Entry<LegacyKind, Deque<LegacyPending>> entry : state.LEGACY_QUEUES.entrySet()) {
            Deque<LegacyPending> queue = entry.getValue();
            boolean expiredAny = false;
            for (LegacyPending pending : queue) {
                if (pending.expired) {
                    continue;
                }
                if (pending.ticksRemaining > 0) {
                    pending.ticksRemaining--;
                }
                if (pending.ticksRemaining <= 0) {
                    expiredAny = true;
                }
            }
            if (!expiredAny) {
                continue;
            }
            // 过期项原位换成不持 screen 的占位：同类新 write 继续被阻断，
            // 直到迟回包被消费或连接重建；每类至多一项，不会无界堆积。
            Deque<LegacyPending> updated = new ArrayDeque<>(queue.size());
            boolean changed = false;
            for (LegacyPending pending : queue) {
                if (!pending.expired && pending.ticksRemaining <= 0) {
                    updated.addLast(new LegacyPending(pending.kind, pending.projectId,
                            pending.generation, null, null, null, true));
                    expirePending(pending.group, pending.dialog);
                    changed = true;
                } else {
                    updated.addLast(pending);
                }
            }
            if (changed) {
                state.LEGACY_QUEUES.put(entry.getKey(), updated);
            }
        }
    }

    /**
     * 200 tick 等待窗口到期：只解绑提交等待并给出未确认结果——不伪造服务端失败、
     * 不清材料选择、不推进剩余目标、不自动重发。
     */
    private static void expirePending(OperationGroup group, GuiPlayerSelectDialog dialog) {
        if (group != null) {
            if (group.finished) {
                return;
            }
            group.awaiting = false;
            group.finished = true;
            if (group.dialog != null) {
                String partial = null;
                if (group.anySuccess) {
                    PlayerIdentity pendingTarget = group.singleRequest ? null : group.remaining.peek();
                    partial = partialFeedback(group, pendingTarget,
                            "syncmaterial.gui.team.result.unconfirmed", null);
                    clearSucceededDialogSelections(group);
                }
                group.dialog.onGroupUnconfirmed(group.action);
                if (partial != null) {
                    group.dialog.addMessage(MessageType.WARNING, partial);
                }
            } else if (group.list != null) {
                group.list.onTeamFeedback(false, unconfirmedCopy());
            }
            return;
        }
        if (dialog != null) {
            dialog.onPlayerListFailed(unconfirmedCopy());
        }
    }

    /** 材料列表界面打开（或同一项目重新打开）：重新绑定原始界面并应用已知角色。 */
    public static void onMaterialListOpened(GuiMaterialList gui) {
        if (gui == null) {
            return;
        }
        SessionState state = currentState();
        if (state == null) {
            return;
        }
        String project = gui.getSchematicId();
        if (project == null || project.isBlank()) {
            return;
        }
        if (state.activeGui != null && state.activeGui != gui) {
            invalidateForScreen(state, state.activeGui);
        }
        String activeProject = activeProject(state);
        if (activeProject != null && !activeProject.equals(project)) {
            invalidateAllRequests(state);
        }
        state.activeProject = project;
        bindActiveGui(state, gui);

        TeamState known = state.TEAM_STATES.get(project);
        if (known != null) {
            gui.applyTeamState(known, localIdentity(state));
            applyListPermissions(state, project, known);
        }
    }

    /**
     * 活跃界面引用只在客户端线程写入。单列一个方法避免 SpotBugs 把
     * “把可变的 Screen 参数存进静态字段”误判为对外暴露内部状态。
     */
    private static void bindActiveGui(SessionState state, GuiMaterialList gui) {
        state.activeGui = gui;
    }

    /** 材料列表界面关闭：属于该界面的待处理请求全部失效，但角色状态仍可供 HUD 使用。 */
    public static void onMaterialListClosed(GuiMaterialList gui) {
        if (gui == null) {
            return;
        }
        SessionState state = currentState();
        if (state == null) {
            return;
        }
        invalidateForScreen(state, gui);
        if (state.activeGui == gui) {
            state.activeGui = null;
        }
    }

    /**
     * 材料列表被标准 setScreen 移除（不经过 closeGui）。打开子弹窗时父列表也会收到
     * removed()，因此这里只丢弃直接绑定父界面的请求；弹窗自己的请求由弹窗 removed() 处理。
     */
    public static void onMaterialListRemoved(GuiMaterialList gui) {
        if (gui == null) {
            return;
        }
        SessionState state = currentState();
        if (state == null) {
            return;
        }
        invalidateDirectRequests(state, gui);
    }

    /** 弹窗被标准 setScreen 移除：不再接收该弹窗的任何回包或结束回调。 */
    public static void onDialogRemoved(GuiPlayerSelectDialog dialog) {
        onDialogDismissed(dialog);
    }

    /** 原理图删除：项目级状态与所有待处理请求一并丢弃。 */
    public static void onProjectDeleted(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            return;
        }
        SessionState state = currentState();
        if (state == null) {
            return;
        }
        invalidateProject(state, projectId);
        state.TEAM_STATES.remove(projectId);
        state.TEAM_SEQUENCES.remove(projectId);
        if (projectId.equals(activeProject(state))) {
            state.activeProject = null;
            state.activeGui = null;
        }
    }

    /** 弹窗被用户关闭：弹窗发起的玩家列表与操作组都不再接收回包。 */
    public static void onDialogDismissed(GuiPlayerSelectDialog dialog) {
        if (dialog == null) {
            return;
        }
        SessionState state = currentState();
        if (state == null) {
            return;
        }
        state.PENDING.values().removeIf(pending -> pending.dialog == dialog);
        for (Deque<LegacyPending> queue : state.LEGACY_QUEUES.values()) {
            queue.removeIf(pending -> pending.dialog == dialog);
        }
    }

    // ========== 查询 ==========

    /** 服务端是否支持协议 4 的项目级团队管理。 */
    public static boolean isScopedManagementSupported() {
        return ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_TEAM_MANAGEMENT);
    }

    /** 指定项目最近一次被接受的权威团队状态；没有则返回 null。 */
    public static TeamState getTeamState(String projectId) {
        if (projectId == null) {
            return null;
        }
        SessionState state = currentState();
        return state == null ? null : state.TEAM_STATES.get(projectId);
    }

    /**
     * 把名字解析为身份：优先使用已知 TeamState 中的 UUID，名字仅用于旧服务端或
     * 未解析身份。同名多身份时不在客户端猜一个，退回纯名字交给服务端判定。
     */
    public static PlayerIdentity resolveIdentity(String projectId, String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        SessionState state = currentState();
        TeamState team = state == null || projectId == null ? null : state.TEAM_STATES.get(projectId);
        if (team != null) {
            PlayerIdentity unique = null;
            boolean ambiguous = false;
            for (PlayerIdentity candidate : identitiesOf(team)) {
                if (candidate.name().equalsIgnoreCase(name)) {
                    if (unique == null) {
                        unique = candidate;
                    } else if (!unique.equals(candidate)) {
                        ambiguous = true;
                    }
                }
            }
            if (!ambiguous && unique != null) {
                return unique;
            }
        }
        return new PlayerIdentity(null, name);
    }

    private static List<PlayerIdentity> identitiesOf(TeamState state) {
        List<PlayerIdentity> identities = new ArrayList<>(state.deputies().size() + 1);
        identities.add(state.owner());
        identities.addAll(state.deputies());
        return identities;
    }

    // ========== 发起请求 ==========

    /** 玩家选择弹窗构造时请求目录；响应按 requestId 回到该弹窗，不要求它已经成为当前屏幕。 */
    public static void requestPlayerList(GuiPlayerSelectDialog dialog) {
        if (dialog == null) {
            return;
        }
        GuiMaterialList list = dialog.getMaterialList();
        SessionState state = currentState();
        String error = checkContext(state, dialog.getSchematicId(), list);
        if (error != null) {
            dialog.onPlayerListFailed(error);
            return;
        }
        if (!isCapturedScreenValid(state, list, dialog)) {
            dialog.onPlayerListFailed(tr("syncmaterial.gui.team.error.screen_closed"));
            return;
        }

        long generation = ClientSessionManager.connectionToken();
        if (isScopedManagementSupported()) {
            if (state.PENDING.size() + 1 > TeamLimits.IN_FLIGHT) {
                dialog.onPlayerListFailed(tr("syncmaterial.gui.team.error.rate_limited"));
                return;
            }
            long requestId = allocateRequestId();
            if (requestId < 0) {
                dialog.onPlayerListFailed(tr("syncmaterial.gui.team.error.request_ids_exhausted"));
                return;
            }
            state.PENDING.put(requestId, new PendingRequest(requestId, dialog.getSchematicId(),
                    TeamAction.PLAYERS, generation, list, dialog, null));
            try {
                state.transport.accept(new TeamCommandC2SPacket(new TeamCommand(dialog.getSchematicId(),
                        requestId, TeamAction.PLAYERS, -1, List.of(), List.of())));
            } catch (RuntimeException sendFailure) {
                state.PENDING.remove(requestId);
                dialog.onPlayerListFailed(tr("syncmaterial.gui.team.error.send_failed"));
            }
            return;
        }

        if (hasLegacyPending(state, LegacyKind.PLAYERS)) {
            dialog.onPlayerListFailed(tr("syncmaterial.gui.team.error.legacy_busy"));
            return;
        }
        LegacyPending pending = new LegacyPending(LegacyKind.PLAYERS, dialog.getSchematicId(),
                generation, list, dialog, null);
        if (!enqueueLegacy(state, pending)) {
            dialog.onPlayerListFailed(tr("syncmaterial.gui.team.error.project_busy"));
            return;
        }
        sendLegacy(state, new PlayerListRequestC2SPacket(dialog.getSchematicId()), pending);
    }

    /** 右栏开关：单条命令。 */
    public static String toggleSelfClaim(GuiMaterialList list) {
        return submitGroup(list, null, TeamAction.TOGGLE_SELF_CLAIM, List.of(), List.of());
    }

    /** 右栏 ×：从最近 TeamState 解析被移除者身份，失败时才回退纯名字。 */
    public static String removeDeputy(GuiMaterialList list, String deputyName) {
        PlayerIdentity identity = resolveIdentity(list == null ? null : list.getSchematicId(), deputyName);
        if (identity == null) {
            return tr("syncmaterial.gui.team.error.invalid_player");
        }
        return submitGroup(list, null, TeamAction.REMOVE_DEPUTY, List.of(identity), List.of());
    }

    /**
     * 提交一个操作组。ASSIGN 把所有目标放进同一条命令；其余逐目标顺序发送，
     * 全部回包到齐后才结束。返回 null 表示已受理，否则是本地拒绝原因。
     */
    public static String submitGroup(GuiMaterialList list, GuiPlayerSelectDialog dialog,
                                     TeamAction action, List<PlayerIdentity> targets,
                                     List<Integer> materialIds) {
        if (action == null) {
            return tr("syncmaterial.gui.team.error.unknown_action");
        }
        List<PlayerIdentity> safeTargets = targets == null ? List.of() : List.copyOf(targets);
        List<Integer> safeMaterials = materialIds == null ? List.of() : List.copyOf(materialIds);
        GuiMaterialList owner = list != null ? list : dialog == null ? null : dialog.getMaterialList();
        String projectId = owner == null ? null : owner.getSchematicId();
        SessionState state = currentState();
        String contextError = checkContext(state, projectId, owner);
        if (contextError != null) {
            return contextError;
        }
        String shapeError = validateShape(action, safeTargets, safeMaterials);
        if (shapeError != null) {
            return shapeError;
        }

        boolean singleRequest = action == TeamAction.ASSIGN
                || action == TeamAction.TOGGLE_SELF_CLAIM;
        boolean scoped = isScopedManagementSupported();
        MaterialSelection.Snapshot selectionSnapshot = action == TeamAction.ASSIGN
                ? owner.captureBatchSelection(safeMaterials) : MaterialSelection.Snapshot.empty();
        OperationGroup group = new OperationGroup(projectId, ClientSessionManager.connectionToken(),
                owner, dialog, action, safeMaterials, safeTargets, singleRequest, scoped,
                selectionSnapshot);

        if (scoped) {
            if (state.PENDING.size() + 1 > TeamLimits.IN_FLIGHT) {
                return tr("syncmaterial.gui.team.error.rate_limited");
            }
            sendNextScoped(state, group);
            return null;
        }

        if (!enqueueLegacyProject(state, projectId)) {
            return tr("syncmaterial.gui.team.error.project_busy");
        }
        LegacyKind kind = legacyKindFor(action);
        if (kind != null && hasLegacyPending(state, kind)) {
            return tr("syncmaterial.gui.team.error.legacy_busy");
        }
        sendNextLegacy(state, group);
        return null;
    }

    /**
     * 协议 4 与旧协议请求共同的 200 客户端 tick 等待窗口；到期只标未确认，
     * 不伪造服务端失败。文案复用既有未确认翻译键。
     */
    static final int REQUEST_LIFETIME_TICKS = 200;

    private static String unconfirmedCopy() {
        return fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.save.unconfirmed");
    }

    private static LegacyKind legacyKindFor(TeamAction action) {
        return switch (action) {
            case ASSIGN -> LegacyKind.ASSIGN;
            case KICK -> LegacyKind.KICK;
            case TRANSFER, ADD_DEPUTY, REMOVE_DEPUTY, TOGGLE_SELF_CLAIM -> LegacyKind.OWNER_ACTION;
            default -> null;
        };
    }

    private static String checkContext(SessionState state, String projectId, GuiMaterialList list) {
        if (state == null || !ClientSessionManager.isConnected()) {
            return tr("syncmaterial.gui.team.error.not_connected");
        }
        if (projectId == null || projectId.isBlank()) {
            return tr("syncmaterial.gui.team.error.invalid_project");
        }
        if (list == null) {
            return tr("syncmaterial.gui.team.error.materials_unavailable");
        }
        String activeProject = activeProject(state);
        if (activeProject != null && !activeProject.equals(projectId)) {
            return tr("syncmaterial.gui.team.error.project_switched");
        }
        if (state.activeGui == null) {
            state.activeProject = projectId;
            bindActiveGui(state, list);
        } else if (state.activeGui != list) {
            // 真实场景中重新打开界面会先经过 SyncMaterialClient；测试或调试路径
            // 直接构造界面时，只有该界面确实是当前屏幕才接管，避免旧界面劫持。
            if (!isCurrentScreen(list)) {
                return tr("syncmaterial.gui.team.error.screen_closed");
            }
            invalidateForScreen(state, state.activeGui);
            state.activeProject = projectId;
            bindActiveGui(state, list);
        }
        return null;
    }

    private static boolean isCurrentScreen(GuiMaterialList list) {
        Minecraft mc = Minecraft.getInstance();
        return mc != null && ClientScreenAccess.currentScreen(mc) == list;
    }

    private static String validateShape(TeamAction action, List<PlayerIdentity> targets,
                                        List<Integer> materialIds) {
        for (PlayerIdentity target : targets) {
            if (target == null || target.name().isBlank()) {
                return tr("syncmaterial.gui.team.error.invalid_player");
            }
        }
        if (targets.size() > TeamLimits.TARGETS) {
            return tr("syncmaterial.gui.team.error.too_many_players");
        }
        switch (action) {
            case TRANSFER -> {
                if (targets.size() != 1 || !materialIds.isEmpty()) {
                    return tr("syncmaterial.gui.team.error.transfer_invalid");
                }
            }
            case ADD_DEPUTY, REMOVE_DEPUTY -> {
                if (targets.isEmpty() || !materialIds.isEmpty()) {
                    return tr("syncmaterial.gui.team.error.owner_action_invalid");
                }
            }
            case TOGGLE_SELF_CLAIM -> {
                if (!targets.isEmpty() || !materialIds.isEmpty()) {
                    return tr("syncmaterial.gui.team.error.toggle_invalid");
                }
            }
            case ASSIGN -> {
                if (targets.isEmpty() || materialIds.isEmpty()) {
                    return tr("syncmaterial.gui.team.error.assign_invalid");
                }
            }
            case KICK -> {
                if (targets.isEmpty() || materialIds.isEmpty()) {
                    return tr("syncmaterial.gui.team.error.kick_invalid");
                }
            }
            case PLAYERS, TEAM_STATE -> {
                return tr("syncmaterial.gui.team.error.direct_unsupported");
            }
        }
        if (materialIds.size() > TeamLimits.MATERIALS
                || (action == TeamAction.ASSIGN
                        && (long) materialIds.size() * targets.size() > TeamLimits.ASSIGNMENTS)) {
            return tr("syncmaterial.gui.team.error.scale_limit");
        }
        return null;
    }

    private static void sendNextScoped(SessionState state, OperationGroup group) {
        if (group.finished || group.awaiting) {
            return;
        }
        if (!isCapturedScreenValid(state, group.list, group.dialog)) {
            // 弹窗/列表已离开屏幕：不再向服务端发送后续目标，也不再回调关闭界面
            group.finished = true;
            return;
        }
        PlayerIdentity target = group.singleRequest ? null : group.remaining.peek();
        if (!group.singleRequest && target == null) {
            finishGroup(group);
            return;
        }
        if (state.PENDING.size() + 1 > TeamLimits.IN_FLIGHT) {
            group.failures++;
            group.failureMessage = tr("syncmaterial.gui.team.error.rate_limited");
            finishGroup(group);
            return;
        }
        long requestId = allocateRequestId();
        if (requestId < 0) {
            group.failures++;
            group.failureMessage = tr("syncmaterial.gui.team.error.request_ids_exhausted");
            finishGroup(group);
            return;
        }
        TeamCommand command;
        try {
            command = commandFor(group, requestId, target);
        } catch (RuntimeException invalid) {
            group.failures++;
            group.failureMessage = tr("syncmaterial.gui.team.error.invalid_arguments");
            finishGroup(group);
            return;
        }
        state.PENDING.put(requestId, new PendingRequest(requestId, group.projectId, group.action,
                group.generation, group.list, group.dialog, group));
        group.awaiting = true;
        try {
            state.transport.accept(new TeamCommandC2SPacket(command));
        } catch (RuntimeException sendFailure) {
            state.PENDING.remove(requestId);
            group.awaiting = false;
            group.failures++;
            group.failureMessage = tr("syncmaterial.gui.team.error.send_failed");
            finishGroup(group);
        }
    }

    private static TeamCommand commandFor(OperationGroup group, long requestId, PlayerIdentity target) {
        long revision = catalogRevision(group.list);
        return switch (group.action) {
            case ASSIGN -> new TeamCommand(group.projectId, requestId, group.action, revision,
                    group.materialIds, group.allTargets);
            case KICK -> new TeamCommand(group.projectId, requestId, group.action, revision,
                    group.materialIds, List.of(target));
            case TRANSFER, ADD_DEPUTY, REMOVE_DEPUTY ->
                    new TeamCommand(group.projectId, requestId, group.action, revision,
                            List.of(), List.of(target));
            case TOGGLE_SELF_CLAIM ->
                    new TeamCommand(group.projectId, requestId, group.action, revision,
                            List.of(), List.of());
            default -> throw new IllegalArgumentException("Unsupported UI team action");
        };
    }

    private static long catalogRevision(GuiMaterialList list) {
        if (list == null || list.getMaterialList() == null) {
            return -1;
        }
        long revision = ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS)
                ? list.getMaterialList().getManagementCatalogRevision()
                : list.getMaterialList().getCatalogRevision();
        return revision < -1 ? -1 : revision;
    }

    private static long allocateRequestId() {
        long requestId = NEXT_REQUEST_ID.get();
        if (requestId <= 0 || requestId >= Long.MAX_VALUE - 1) {
            // 编号用尽即失败关闭，绝不回绕复用旧 id
            return -1;
        }
        NEXT_REQUEST_ID.incrementAndGet();
        return requestId;
    }

    /** Protocol-5 uses the same monotonic request owner without creating a second counter. */
    public static long allocateProjectViewRequestId() {
        return allocateRequestId();
    }

    // ========== 协议 4 回包 ==========

    /** 协议 4 回包入口：request0 是项目状态推送，其余按 requestId 关联原始请求。 */
    public static void onTeamResponse(TeamResponse response) {
        onTeamResponse(ClientSessionManager.connectionToken(), response);
    }

    /**
     * 会话 dispatcher 入口：接收器已按原 handler 复核会话，这里直接使用传入的
     * session 与其固定 token，不再读全局 connection token。
     */
    public static void onTeamResponse(ClientConnectionSession session, TeamResponse response) {
        if (session == null || !session.isOpen() || response == null) {
            return;
        }
        applyTeamResponse(session.teamManagement(), session.token(), response);
    }

    /**
     * 带连接代次的兼容入口：生产接收器已改走会话 dispatcher；保留给既有测试。
     */
    public static void onTeamResponse(long connectionToken, TeamResponse response) {
        if (connectionToken != ClientSessionManager.connectionToken() || response == null) {
            return;
        }
        SessionState state = currentState();
        if (state == null) {
            return;
        }
        applyTeamResponse(state, connectionToken, response);
    }

    private static void applyTeamResponse(SessionState state, long connectionToken,
                                          TeamResponse response) {
        if (!isScopedManagementSupported()) {
            SyncMaterial.LOGGER.debug("忽略服务端不支持的团队回包: project={}", response.projectId());
            return;
        }
        if (response.requestId() == 0) {
            if (!response.success() || response.action() != TeamAction.TEAM_STATE) {
                return;
            }
            if (!ClientSessionManager.isConnected()) return;
            // Preview subscriptions cache their own team state; only the active GUI is applied.
            applyTeamState(state, response.projectId(), response.team(), response.sequence());
            return;
        }

        PendingRequest pending = state.PENDING.get(response.requestId());
        if (pending == null) {
            SyncMaterial.LOGGER.debug("忽略无对应请求的团队回包: requestId={}, project={}",
                    response.requestId(), response.projectId());
            return;
        }
        if (pending.generation != connectionToken || !ClientSessionManager.isConnected()
                || !pending.projectId.equals(response.projectId())
                || pending.action != response.action() || !isActiveProject(state, pending.projectId)
                || !isCapturedScreenValid(state, pending.list, pending.dialog)) {
            // 伪造/错配包不消费原请求，也不把失败写进无关界面；真正的回包仍可到达。
            SyncMaterial.LOGGER.debug("忽略错配的团队回包: requestId={}, project={}, action={}",
                    response.requestId(), response.projectId(), response.action());
            return;
        }
        state.PENDING.remove(response.requestId());

        if (pending.isPlayersRequest()) {
            if (response.success()) {
                pending.dialog.onPlayerDirectoryResponse(response.players());
                if (response.message() != null && !response.message().isBlank()) {
                    // 目录被服务端上限截断时只给提示，不当作失败，也不禁用列表。
                    pending.dialog.onPlayerDirectoryHint(response.message());
                }
            } else {
                pending.dialog.onPlayerListFailed(response.message());
            }
            return;
        }

        OperationGroup group = pending.group;
        if (group == null || group.finished) {
            return;
        }
        group.awaiting = false;
        if (response.team() != null) {
            applyTeamState(state, pending.projectId, response.team(), response.sequence());
        }
        PlayerIdentity target = group.singleRequest ? null : group.remaining.peek();
        recordResult(group, target, response.success(), response.message(),
                response.processedCount(), response.changedCount(), true);
        if (!group.singleRequest) {
            group.remaining.poll();
        }
        advance(state, group);
    }

    // ========== 旧服务端回包（冻结包，无 requestId） ==========

    public static void onLegacyOwnerActionResponse(OwnerActionResponseS2CPacket payload) {
        onLegacyOwnerActionResponse(ClientSessionManager.connectionToken(), payload);
    }

    /** 会话 dispatcher 入口：原 session/固定 token 已由绑定校验，不再读全局 token。 */
    public static void onLegacyOwnerActionResponse(ClientConnectionSession session,
                                                   OwnerActionResponseS2CPacket payload) {
        if (session == null || !session.isOpen() || payload == null) {
            return;
        }
        applyLegacyOwnerActionResponse(session.teamManagement(), session.token(), payload);
    }

    /** 兼容入口：生产接收器已改走会话 dispatcher；保留给既有测试。 */
    public static void onLegacyOwnerActionResponse(long connectionToken,
                                                   OwnerActionResponseS2CPacket payload) {
        if (connectionToken != ClientSessionManager.connectionToken() || payload == null) {
            return;
        }
        SessionState state = currentState();
        if (state == null) {
            return;
        }
        applyLegacyOwnerActionResponse(state, connectionToken, payload);
    }

    private static void applyLegacyOwnerActionResponse(SessionState state, long connectionToken,
                                                       OwnerActionResponseS2CPacket payload) {
        if (isScopedManagementSupported()) {
            return;
        }
        LegacyPending pending = pollLegacy(state, LegacyKind.OWNER_ACTION);
        if (pending == null) {
            SyncMaterial.LOGGER.debug("忽略无对应请求的旧版负责人响应");
            return;
        }
        if (!isCurrentCapture(state, pending)) {
            return;
        }
        if (payload.success() && pending.list != null) {
            pending.list.applyLegacyOwnerState(payload.ownerName(), payload.deputyOwners(),
                    payload.allowSelfClaim());
        }
        completeLegacy(state, pending, payload.success(), payload.message());
    }

    public static void onLegacyBatchAssignResponse(BatchAssignResponseS2CPacket payload) {
        onLegacyBatchAssignResponse(ClientSessionManager.connectionToken(), payload);
    }

    /** 会话 dispatcher 入口。 */
    public static void onLegacyBatchAssignResponse(ClientConnectionSession session,
                                                   BatchAssignResponseS2CPacket payload) {
        if (session == null || !session.isOpen() || payload == null) {
            return;
        }
        applyLegacyBatchAssignResponse(session.teamManagement(), session.token(), payload);
    }

    /** 兼容入口：保留给既有测试。 */
    public static void onLegacyBatchAssignResponse(long connectionToken,
                                                   BatchAssignResponseS2CPacket payload) {
        if (connectionToken != ClientSessionManager.connectionToken() || payload == null) {
            return;
        }
        SessionState state = currentState();
        if (state == null) {
            return;
        }
        applyLegacyBatchAssignResponse(state, connectionToken, payload);
    }

    private static void applyLegacyBatchAssignResponse(SessionState state, long connectionToken,
                                                       BatchAssignResponseS2CPacket payload) {
        if (isScopedManagementSupported()) {
            return;
        }
        LegacyPending pending = pollLegacy(state, LegacyKind.ASSIGN);
        if (pending == null) {
            return;
        }
        if (!isCurrentCapture(state, pending)) {
            return;
        }
        completeLegacy(state, pending, payload.success(), payload.message());
    }

    public static void onLegacyKickResponse(KickFromMaterialResponseS2CPacket payload) {
        onLegacyKickResponse(ClientSessionManager.connectionToken(), payload);
    }

    /** 会话 dispatcher 入口。 */
    public static void onLegacyKickResponse(ClientConnectionSession session,
                                            KickFromMaterialResponseS2CPacket payload) {
        if (session == null || !session.isOpen() || payload == null) {
            return;
        }
        applyLegacyKickResponse(session.teamManagement(), session.token(), payload);
    }

    /** 兼容入口：保留给既有测试。 */
    public static void onLegacyKickResponse(long connectionToken,
                                            KickFromMaterialResponseS2CPacket payload) {
        if (connectionToken != ClientSessionManager.connectionToken() || payload == null) {
            return;
        }
        SessionState state = currentState();
        if (state == null) {
            return;
        }
        applyLegacyKickResponse(state, connectionToken, payload);
    }

    private static void applyLegacyKickResponse(SessionState state, long connectionToken,
                                                KickFromMaterialResponseS2CPacket payload) {
        if (isScopedManagementSupported()) {
            return;
        }
        LegacyPending pending = pollLegacy(state, LegacyKind.KICK);
        if (pending == null) {
            return;
        }
        if (!isCurrentCapture(state, pending)) {
            return;
        }
        completeLegacy(state, pending, payload.success(), payload.message());
    }

    public static void onLegacyPlayerListResponse(List<PlayerInfo> players) {
        onLegacyPlayerListResponse(ClientSessionManager.connectionToken(), players);
    }

    /** 会话 dispatcher 入口。 */
    public static void onLegacyPlayerListResponse(ClientConnectionSession session,
                                                  List<PlayerInfo> players) {
        if (session == null || !session.isOpen()) {
            return;
        }
        applyLegacyPlayerListResponse(session.teamManagement(), players);
    }

    /** 兼容入口：保留给既有测试。 */
    public static void onLegacyPlayerListResponse(long connectionToken, List<PlayerInfo> players) {
        if (connectionToken != ClientSessionManager.connectionToken()) {
            return;
        }
        SessionState state = currentState();
        if (state == null) {
            return;
        }
        applyLegacyPlayerListResponse(state, players);
    }

    private static void applyLegacyPlayerListResponse(SessionState state,
                                                      List<PlayerInfo> players) {
        if (isScopedManagementSupported()) {
            return;
        }
        LegacyPending pending = pollLegacy(state, LegacyKind.PLAYERS);
        if (pending == null) {
            return;
        }
        if (!isCurrentCapture(state, pending)) {
            return;
        }
        pending.dialog.onPlayerListResponse(players == null ? List.of() : players);
    }

    private static LegacyPending pollLegacy(SessionState state, LegacyKind kind) {
        Deque<LegacyPending> queue = state.LEGACY_QUEUES.get(kind);
        return queue == null ? null : queue.pollFirst();
    }

    private static boolean enqueueLegacy(SessionState state, LegacyPending pending) {
        if (!enqueueLegacyProject(state, pending.projectId)) {
            return false;
        }
        state.LEGACY_QUEUES.computeIfAbsent(pending.kind, key -> new ArrayDeque<>()).addLast(pending);
        return true;
    }

    /** 旧协议同一时刻只允许一个项目有未完成请求。 */
    private static boolean enqueueLegacyProject(SessionState state, String projectId) {
        for (Deque<LegacyPending> queue : state.LEGACY_QUEUES.values()) {
            for (LegacyPending pending : queue) {
                if (!pending.projectId.equals(projectId)) {
                    return false;
                }
            }
        }
        String activeProject = activeProject(state);
        return activeProject == null || activeProject.equals(projectId);
    }

    private static boolean hasLegacyPending(SessionState state, LegacyKind kind) {
        Deque<LegacyPending> queue = state.LEGACY_QUEUES.get(kind);
        return queue != null && !queue.isEmpty();
    }

    /**
     * 回包必须仍属于原始捕获界面：材料列表仍是当前活动列表，且当前屏幕要么是
     * 捕获的列表，要么是捕获的弹窗。构造期请求在弹窗尚未显示时以父列表为当前屏幕，
     * 显示后则必须仍是该弹窗；被别的同项目界面替换后不再接受任何回包。
     */
    private static boolean isCapturedScreenValid(SessionState state, GuiMaterialList list,
                                                 GuiPlayerSelectDialog dialog) {
        if (state == null || list == null || list != state.activeGui) {
            return false;
        }
        Screen current = state.screenProvider == null ? null : state.screenProvider.get();
        if (dialog != null && current == dialog) {
            return true;
        }
        return current == list;
    }

    private static boolean isCurrentCapture(SessionState state, LegacyPending pending) {
        return ClientSessionManager.isConnected()
                && pending.generation == ClientSessionManager.connectionToken()
                && isActiveProject(state, pending.projectId)
                && (pending.list == null || pending.list.getSchematicId() == null
                        || pending.list.getSchematicId().equals(pending.projectId))
                && isCapturedScreenValid(state, pending.list, pending.dialog);
    }

    private static void completeLegacy(SessionState state, LegacyPending pending,
                                       boolean success, String message) {
        OperationGroup group = pending.group;
        if (group == null || group.finished) {
            return;
        }
        group.awaiting = false;
        PlayerIdentity target = group.singleRequest ? null : group.remaining.peek();
        recordResult(group, target, success, message, 0, 0, false);
        Deque<PlayerIdentity> remaining = group.remaining;
        if (!group.singleRequest && !remaining.isEmpty()) {
            remaining.poll();
        }
        advance(state, group);
    }

    private static void sendNextLegacy(SessionState state, OperationGroup group) {
        if (group.finished || group.awaiting) {
            return;
        }
        if (!isCapturedScreenValid(state, group.list, group.dialog)) {
            group.finished = true;
            return;
        }
        PlayerIdentity target = group.singleRequest ? null : group.remaining.peek();
        if (!group.singleRequest && target == null) {
            finishGroup(group);
            return;
        }

        LegacyKind kind;
        CustomPacketPayload packet;
        try {
            switch (group.action) {
                case ASSIGN -> {
                    kind = LegacyKind.ASSIGN;
                    packet = new BatchAssignC2SPacket(group.projectId, group.materialIds,
                            names(group.allTargets));
                }
                case KICK -> {
                    kind = LegacyKind.KICK;
                    packet = new KickFromMaterialC2SPacket(group.projectId, group.materialIds,
                            target.name());
                }
                case TRANSFER, ADD_DEPUTY, REMOVE_DEPUTY -> {
                    kind = LegacyKind.OWNER_ACTION;
                    packet = new OwnerActionC2SPacket(group.projectId, group.action.name(),
                            target.name());
                }
                case TOGGLE_SELF_CLAIM -> {
                    kind = LegacyKind.OWNER_ACTION;
                    packet = new OwnerActionC2SPacket(group.projectId, "TOGGLE_SELF_CLAIM", "");
                }
                default -> throw new IllegalArgumentException("Unsupported legacy team action");
            }
        } catch (RuntimeException invalid) {
            group.failures++;
            group.failureMessage = tr("syncmaterial.gui.team.error.invalid_arguments");
            finishGroup(group);
            return;
        }

        LegacyPending pending = new LegacyPending(kind, group.projectId, group.generation,
                group.list, group.dialog, group);
        if (!enqueueLegacy(state, pending)) {
            group.failures++;
            group.failureMessage = tr("syncmaterial.gui.team.error.project_busy");
            finishGroup(group);
            return;
        }
        group.awaiting = true;
        sendLegacy(state, packet, pending);
    }

    private static void sendLegacy(SessionState state, CustomPacketPayload packet,
                                   LegacyPending pending) {
        try {
            state.transport.accept(packet);
        } catch (RuntimeException sendFailure) {
            Deque<LegacyPending> queue = state.LEGACY_QUEUES.get(pending.kind);
            if (queue != null) {
                queue.removeFirstOccurrence(pending);
            }
            OperationGroup group = pending.group;
            if (group != null) {
                group.awaiting = false;
                group.failures++;
                group.failureMessage = tr("syncmaterial.gui.team.error.send_failed");
                finishGroup(group);
            }
        }
    }

    private static List<String> names(List<PlayerIdentity> identities) {
        List<String> names = new ArrayList<>(identities.size());
        for (PlayerIdentity identity : identities) {
            names.add(identity.name());
        }
        return names;
    }

    // ========== 操作组 ==========

    /**
     * 记录一次回包对应的目标、服务端文案与实际变化量。
     * 协议 4 同时带回 processed/changed；旧协议没有数量字段，保持 countsKnown=false。
     */
    private static void recordResult(OperationGroup group, PlayerIdentity target, boolean success,
                                     String message, int processedCount, int changedCount,
                                     boolean countsKnown) {
        List<PlayerIdentity> affected = target != null
                ? List.of(target)
                : group.action == TeamAction.ASSIGN ? group.allTargets : List.of();
        if (success) {
            group.anySuccess = true;
            for (PlayerIdentity identity : affected) {
                if (!group.succeededTargets.contains(identity)) {
                    group.succeededTargets.add(identity);
                }
            }
            if (message != null && !message.isBlank()) {
                group.successMessages.add(message);
            }
        } else {
            group.failures++;
            for (PlayerIdentity identity : affected) {
                if (!group.failedTargets.contains(identity)) {
                    group.failedTargets.add(identity);
                }
            }
            if (message != null && !message.isBlank()) {
                group.failureMessages.add(message);
                if (group.failureMessage.isEmpty()) {
                    group.failureMessage = message;
                }
            }
        }
        if (countsKnown) {
            group.countsKnown = true;
            group.processedTotal += processedCount;
            group.changedTotal += changedCount;
        }
    }

    private static void advance(SessionState state, OperationGroup group) {
        if (group.finished) {
            return;
        }
        if (!group.remaining.isEmpty()) {
            if (group.scoped) {
                sendNextScoped(state, group);
            } else {
                sendNextLegacy(state, group);
            }
        } else {
            finishGroup(group);
        }
    }

    private static void finishGroup(OperationGroup group) {
        if (group.finished) {
            return;
        }
        group.finished = true;
        boolean allSucceeded = group.failures == 0 && group.anySuccess;
        if (group.dialog != null) {
            if (allSucceeded) {
                applyListSuccess(group);
                group.dialog.onGroupSucceeded(group.action);
                // 弹窗已经回到父界面，再展示成功/已提交警告，避免消息随弹窗一起销毁。
                showFeedback(group, true, successFeedback(group));
            } else if (group.anySuccess) {
                applyListSuccess(group);
                String summary = partialFeedback(group, null,
                        "syncmaterial.gui.team.result.failed", null);
                clearSucceededDialogSelections(group);
                group.dialog.onGroupFailed(summary);
            } else {
                group.dialog.onGroupFailed(group.failureMessage.isEmpty()
                        ? tr("syncmaterial.gui.team.result.incomplete") : group.failureMessage);
            }
            return;
        }
        if (group.anySuccess) {
            applyListSuccess(group);
        }
        if (allSucceeded) {
            showFeedback(group, true, successFeedback(group));
        } else if (group.anySuccess) {
            showFeedback(group, false, partialFeedback(group, null,
                    "syncmaterial.gui.team.result.failed", null));
        } else {
            showFeedback(group, false, group.failureMessage.isEmpty()
                    ? tr("syncmaterial.gui.result.failed") : group.failureMessage);
        }
    }

    /** 成功/部分成功都展示服务端反馈；空列表时退回全局提示，保证信息不丢失。 */
    private static void showFeedback(OperationGroup group, boolean success, String message) {
        if (message == null || message.isBlank()) {
            return;
        }
        try {
            if (group.list != null) {
                group.list.onTeamFeedback(success, message);
            } else {
                InfoUtils.showGuiOrActionBarMessage(
                        success ? MessageType.SUCCESS : MessageType.ERROR, message);
            }
        } catch (RuntimeException feedbackFailure) {
            // 结果已经落地，反馈载体异常不能中断组收尾或回包处理；仅记录诊断并继续。
            SyncMaterial.LOGGER.debug("团队操作结果反馈展示失败", feedbackFailure);
        }
    }

    /**
     * 汇总成功反馈并利用 changedCount 呈现实际变化：
     * 批量分配/踢出始终补充实际变更数；角色操作只在无变更或处理数与变更数不一致时补充。
     */
    private static String successFeedback(OperationGroup group) {
        String base = joinDistinct(group.successMessages);
        if (base.isEmpty()) {
            base = tr("syncmaterial.gui.team.result.success");
        }
        List<String> details = new ArrayList<>();
        if (!group.succeededTargets.isEmpty()
                && !containsAllNames(base, group.succeededTargets)) {
            details.add(tr("syncmaterial.gui.team.result.succeeded_targets",
                    targetNames(group.succeededTargets)));
        }
        String actual = actualChangeText(group, false);
        if (!actual.isEmpty()) {
            details.add(actual);
        }
        return details.isEmpty() ? base
                : tr("syncmaterial.gui.team.result.base_with_details", base,
                        String.join(tr("syncmaterial.gui.team.result.details_separator"), details));
    }

    /**
     * 部分成功摘要：保留服务端成功文案、明确成功目标、失败/未确认目标与原因，并展示实际变更。
     * 成功目标由题面记录后单独清理勾选，失败目标留在弹窗中便于重试。
     */
    private static String partialFeedback(OperationGroup group, PlayerIdentity pendingTarget,
                                          String failureLabelKey, String pendingReason) {
        List<String> parts = new ArrayList<>();
        if (!group.succeededTargets.isEmpty()) {
            String successText = joinDistinct(group.successMessages);
            String names = targetNames(group.succeededTargets);
            parts.add(successText.isEmpty()
                    ? tr("syncmaterial.gui.team.result.succeeded_targets", names)
                    : tr("syncmaterial.gui.team.result.succeeded_with_reason", names, successText));
        }
        List<PlayerIdentity> failed = new ArrayList<>(group.failedTargets);
        if (pendingTarget != null && !failed.contains(pendingTarget)) {
            failed.add(pendingTarget);
        }
        String reasons = pendingReason != null && !pendingReason.isBlank()
                ? pendingReason : joinDistinct(group.failureMessages);
        if (reasons.isEmpty() && pendingReason == null) {
            reasons = group.failureMessage;
        }
        String failureLabel = tr(failureLabelKey);
        String failedNames = failed.isEmpty() ? null : targetNames(failed);
        String failure;
        if (failedNames != null && !reasons.isEmpty()) {
            failure = tr("syncmaterial.gui.team.result.label_with_targets_and_reason",
                    failureLabel, failedNames, reasons);
        } else if (failedNames != null) {
            failure = tr("syncmaterial.gui.team.result.label_with_targets", failureLabel, failedNames);
        } else if (!reasons.isEmpty()) {
            failure = tr("syncmaterial.gui.team.result.label_with_reason", failureLabel, reasons);
        } else {
            failure = failureLabel;
        }
        parts.add(failure);
        String actual = actualChangeText(group, true);
        if (!actual.isEmpty()) {
            parts.add(actual);
        }
        return tr("syncmaterial.gui.team.result.partial_success",
                String.join(tr("syncmaterial.gui.team.result.details_separator"), parts));
    }

    private static String actualChangeText(OperationGroup group, boolean force) {
        if (!group.countsKnown || group.action == TeamAction.TOGGLE_SELF_CLAIM) {
            return "";
        }
        boolean show = force || group.action.usesMaterials() || group.changedTotal == 0
                || group.processedTotal != group.changedTotal;
        if (!show) {
            return "";
        }
        return group.changedTotal == 0
                ? tr("syncmaterial.gui.team.result.actual_unchanged")
                : tr("syncmaterial.gui.team.result.actual_changed", group.changedTotal);
    }

    /**
     * 部分成功后取消已生效目标的勾选；失败目标保持选中，等待用户重试。
     * 复用弹窗现有的身份勾选入口（与点击对应行等价），不修改弹窗类本身。
     */
    private static void clearSucceededDialogSelections(OperationGroup group) {
        if (group.dialog == null || group.succeededTargets.isEmpty()
                || group.action == TeamAction.TRANSFER
                || group.action == TeamAction.ASSIGN
                || group.action == TeamAction.TOGGLE_SELF_CLAIM) {
            return;
        }
        List<PlayerIdentity> selected = group.dialog.getSelectedIdentities();
        if (selected == null || selected.isEmpty()) {
            return;
        }
        for (PlayerIdentity target : group.succeededTargets) {
            if (selected.contains(target)) {
                group.dialog.selectPlayer(target);
            }
        }
    }

    private static boolean containsAllNames(String text, List<PlayerIdentity> identities) {
        if (identities.isEmpty()) {
            return true;
        }
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (PlayerIdentity identity : identities) {
            if (!text.contains(identity.name())) {
                return false;
            }
        }
        return true;
    }

    private static String joinDistinct(List<String> messages) {
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String message : messages) {
            if (message != null && !message.isBlank()) {
                unique.add(message);
            }
        }
        return String.join(tr("syncmaterial.gui.team.result.details_separator"), unique);
    }

    private static String targetNames(List<PlayerIdentity> identities) {
        return String.join(tr("syncmaterial.gui.team.result.names_separator"), names(identities));
    }

    private static void applyListSuccess(OperationGroup group) {
        GuiMaterialList list = group.list;
        if (list == null) {
            return;
        }
        if (group.action == TeamAction.ASSIGN) {
            list.applyBatchAssignResult(true, group.selectionSnapshot);
        } else if (group.action == TeamAction.KICK) {
            list.applyKickResult(true);
        }
    }

    // ========== 角色状态 ==========

    private static boolean isActiveProject(SessionState state, String projectId) {
        return projectId != null && projectId.equals(activeProject(state));
    }

    /** The coordinator owns project data; TeamManagement owns only captured screen requests. */
    private static String activeProject(SessionState state) {
        var coordinator = ClientSessionManager.current()
                .map(net.syncmaterial.syncmaterial.client.session.ClientConnectionSession::projectCoordinator)
                .orElse(null);
        return coordinator != null && coordinator.materialList() != null
                ? coordinator.materialList().getSchematicId()
                : state == null ? null : state.activeProject;
    }

    private static SyncMaterialList activeMaterialList(SessionState state) {
        var coordinator = ClientSessionManager.current()
                .map(net.syncmaterial.syncmaterial.client.session.ClientConnectionSession::projectCoordinator)
                .orElse(null);
        if (coordinator != null && coordinator.materialList() != null) {
            return coordinator.materialList();
        }
        return state == null || state.activeGui == null ? null : state.activeGui.getMaterialList();
    }

    /**
     * 只接受严格更新的投递序号，避免旧的项目状态覆盖新状态。传入的 team 必须属于
     * 同一项目；request0 推送与操作回包中的权威状态走同一条路径。
     */
    private static void applyTeamState(SessionState state, String projectId,
                                       TeamState team, long sequence) {
        if (team == null || !projectId.equals(team.projectId())) {
            return;
        }
        Long knownSequence = state.TEAM_SEQUENCES.get(projectId);
        if (knownSequence != null && sequence <= knownSequence) {
            return;
        }
        state.TEAM_SEQUENCES.put(projectId, sequence);
        state.TEAM_STATES.put(projectId, team);
        if (!isActiveProject(state, projectId)) {
            return;
        }
        applyListPermissions(state, projectId, team);
        GuiMaterialList gui = state.activeGui;
        if (gui != null && projectId.equals(gui.getSchematicId())) {
            gui.applyTeamState(team, localIdentity(state));
        }
    }

    private static void applyListPermissions(SessionState state, String projectId, TeamState team) {
        SyncMaterialList list = activeMaterialList(state);
        if (list == null || !projectId.equals(list.getSchematicId())) {
            return;
        }
        PlayerIdentity local = localIdentity(state);
        if (local != null) {
            list.setIsOwner(team.isOwner(local));
        }
        list.setAllowSelfClaim(team.allowSelfClaim());
    }

    private static PlayerIdentity localIdentity(SessionState state) {
        Supplier<PlayerIdentity> provider = state == null ? null : state.identityProvider;
        return provider == null ? null : provider.get();
    }

    private static PlayerIdentity minecraftIdentity() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) {
            return null;
        }
        return new PlayerIdentity(mc.player.getUUID(), mc.player.getName().getString());
    }

    private static Screen minecraftScreen() {
        return ClientScreenAccess.currentScreen(Minecraft.getInstance());
    }

    /** Actual connection identity used by protocol-5 assemblers; never an equals/hash token. */
    public static Object connectionIdentity() {
        return ClientSessionManager.connectionIdentity();
    }

    /** 接收器在 mc.execute 排队前捕获，避免旧连接的回包落到重连后的同项目界面。 */
    public static long connectionToken() {
        return ClientSessionManager.connectionToken();
    }

    /** 当前是否仍有已连接会话；团队状态与请求只在连接期间有效。 */
    public static boolean isConnected() {
        return ClientSessionManager.isConnected();
    }

    // ========== 失效处理 ==========

    private static void invalidateAllRequests(SessionState state) {
        state.PENDING.clear();
        state.LEGACY_QUEUES.clear();
    }

    private static void invalidateDirectRequests(SessionState state, GuiMaterialList gui) {
        state.PENDING.values().removeIf(pending -> pending.list == gui && pending.dialog == null);
        for (Deque<LegacyPending> queue : state.LEGACY_QUEUES.values()) {
            queue.removeIf(pending -> pending.list == gui && pending.dialog == null);
        }
    }

    private static void invalidateProject(SessionState state, String projectId) {
        state.PENDING.values().removeIf(pending -> projectId.equals(pending.projectId));
        for (Deque<LegacyPending> queue : state.LEGACY_QUEUES.values()) {
            queue.removeIf(pending -> projectId.equals(pending.projectId));
        }
    }

    private static void invalidateForScreen(SessionState state, GuiMaterialList gui) {
        state.PENDING.values().removeIf(pending -> pending.list == gui
                || (pending.dialog != null && pending.dialog.getMaterialList() == gui));
        for (Deque<LegacyPending> queue : state.LEGACY_QUEUES.values()) {
            queue.removeIf(pending -> pending.list == gui
                    || (pending.dialog != null && pending.dialog.getMaterialList() == gui));
        }
    }

    // ========== 测试入口 ==========

    static void setTransportForTesting(Consumer<CustomPacketPayload> transportOverride) {
        testTransport = transportOverride;
        SessionState state = currentState();
        if (state != null) {
            state.transport = transportOverride == null ? DEFAULT_TRANSPORT : transportOverride;
        }
    }

    static void setIdentityProviderForTesting(Supplier<PlayerIdentity> provider) {
        testIdentityProvider = provider;
        SessionState state = currentState();
        if (state != null) {
            state.identityProvider = provider == null
                    ? TeamManagementClient::minecraftIdentity : provider;
        }
    }

    static void setScreenProviderForTesting(Supplier<Screen> provider) {
        testScreenProvider = provider;
        SessionState state = currentState();
        if (state != null) {
            state.screenProvider = provider == null
                    ? TeamManagementClient::minecraftScreen : provider;
        }
    }

    static void resetForTesting() {
        ClientSessionManager.resetForTesting();
        NEXT_REQUEST_ID.set(1);
        testTransport = null;
        testIdentityProvider = null;
        testScreenProvider = null;
    }

    static int pendingCountForTesting() {
        SessionState state = currentState();
        return state == null ? 0 : state.PENDING.size();
    }

    static long generationForTesting() {
        return ClientSessionManager.connectionToken();
    }

    static List<Long> pendingRequestIdsForTesting() {
        SessionState state = currentState();
        return state == null ? new ArrayList<>() : new ArrayList<>(state.PENDING.keySet());
    }

    static boolean isConnectedForTesting() {
        return ClientSessionManager.isConnected();
    }

    static long latestSequenceForTesting(String projectId) {
        SessionState state = currentState();
        Long sequence = state == null ? null : state.TEAM_SEQUENCES.get(projectId);
        return sequence == null ? -1 : sequence;
    }
}
