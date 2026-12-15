package net.syncmaterial.syncmaterial.gametest.common;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.syncmaterial.syncmaterial.client.ClientProjectViewStore;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.MaterialListEntry;
import net.syncmaterial.syncmaterial.client.gui.SyncMaterialList;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.core.ContainerObservation;
import net.syncmaterial.syncmaterial.core.ProjectProgressSnapshot;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.network.CollaborationStatusS2CPacket;
import net.syncmaterial.syncmaterial.network.WarehouseContainerResponseS2CPacket;

/**
 * 连接级、可注销的只读发布记录器。
 *
 * <p>取货与跨维度场景的正确性取决于“服务端实际发布了哪些状态”，而不是某个 tick 恰好能看到的
 * 瞬时联结。这里使用生产接收链路已有的 {@link ProjectViewClient#addStateObserver} 观察者在
 * 协调器完成状态落地之后逐次记录不可变快照（观察者在客户端线程、生产协调器之后回调），
 * 测试随后按事件顺序断言，不再用每 tick 轮询去抓“撤回高亮＋旧观测＋警告”这类可能被合法
 * 后续发布覆盖的联结。</p>
 *
 * <p>记录内容只读：store 的仓库快照/可用性、项目渲染容器快照、材料页最近观测与
 * preparation 闸门、进度发布序号、视图代次和取货开关。它不替换生产 receiver，也不注入
 * 任何状态，只把已真实发生的发布保存下来供断言与失败诊断。</p>
 */
public final class ClientProjectionRecorder implements AutoCloseable {
    /** 一次发布时项目渲染的仓库容器（位置与物品存在性；数量以 store 原始观测为准）。 */
    public record RenderedContainer(int x, int y, int z, List<String> itemIds) {
        public RenderedContainer {
            itemIds = List.copyOf(itemIds);
        }
    }

    /** store 保留的最近一次容器观测；unavailable 只撤销当前可用性，不清这里。 */
    public record RetainedContainer(String world, int x, int y, int z,
                                    Map<String, Long> counts, String warning) {
        public RetainedContainer {
            counts = Map.copyOf(counts);
            warning = warning == null ? "" : warning;
        }
    }

    /** 材料页每行当时的仓库观测值，用于识别“未知被展示成已知零”或最近观测被清空。 */
    public record MaterialWarehouseCount(int materialId, String itemId, long warehouseCount) {
    }

    /** 一次真实发布之后的不可变快照；index 严格递增，代表服务端发布在客户端的落地顺序。 */
    public record Event(int index, long viewId, long generation, long progressSequence,
                        boolean valid, boolean hasWarehouseSnapshot, boolean warehouseUnavailable,
                        String warehouseWorld, List<RetainedContainer> retainedWarehouse,
                        List<RenderedContainer> rendered, boolean preparationKnown,
                        List<MaterialWarehouseCount> materialWarehouseCounts,
                        List<CollaborationStatusS2CPacket.AreaFreshnessInfo> materialFreshness,
                        List<CollaborationStatusS2CPacket.AreaFreshnessInfo> guiFreshness,
                        boolean pickupActive) {
        public Event {
            warehouseWorld = warehouseWorld == null ? "" : warehouseWorld;
            retainedWarehouse = List.copyOf(retainedWarehouse);
            rendered = List.copyOf(rendered);
            materialWarehouseCounts = List.copyOf(materialWarehouseCounts);
            materialFreshness = List.copyOf(materialFreshness);
            guiFreshness = List.copyOf(guiFreshness);
        }

        public boolean renderedEmpty() {
            return rendered.isEmpty();
        }

        /** store 保留观测里某物品的总数；没有观测时为 0。 */
        public long retainedCount(String itemId) {
            long total = 0L;
            for (RetainedContainer container : retainedWarehouse) {
                total = Math.addExact(total, container.counts().getOrDefault(itemId, 0L));
            }
            return total;
        }

        /** 材料页最近一次观测到的某物品仓库数；材料目录里没有该物品时返回 -1。 */
        public long materialWarehouseCount(String itemId) {
            for (MaterialWarehouseCount count : materialWarehouseCounts) {
                if (count.itemId().equals(itemId)) return count.warehouseCount();
            }
            return -1L;
        }

        public boolean renderedContains(int x, int y, int z) {
            return rendered.stream().anyMatch(container ->
                    container.x() == x && container.y() == y && container.z() == z);
        }
    }

    private final ProjectViewClient view;
    private final String projectId;
    private final List<Event> events = new ArrayList<>();
    private final AutoCloseable registration;

    private ClientProjectionRecorder(ProjectViewClient view, String projectId) {
        this.view = Objects.requireNonNull(view, "view");
        this.projectId = Objects.requireNonNull(projectId, "projectId");
        this.registration = view.addStateObserver(this::record);
    }

    /** 安装记录器；必须在触发被测事件之前调用，注销由 close() 负责。 */
    public static ClientProjectionRecorder install(ProjectViewClient view, String projectId) {
        return new ClientProjectionRecorder(view, projectId);
    }

