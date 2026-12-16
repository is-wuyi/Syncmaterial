package net.syncmaterial.syncmaterial.gametest.foundation;

import java.util.Objects;
import java.util.UUID;

import fi.dy.masa.malilib.gui.GuiTextInput;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.gui.GuiStagingAreaEditorNormal;
import net.syncmaterial.syncmaterial.client.gui.StagingAreaSelector;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaDefinition;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.gametest.common.StagingAreaDimensionScenario;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.selection.AreaSelection;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationUiMigrationSupport.*;
import static org.lwjgl.glfw.GLFW.GLFW_KEY_ENTER;
import static org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE;

/**
 * 备货区准星选区／返回路径／租约／服务端扫描的 Foundation 生产链路迁移。
 *
 * <p>名称输入、准星左右键设点、Enter 确认与 Esc 取消都走生产输入；返回界面断言覆盖
 * 选区期间临时打开背包后编辑器的精确返回路径与 AREA_CONFIG 租约，确认后由生产 ADD
 * 落库并触发真实区域扫描。取消不得写入，确认后的坐标／维度／库存必须与真实点击一致。</p>
 */
public final class FoundationStagingAreaSelectionClientGameTest implements FabricClientGameTest {
    private static final String STONE = "minecraft:stone";
    private static final String ADD_BUTTON = "syncmaterial.gui.button.add_staging_area";

