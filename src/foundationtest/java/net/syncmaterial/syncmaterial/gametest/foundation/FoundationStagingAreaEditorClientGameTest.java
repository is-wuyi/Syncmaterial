package net.syncmaterial.syncmaterial.gametest.foundation;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

import fi.dy.masa.malilib.util.StringUtils;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.gui.GuiStagingAreaEditorNormal;
import net.syncmaterial.syncmaterial.client.gui.GuiStagingAreaEditorSubRegion;
import net.syncmaterial.syncmaterial.client.gui.StagingAreaEntry;
import net.syncmaterial.syncmaterial.compat.McCompat;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaDefinition;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.selection.AreaSelection;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationUiMigrationSupport.*;
import static org.lwjgl.glfw.GLFW.GLFW_KEY_ENTER;

/**
 * 备货区编辑器输入／自动保存／返回与 EditFence 的 Foundation 生产场景迁移。
 *
 * <p>保留旧入口的两条断言：真实区域主键同步到编辑器（重命名／更新不会把行号当 id）、
 * 连续多帧后按钮数量稳定；并补齐坐标文本输入后的自动保存、子编辑器返回列表刷新，
 * 以及“延迟坐标意图 + 直接编辑器跨项目切换”的 EditFence：旧视图失效后意图必须丢弃，
 * 既不得写回旧项目，也不得落到新项目。</p>
 */
public final class FoundationStagingAreaEditorClientGameTest implements FabricClientGameTest {
    private static final String EDITOR_AREA = "EditorArea";
    private static final String SIBLING_AREA = "OtherArea";
    private static final String CONFIGURE = "syncmaterial.gui.button.configure";

