package net.syncmaterial.syncmaterial.gametest.foundation;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.gui.GuiStagingAreaEditorNormal;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.network.StagingAreaConfigC2SPacket;
import net.syncmaterial.syncmaterial.selection.AreaSelection;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationUiMigrationSupport.*;

/**
 * 备货区区域快照的 Foundation 生产链路迁移。
 *
 * <p>旧入口用旧库 manager 直写 + 旧广播验证全量替换、隐藏开关、无关项目隔离与断线清理。
 * Foundation 场景改为真实协议 5 区域动作（ADD／UPDATE／DELETE）经生产适配器写入并发布，
 * 断言客户端权威投影整体替换：保留真实 area ID 与新坐标、删除已删区域、丢弃旧名称；
 * 无关项目删除不得清空当前项目投影；同项目刷新与跨项目切换均不得重置用户隐藏开关；
 * 断线后权威投影必须清空。</p>
 */
public final class FoundationStagingAreaSnapshotClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        FoundationStoreFixture.Project project = null;
        try (var server = context.worldBuilder().createServer(serverProperties())) {
            try {
                StagingAreaRenderer.State.ProjectAreasSnapshot[] disconnectedView =
                        new StagingAreaRenderer.State.ProjectAreasSnapshot[1];
                try (var connection = server.connect()) {
                    Objects.requireNonNull(connection, "区域快照场景客户端连接未建立");
                    context.waitFor(client -> ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS));
                    String projectLabel = "snapshot-" + UUID.randomUUID();
                    project = FoundationStoreFixture.seedProject(context, server, projectLabel, Blocks.STONE, 1);
                    final FoundationStoreFixture.Project fixtureProject = project;
                    String unrelated = "foundation-snapshot-unrelated-" + UUID.randomUUID();
                    String world = server.computeOnServer(instance -> {
                        var player = instance.getPlayerList().getPlayers().getFirst();
                        var runtime = ServerRuntimeRegistry.get(instance);
                        runtime.store().ingest(new SchematicMetadata(unrelated, "Snapshot unrelated",
                                        Path.of("snapshot-unrelated.litematic"), "snapshot-unrelated",
                                        new PlayerIdentity(player.getUUID(), player.getName().getString())),
                                List.of(new MaterialCount("minecraft:stone", 1)),
                                runtime.interpretationId()).join();
                        return McCompat.dimensionId(player.level());
                    });
                    open(context, () -> new GuiStagingAreaEditorNormal(new AreaSelection(), null,
                            fixtureProject.id()));

                    // 真实协议 5 ADD：三条初始区域走生产适配器落库并发布。
                    sendAreaAction(context, fixtureProject.id(), 0, "ADD", Optional.of(new AreaData(
                            "Old name", 4, 64, 4, 5, 65, 5, world)));
                    sendAreaAction(context, fixtureProject.id(), 0, "ADD", Optional.of(new AreaData(
                            "Deleted", 8, 64, 8, 9, 65, 9, world)));
                    sendAreaAction(context, fixtureProject.id(), 0, "ADD", Optional.of(new AreaData(
                            "Unchanged", 12, 64, 12, 13, 65, 13, world)));
                    await(context, "首次配置发布后客户端投影名称不完整",
                            () -> areaNames(context, fixtureProject.id())
                                    .equals(Set.of("Old name", "Deleted", "Unchanged")));
                    int oldId = areaIdNamed(context, fixtureProject.id(), "Old name");
                    int deletedId = areaIdNamed(context, fixtureProject.id(), "Deleted");
                    int unchangedId = areaIdNamed(context, fixtureProject.id(), "Unchanged");

                    context.runOnClient(client -> {
                        StagingAreaRenderer.getInstance().setRenderEnabled(fixtureProject.id(), false);
                        StagingAreaRenderer.getInstance().setRenderEnabled(unrelated, false);
                    });
                    if (context.computeOnClient(client -> StagingAreaRenderer.getInstance()
                            .isRenderEnabled(fixtureProject.id()))) {
                        throw new AssertionError("测试前置：隐藏线框开关未关闭");
                    }

                    switchEditorProject(context, unrelated);
                    switchEditorProject(context, fixtureProject.id());
                    await(context, "切回原项目后权威区域未恢复",
                            () -> areaNames(context, fixtureProject.id())
                                    .equals(Set.of("Old name", "Deleted", "Unchanged")));
                    if (context.computeOnClient(client -> StagingAreaRenderer.getInstance()
                            .isRenderEnabled(fixtureProject.id()))) {
                        throw new AssertionError("切换项目再切回重置了原项目的线框隐藏开关");
                    }
                    if (context.computeOnClient(client -> StagingAreaRenderer.getInstance()
                            .isRenderEnabled(unrelated))) {
                        throw new AssertionError("切换项目再切回删除了其他项目的线框隐藏开关");
                    }

                    // 无关项目删除（真实生产删除）不得清空当前项目投影。
                    server.computeOnServer(instance -> {
                        ServerRuntimeRegistry.get(instance).removeProject(unrelated).join();
                        return null;
                    });
                    context.waitTicks(10);
                    if (!areaNames(context, fixtureProject.id())
                            .equals(Set.of("Old name", "Deleted", "Unchanged"))) {
                        throw new AssertionError("无关项目删除清除了当前项目的权威投影: "
                                + areaNames(context, fixtureProject.id()));
                    }

                    // 真实协议 5 UPDATE／DELETE：改名、删除、更新未改名条目，一次配置刷新整体收敛。
                    sendAreaAction(context, fixtureProject.id(), oldId, "UPDATE", Optional.of(new AreaData(
                            "Renamed", 20, 64, 20, 21, 65, 21, world)));
                    sendAreaAction(context, fixtureProject.id(), deletedId, "DELETE", Optional.empty());
                    sendAreaAction(context, fixtureProject.id(), unchangedId, "UPDATE", Optional.of(new AreaData(
                            "Unchanged", 24, 64, 24, 25, 65, 25, world)));
                    await(context, "全量替换后投影未收敛到 Renamed|Unchanged",
                            () -> areaNames(context, fixtureProject.id())
                                    .equals(Set.of("Renamed", "Unchanged")),
                            () -> "areas=" + areaNames(context, fixtureProject.id()));
                    StagingAreaRenderer.State.ProjectAreasSnapshot snapshot =
                            renderingAreas(context, fixtureProject.id());
                    if (snapshot == null || snapshot.areas().stream().noneMatch(area ->
                            area.areaId() == oldId && "Renamed".equals(area.name())
                                    && area.bounds().x1() == 20 && area.bounds().z1() == 20)) {
                        throw new AssertionError("全量替换没有保留真实 area ID 与新坐标: " + snapshot);
                    }
                    if (snapshot.areas().stream().anyMatch(area ->
                            "Old name".equals(area.name()) || "Deleted".equals(area.name()))) {
                        throw new AssertionError("全量替换仍残留旧名称或已删除区域: " + snapshot);
                    }
                    if (snapshot.areas().stream().noneMatch(area ->
                            area.areaId() == unchangedId && area.bounds().x1() == 24)) {
                        throw new AssertionError("全量替换丢失未改名区域的真实坐标: " + snapshot);
                    }
                    if (context.computeOnClient(client -> StagingAreaRenderer.getInstance()
                            .isRenderEnabled(fixtureProject.id()))) {
                        throw new AssertionError("刷新权威快照重置了用户的线框隐藏开关");
                    }
                    disconnectedView[0] = snapshot;
                }
                context.waitTicks(20);
                if (disconnectedView[0] == null || renderingAreas(context, project.id()) != null) {
                    throw new AssertionError("断线后权威项目线框未清空");
                }
            } finally {
                context.runOnClient(client -> {
                    StagingAreaRenderer.getInstance().clearAllSelections();
                    ClientScreenAccess.showScreen(client, null);
                });
                if (project != null) {
                    FoundationStoreFixture.cleanup(server, project, null);
                }
            }
        }
    }

    private record AreaData(String name, int x1, int y1, int z1, int x2, int y2, int z2, String world) {
        StagingAreaConfigC2SPacket.AreaData packet() {
            return new StagingAreaConfigC2SPacket.AreaData(name, x1, y1, z1, x2, y2, z2,
                    Optional.of(world));
        }
    }

    private static void sendAreaAction(ClientGameTestContext context, String projectId, int areaId,
            String action, Optional<AreaData> data) {
        context.runOnClient(client -> {
            Optional<StagingAreaConfigC2SPacket.AreaData> packetData = data.map(AreaData::packet);
            long request = ProjectViewClient.current().orElseThrow()
                    .areaConfig(ProjectViewScope.project(projectId), areaId, action, packetData);
            if (request <= 0) {
                throw new AssertionError("协议 5 区域动作未发送: " + action);
            }
        });
    }

    private static void switchEditorProject(ClientGameTestContext context, String projectId) {
        context.runOnClient(client -> ProjectViewClient.current().orElseThrow().openEditor(projectId));
        await(context, "编辑器项目切换未被接受: " + projectId,
                () -> context.computeOnClient(client -> ProjectViewClient.current().orElseThrow()
                        .projectStore().filter(store -> store.valid() && store.scope().isProject()
                                && projectId.equals(store.scope().projectId())).isPresent()));
    }

    private static int areaIdNamed(ClientGameTestContext context, String projectId, String name) {
        StagingAreaRenderer.State.ProjectAreasSnapshot snapshot = renderingAreas(context, projectId);
        if (snapshot == null) throw new AssertionError("客户端尚无权威区域投影");
        return snapshot.areas().stream().filter(area -> name.equals(area.name()))
                .map(StagingAreaRenderer.State.ProjectArea::areaId).findFirst()
                .orElseThrow(() -> new AssertionError("客户端投影缺少区域: " + name));
    }

    private static Set<String> areaNames(ClientGameTestContext context, String projectId) {
        StagingAreaRenderer.State.ProjectAreasSnapshot snapshot = renderingAreas(context, projectId);
        if (snapshot == null) return Set.of();
        return snapshot.areas().stream().map(StagingAreaRenderer.State.ProjectArea::name)
                .collect(Collectors.toSet());
    }
}