    private synchronized void record(ClientProjectViewStore store) {
        ProjectViewScope scope = store.scope();
        if (scope == null || !scope.isProject() || !projectId.equals(scope.projectId())) return;
        ProjectViewClient.ViewToken token = this.view.viewToken(scope);
        var session = ClientSessionManager.current().orElse(null);
        SyncMaterialList model = session == null ? null : session.projectCoordinator().materialList();

        List<RetainedContainer> retained = new ArrayList<>();
        for (ContainerObservation observation : store.warehouse()) {
            retained.add(new RetainedContainer(observation.key().world(), observation.key().x(),
                    observation.key().y(), observation.key().z(), observation.counts(),
                    observation.warning()));
        }

        List<RenderedContainer> rendered = new ArrayList<>();
        StagingAreaRenderer.State.WarehouseContainersSnapshot renderedSnapshot =
                StagingAreaRenderer.getInstance().getProjectWarehouseContainers(this.projectId);
        if (renderedSnapshot != null && renderedSnapshot.loaded()) {
            for (WarehouseContainerResponseS2CPacket.ContainerEntry container : renderedSnapshot.entries()) {
                rendered.add(new RenderedContainer(container.posX(), container.posY(), container.posZ(),
                        container.itemIds()));
            }
        }

        List<MaterialWarehouseCount> materialCounts = new ArrayList<>();
        boolean preparationKnown = false;
        List<CollaborationStatusS2CPacket.AreaFreshnessInfo> materialFreshness = List.of();
        if (model != null) {
            for (MaterialListEntry entry : model.getMaterialsAll()) {
                materialCounts.add(new MaterialWarehouseCount(entry.getDatabaseId(), entry.itemId(),
                        entry.getWarehouseCount()));
            }
            preparationKnown = model.isPreparationKnown();
            materialFreshness = List.copyOf(model.getAreaFreshness());
        }

        List<CollaborationStatusS2CPacket.AreaFreshnessInfo> guiFreshness = List.of();
        if (ClientScreenAccess.currentScreen(Minecraft.getInstance()) instanceof GuiMaterialList gui) {
            guiFreshness = List.copyOf(gui.getFreshnessWarnings());
        }

        long progressSequence = store.progress()
                .map(ProjectProgressSnapshot::publicationSequence).orElse(-1L);
        boolean pickupActive = session != null && session.pickup().isActive();
        this.events.add(new Event(this.events.size(),
                token == null ? -1L : token.viewId(), token == null ? -1L : token.generation(),
                progressSequence, store.valid(), store.hasWarehouseSnapshot(),
                store.warehouseUnavailable(), store.warehouseWorld(), retained, rendered,
                preparationKnown, materialCounts, materialFreshness, guiFreshness, pickupActive));
    }

    /** 已记录的事件数；配合 awaitAfter 表示“从这个位置之后的新发布”。 */
    public synchronized int size() {
        return this.events.size();
    }

    public synchronized List<Event> allEvents() {
        return List.copyOf(this.events);
    }

    public synchronized List<Event> eventsAfter(int firstIndex) {
        List<Event> copy = new ArrayList<>();
        for (Event event : this.events) {
            if (event.index() >= firstIndex) copy.add(event);
        }
        return copy;
    }

    public Event await(ClientGameTestContext context, Predicate<Event> predicate,
                       int maxTicks, String message) {
        return awaitAfter(context, 0, predicate, maxTicks, message);
    }

    /**
     * 等待 firstIndex 之后真实发布的第一个匹配事件；期间只推进客户端 tick，不读取瞬时状态。
     * 超时仍失败（fail-closed），并输出全部已记录事件用于定位。
     */
    public Event awaitAfter(ClientGameTestContext context, int firstIndex,
                            Predicate<Event> predicate, int maxTicks, String message) {
        for (int elapsed = 0; ; elapsed++) {
            synchronized (this) {
                for (Event event : this.events) {
                    if (event.index() >= firstIndex && predicate.test(event)) return event;
                }
            }
            if (elapsed >= maxTicks) break;
            context.waitTicks(1);
        }
        throw new AssertionError(message + "; " + diagnostic());
    }

    /** 已记录事件的紧凑诊断；失败断言时附带，避免只报一句超时。 */
    public synchronized String diagnostic() {
        StringBuilder builder = new StringBuilder("recorded events=").append(this.events.size());
        int first = Math.max(0, this.events.size() - 12);
        for (Event event : this.events.subList(first, this.events.size())) {
            builder.append(" [").append(event.index())
                    .append(" gen=").append(event.generation())
                    .append(" seq=").append(event.progressSequence())
                    .append(" valid=").append(event.valid())
                    .append(" snapshot=").append(event.hasWarehouseSnapshot())
                    .append(" unavailable=").append(event.warehouseUnavailable())
                    .append(" retained=").append(event.retainedWarehouse().size())
                    .append(" rendered=").append(event.rendered().size())
                    .append(" known=").append(event.preparationKnown())
                    .append(" warnings=").append(event.guiFreshness().size())
                    .append(" pickup=").append(event.pickupActive())
                    .append("]");
        }
        return builder.toString();
    }

    @Override
    public void close() {
        try {
            this.registration.close();
        } catch (Exception failure) {
            throw new AssertionError("无法注销客户端发布记录器", failure);
        }
    }
}