    @Override
    public void runTest(ClientGameTestContext context) {
        FoundationStoreFixture.Project project = null;
        String fenceProject = null;
        try (var server = context.worldBuilder().createServer(serverProperties());
             var connection = server.connect()) {
            Objects.requireNonNull(connection, "编辑器场景客户端连接未建立");
            context.waitFor(client -> ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS));
            try {
                project = FoundationStoreFixture.seedProject(context, server,
                        "editor-" + UUID.randomUUID(), Blocks.STONE, 64);
                final FoundationStoreFixture.Project fixtureProject = project;
                String world = server.computeOnServer(instance -> {
                    var player = instance.getPlayerList().getPlayers().getFirst();
                    var level = player.level();
                    BlockPos base = player.blockPosition();
                    var storage = ServerRuntimeRegistry.get(instance).store();
                    var area = storage.addArea(fixtureProject.id(), AreaKind.STAGING_AREA,
                            new AreaSpec(EDITOR_AREA, McCompat.dimensionId(level),
                                    new AreaBounds(base.getX(), base.getY(), base.getZ(),
                                            base.getX() + 1, base.getY() + 1, base.getZ() + 1))).join();
                    var sibling = storage.addArea(fixtureProject.id(), AreaKind.STAGING_AREA,
                            new AreaSpec(SIBLING_AREA, McCompat.dimensionId(level),
                                    new AreaBounds(base.getX() + 3, base.getY(), base.getZ() + 3,
                                            base.getX() + 4, base.getY() + 1, base.getZ() + 4))).join();
                    if (area.id() <= 0 || sibling.id() <= 0) {
                        throw new AssertionError("真实区域夹具创建失败");
                    }
                    var runtime = ServerRuntimeRegistry.get(instance);
                    runtime.areas().refreshConfiguration();
                    runtime.requestBroadcast(fixtureProject.id());
                    return McCompat.dimensionId(level);
                });
                int editorAreaId = stagingNamed(server, fixtureProject.id(), EDITOR_AREA).orElseThrow().id();
                int siblingAreaId = stagingNamed(server, fixtureProject.id(), SIBLING_AREA).orElseThrow().id();
                AreaBounds initial = stagingNamed(server, fixtureProject.id(), EDITOR_AREA).orElseThrow().bounds();

                GuiStagingAreaEditorNormal editor = open(context, () ->
                        new GuiStagingAreaEditorNormal(new AreaSelection(), null, fixtureProject.id()));
                await(context, "编辑器未从服务端同步真实备货区主键（重命名会发错 id）",
                        () -> context.computeOnClient(client ->
                                Objects.equals(editorAreaId, editor.getAreaServerId(EDITOR_AREA))
                                        && Objects.equals(siblingAreaId, editor.getAreaServerId(SIBLING_AREA))),
                        () -> "server=" + projectAreas(server, AreaKind.STAGING_AREA, fixtureProject.id())
                                + ", client=" + clientAreas(context, "LIST"));

                // 旧断言 2：连续多帧后按钮数量必须稳定。
                int before = context.computeOnClient(client -> buttonCount(editor));
                context.waitTicks(40);
                int after = context.computeOnClient(client -> buttonCount(editor));
                if (after != before) {
                    throw new AssertionError("编辑器渲染多帧后按钮数量从 " + before + " 变为 " + after
                            + "，drawContents 仍在每帧创建按钮");
                }

                // 输入与自动保存：真实文本输入触发去抖 UPDATE，服务端与列表都收到新坐标。
                Supplier<Object> list = () -> fieldValue(editor, "stagingListWidget");
                clickRow(context, editor, list,
                        entry -> entry instanceof StagingAreaEntry area && EDITOR_AREA.equals(area.name()),
                        StringUtils.translate(CONFIGURE));
                context.waitForScreen(GuiStagingAreaEditorSubRegion.class);
                GuiStagingAreaEditorSubRegion sub = screen(context, GuiStagingAreaEditorSubRegion.class);
                AreaBounds edited = new AreaBounds(2, initial.y1(), initial.z1(),
                        initial.x2(), initial.y2(), initial.z2());
                replaceText(context, sub, () -> textField(sub, 1), "2");
                await(context, "坐标输入后自动保存未落到 Foundation 服务端",
                        () -> stagingNamed(server, fixtureProject.id(), EDITOR_AREA)
                                .filter(area -> edited.equals(area.bounds())).isPresent(),
                        () -> "server=" + projectAreas(server, AreaKind.STAGING_AREA, fixtureProject.id()));
                await(context, "自动保存后客户端 LIST 未刷新新坐标",
                        () -> clientAreas(context, "LIST").map(areas -> areas.stream().anyMatch(area ->
                                area.id() == editorAreaId && edited.equals(area.bounds()))).orElse(false));

                // 返回路径：子编辑器返回列表后必须显示服务端已保存的新坐标。
                clickButton(context, sub, "gui.back");
                context.waitForScreen(GuiStagingAreaEditorNormal.class);
                await(context, "返回备货区列表后未显示新坐标",
                        () -> context.computeOnClient(client -> rows(fieldValue(editor, "stagingListWidget")).stream()
                                .anyMatch(cell -> cell.getEntry() instanceof StagingAreaEntry area
                                        && EDITOR_AREA.equals(area.name()) && area.x1() == 2)));

                // EditFence：坐标去抖未发送前直接切换编辑器到另一项目，旧意图必须丢弃。
                fenceProject = "foundation-editor-fence-" + UUID.randomUUID();
                final String fenceProjectId = fenceProject;
                server.computeOnServer(instance -> {
                    var runtime = ServerRuntimeRegistry.get(instance);
                    var player = instance.getPlayerList().getPlayers().getFirst();
                    runtime.store().ingest(new SchematicMetadata(fenceProjectId, "Editor Fence B",
                                    Path.of("editor-fence-b.litematic"), "editor-fence-b",
                                    new PlayerIdentity(player.getUUID(), player.getName().getString())),
                            List.of(new MaterialCount("minecraft:stone", 1)),
                            runtime.interpretationId()).join();
                    return null;
                });
                clickRow(context, editor, list,
                        entry -> entry instanceof StagingAreaEntry area && EDITOR_AREA.equals(area.name()),
                        StringUtils.translate(CONFIGURE));
                context.waitForScreen(GuiStagingAreaEditorSubRegion.class);
                GuiStagingAreaEditorSubRegion fenced = screen(context, GuiStagingAreaEditorSubRegion.class);
                replaceText(context, fenced, () -> textField(fenced, 1), "5");
                // 不等去抖窗口（10 tick）立即发起直接编辑器跨项目切换。
                context.runOnClient(client -> ProjectViewClient.current().orElseThrow().openEditor(fenceProjectId));
                await(context, "跨项目切换后视图未落到新项目",
                        () -> context.computeOnClient(client -> ProjectViewClient.current()
                                .map(view -> {
                                    var token = view.viewToken(ProjectViewScope.project(fenceProjectId));
                                    return token != null && view.isAcceptedView(token);
                                }).orElse(false)));
                context.waitTicks(40);
                if (!edited.equals(stagingNamed(server, fixtureProject.id(), EDITOR_AREA)
                        .orElseThrow().bounds())) {
                    throw new AssertionError("EditFence 失效：切换项目后旧视图的延迟坐标意图写回了旧项目: "
                            + projectAreas(server, AreaKind.STAGING_AREA, fixtureProject.id()));
                }
                if (!projectAreas(server, AreaKind.STAGING_AREA, fenceProjectId).isEmpty()) {
                    throw new AssertionError("EditFence 失效：旧项目延迟坐标意图落到了新项目: "
                            + projectAreas(server, AreaKind.STAGING_AREA, fenceProjectId));
                }
            } finally {
                context.runOnClient(client -> {
                    ClientScreenAccess.showScreen(client, null);
                });
                if (fenceProject != null) {
                    final String removeId = fenceProject;
                    server.computeOnServer(instance -> {
                        var runtime = ServerRuntimeRegistry.get(instance);
                        if (runtime != null && runtime.isOpen()) {
                            runtime.removeProject(removeId).join();
                        }
                        return null;
                    });
                }
                if (project != null) {
                    FoundationStoreFixture.cleanup(server, project, null);
                }
            }
        }
    }
}