    @Override
    public void runTest(ClientGameTestContext context) {
        FoundationStoreFixture.Project project = null;
        FoundationStoreFixture.Areas areas = null;
        try (var server = context.worldBuilder().createServer(serverProperties());
             var connection = server.connect()) {
            Objects.requireNonNull(connection, "准星选区场景客户端连接未建立");
            context.waitFor(client -> ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS));
            try {
                project = FoundationStoreFixture.seedProject(context, server,
                        "selection-" + UUID.randomUUID(), Blocks.STONE, 64);
                final FoundationStoreFixture.Project fixtureProject = project;
                GuiStagingAreaEditorNormal editor = open(context, () ->
                        new GuiStagingAreaEditorNormal(new AreaSelection(), null, fixtureProject.id()));
                await(context, "编辑器未收到真实项目 LIST",
                        () -> clientAreas(context, "LIST")
                                .map(java.util.List::isEmpty).orElse(false));
                await(context, "编辑器打开后服务端未保留 AREA_CONFIG 订阅",
                        () -> areaConfigInterest(server, fixtureProject.id()));

                // ===== 取消路径：名称提交 → 选区激活 → 打开背包 → Esc 取消不写库 =====
                startSelection(context, editor, "CancelArea");
                if (!context.computeOnClient(client -> StagingAreaSelector.getInstance().isActive())
                        || !areaConfigInterest(server, fixtureProject.id())) {
                    throw new AssertionError("名称提交后在编辑器的 AREA_CONFIG 租约下选区未激活");
                }
                context.runOnClient(client -> ClientScreenAccess.showScreen(client,
                        new net.minecraft.client.gui.screens.inventory.InventoryScreen(client.player)));
                context.waitForScreen(net.minecraft.client.gui.screens.inventory.InventoryScreen.class);
                context.waitTicks(2);
                if (!context.computeOnClient(client -> StagingAreaSelector.getInstance().isActive())
                        || !areaConfigInterest(server, fixtureProject.id())) {
                    throw new AssertionError("选区中临时打开背包后选区或编辑器租约被释放");
                }
                closeScreen(context);
                context.waitTicks(2);
                if (!context.computeOnClient(client -> StagingAreaSelector.getInstance().isActive()
                        || ClientScreenAccess.currentScreen(client) != null)) {
                    throw new AssertionError("关闭背包后选区返回路径不再有效");
                }
                context.getInput().pressKey(GLFW_KEY_ESCAPE);
                await(context, "取消选区后未返回编辑器",
                        () -> context.computeOnClient(client -> ClientScreenAccess.currentScreen(client) == editor
                                && !StagingAreaSelector.getInstance().isActive()));
                if (!projectAreas(server, AreaKind.STAGING_AREA, fixtureProject.id()).isEmpty()) {
                    throw new AssertionError("取消选区不应写入任何备货区: "
                            + projectAreas(server, AreaKind.STAGING_AREA, fixtureProject.id()));
                }

                // ===== 确认路径：真实左右键设点 → Enter → 生产 ADD → 返回编辑器 =====
                startSelection(context, editor, "SelectionArea");
                BlockPos first = StagingAreaDimensionScenario.setCornerByRealClick(context, server, true);
                BlockPos second = StagingAreaDimensionScenario.setCornerByRealClick(context, server, false);
                context.getInput().pressKey(GLFW_KEY_ENTER);
                await(context, "确认选区后未恢复编辑器",
                        () -> context.computeOnClient(client -> ClientScreenAccess.currentScreen(client) == editor));
                AreaBounds expected = bounds(first, second);
                await(context, "确认后服务端未按真实点击坐标落库",
                        () -> stagingNamed(server, fixtureProject.id(), "SelectionArea")
                                .filter(area -> expected.equals(area.bounds())
                                        && fixtureProject.id().equals(area.projectId()))
                                .isPresent(),
                        () -> "areas=" + projectAreas(server, AreaKind.STAGING_AREA, fixtureProject.id()));
                AreaDefinition area = stagingNamed(server, fixtureProject.id(), "SelectionArea").orElseThrow();
                await(context, "客户端权威投影未收到新区域",
                        () -> {
                            var snapshot = renderingAreas(context, fixtureProject.id());
                            return snapshot != null && snapshot.areas().stream()
                                    .anyMatch(value -> value.areaId() == area.id()
                                            && value.name().equals("SelectionArea")
                                            && expected.equals(value.bounds()));
                        });
                await(context, "客户端 LIST 未出现新区域",
                        () -> clientAreas(context, "LIST").map(list -> list.stream().anyMatch(value ->
                                value.id() == area.id() && value.name().equals("SelectionArea")))
                                .orElse(false));
                if (!areaConfigInterest(server, fixtureProject.id())) {
                    throw new AssertionError("确认选区并返回编辑器后 AREA_CONFIG 租约被提前释放");
                }

                // ===== 第三段：选区内真实箱子 → 生产扫描统计 =====
                BlockPos chestPos = new BlockPos(
                        (expected.x1() + expected.x2()) / 2,
                        expected.y1(),
                        (expected.z1() + expected.z2()) / 2);
                server.computeOnServer(instance -> {
                    var level = instance.getPlayerList().getPlayers().getFirst().level();
                    level.setBlockAndUpdate(chestPos, Blocks.CHEST.defaultBlockState());
                    if (!(level.getBlockEntity(chestPos) instanceof ChestBlockEntity chest)) {
                        throw new AssertionError("选区内箱子创建失败: " + chestPos);
                    }
                    chest.setItem(0, new ItemStack(Items.STONE, 32));
                    chest.setChanged();
                    ServerRuntimeRegistry.get(instance).areas().rescan(fixtureProject.id());
                    return null;
                });
                await(context, "选区内 32 石头未被真实区域扫描统计",
                        () -> server.computeOnServer(instance -> {
                            var view = ServerRuntimeRegistry.get(instance).store()
                                    .areaInventoryView(fixtureProject.id()).join();
                            return view.known() && view.staging().getOrDefault(STONE, 0L) == 32L;
                        }));

                // 关闭编辑器：走真实 Esc 关闭路径释放 AREA_CONFIG 租约，只剩后台 MATERIALS|TEAM。
                context.getInput().pressKey(GLFW_KEY_ESCAPE);
                context.waitFor(client -> ClientScreenAccess.currentScreen(client) == null);
                await(context, "关闭编辑器后服务端未释放 AREA_CONFIG",
                        () -> baseMask(server, fixtureProject.id()),
                        () -> "mask views=" + server.computeOnServer(instance ->
                                ServerRuntimeRegistry.get(instance).views()
                                        .views(fixtureProject.id(),
                                                net.syncmaterial.syncmaterial.core.InterestKind.MATERIALS)));
            } finally {
                context.runOnClient(client -> {
                    StagingAreaSelector.getInstance().reset();
                    ClientScreenAccess.showScreen(client, null);
                });
                if (project != null) {
                    FoundationStoreFixture.cleanup(server, project, areas);
                }
            }
        }
    }

    private static void startSelection(ClientGameTestContext context,
            GuiStagingAreaEditorNormal editor, String name) {
        clickButton(context, editor, ADD_BUTTON);
        context.waitForScreen(GuiTextInput.class);
        // MaLiLib 在弹窗打开后的 100ms 内刻意忽略首个字符。
        context.waitTicks(4);
        context.getInput().typeChars(name);
        context.getInput().pressKey(GLFW_KEY_ENTER);
        await(context, "名称提交后准星选区未激活",
                () -> context.computeOnClient(client -> StagingAreaSelector.getInstance().isActive()
                        && ClientScreenAccess.currentScreen(client) == null));
    }

    /** 生产 ADD 保留真实点击顺序：pos1 来自左键、pos2 来自右键，不重新排序角点。 */
    private static AreaBounds bounds(BlockPos first, BlockPos second) {
        return new AreaBounds(first.getX(), first.getY(), first.getZ(),
                second.getX(), second.getY(), second.getZ());
    }
}
