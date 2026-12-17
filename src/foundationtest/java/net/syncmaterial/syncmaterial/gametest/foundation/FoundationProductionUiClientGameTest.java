package net.syncmaterial.syncmaterial.gametest.foundation;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.MaterialRowStatus;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.core.AreaBounds;
import net.syncmaterial.syncmaterial.core.AreaInventoryWarning;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.AreaSpec;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.core.TeamAction;
import net.syncmaterial.syncmaterial.core.TeamCommand;
import net.syncmaterial.syncmaterial.core.TeamOutcome;
import net.syncmaterial.syncmaterial.gametest.common.ProductionUiScenario;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/**
 * Foundation production UI coverage: a thin backend-sensitive frame check plus the full
 * 12-material/8-language/960x540-sidebar/320x240 production sweep. Both use real store data,
 * protocol-5 delivery and the same production geometry/input measurements; the historical
 * legacy runner remains in {@link ProductionUiScenario} and is not deleted or weakened.
 */
public final class FoundationProductionUiClientGameTest implements FabricClientGameTest {
    private static final Path SCREENSHOT_DIR = Path.of("screenshots", "foundation-production-ui");
    private static final int MATERIAL_COUNT = 2;
    private static final String STONE = "minecraft:stone";
    private static final String DIRT = "minecraft:dirt";

    @Override
    public void runTest(ClientGameTestContext context) {
        String projectId = "foundation-production-ui-" + UUID.randomUUID();
        String originalLanguage = context.computeOnClient(client -> client.options.languageCode);
        ProductionUiScenario scenario = new ProductionUiScenario();
        try (var server = context.worldBuilder().createServer(); var connection = server.connect()) {
            Objects.requireNonNull(connection, "Foundation UI 客户端连接未建立");
            try {
                await(context, () -> ClientProtocolState.isUsable()
                        && ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS),
                        "协议5握手未完成");

                // Run the full production sweep first on the fresh isolated server so its
                // 12-material fixture owns the same database auto-increment ids (1..12) that
                // the historical 12-material assertions use. The thin three-frame check below
                // then keeps its own store ids and screenshots unchanged.
                ProductionUiScenario full = new ProductionUiScenario();
                full.runFoundationFull(context, server);
                full.assertNoDefects("Foundation full UI");

                ProductionUiScenario.selectLanguageAndReload(context, "zh_cn");
                Fixture fixture = seedProject(server, projectId);
                GuiMaterialList gui = openRealProject(context, projectId, fixture);

                // 1) Real owner + known empty area authority, Chinese, normal management layout.
                ProductionUiScenario.resize(context, 720, 450, 2);
                await(context, () -> context.computeOnClient(client ->
                                ClientScreenAccess.currentScreen(client) == gui
                                        && gui.isOwner() && gui.isMainOwner()
                                        && gui.getMaterialList().hasProjectProgress()
                                        && gui.getMaterialList().isPreparationKnown()
                                        && gui.getMaterialList().getCatalogRevision() >= 0
                                        && hasFixtureMaterials(gui, fixture)),
                        "真实 Foundation owner 材料/区域快照未就绪");
                scenario.verifyRows(context, "foundation-owner-zh_cn", 720, 450, MATERIAL_COUNT);
                scenario.verifyColumns(context, "foundation-owner-zh_cn", 720, 450);
                scenario.verifyRole(context, "foundation-owner-zh_cn", true, true, true);
                scenario.verifyScreenControlGeometry(context, "foundation-zh_cn", 720, 450);
                scenario.capture(context, SCREENSHOT_DIR, "foundation-owner-zh_cn-720x450", 720, 450, 2);

                // 2) An unloaded Nether area produces a store-derived UNKNOWN warning. No
                // synthetic ProjectProgressSnapshot or receiver invocation is involved.
                int unknownArea = addUnknownArea(server, projectId);
                await(context, () -> context.computeOnClient(client ->
                                ClientScreenAccess.currentScreen(client) == gui && unknownVisible(gui, unknownArea)),
                        "真实 Foundation UNKNOWN 区域快照未回流");
                ProductionUiScenario.selectLanguageAndReload(context, "de_de");
                ProductionUiScenario.resize(context, 640, 360, 3);
                verifyLongQuantitiesAndWarning(context, scenario, gui, fixture, unknownArea);
                scenario.verifyRows(context, "foundation-warning-de_de", 640, 360, MATERIAL_COUNT);
                scenario.verifyColumns(context, "foundation-warning-de_de", 640, 360);
                scenario.verifyScreenControlGeometry(context, "foundation-de_de", 640, 360);
                scenario.capture(context, SCREENSHOT_DIR, "foundation-warning-long-de_de-640x360",
                        640, 360, 3);

                // 3) Transfer through the real Foundation team service; the protocol-5 push
                // must relayout this same screen as a member without replacing its store data.
                PlayerIdentity newOwner = transferOwnership(server, projectId, fixture.owner());
                await(context, () -> context.computeOnClient(client ->
                                ClientScreenAccess.currentScreen(client) == gui
                                        && !gui.isOwner() && !gui.isMainOwner()
                                        && gui.getTeamState() != null && gui.getTeamState().isMainOwner(newOwner)
                                        && hasFixtureMaterials(gui, fixture) && unknownVisible(gui, unknownArea)),
                        "协议5团队推送未将原界面更新为 member");
                ProductionUiScenario.selectLanguageAndReload(context, "ru_ru");
                ProductionUiScenario.resize(context, 720, 450, 2);
                scenario.verifyRows(context, "foundation-member-ru_ru", 720, 450, MATERIAL_COUNT);
                scenario.verifyColumns(context, "foundation-member-ru_ru", 720, 450);
                scenario.verifyRole(context, "foundation-member-ru_ru", false, false, true);
                scenario.verifyScreenControlGeometry(context, "foundation-ru_ru", 720, 450);
                scenario.capture(context, SCREENSHOT_DIR, "foundation-member-ru_ru-720x450", 720, 450, 2);
                scenario.check(scenario.screenshotsCaptured() == 3, "foundation_screenshot_count",
                        "expected=3 actual=" + scenario.screenshotsCaptured());
            } finally {
                cleanup(server, projectId);
                context.runOnClient(client -> {
                    ClientScreenAccess.showScreen(client, null);
                    InventoryWatcher.clearContext();
                    ClientSessionManager.pickup().clear();
                });
            }
        } finally {
            ProductionUiScenario.selectLanguageAndReload(context, originalLanguage);
        }

        scenario.assertNoDefects("Foundation");
        SyncMaterial.LOGGER.info(
                "UI_FOUNDATION_TEST PASS screenshots={} languages=zh_cn,de_de,ru_ru "
                        + "evidence=owner/member,store-warning-unknown,long-quantities,protocol5-team-push",
                scenario.screenshotsCaptured());
    }

    private static Fixture seedProject(TestDedicatedServerContext server, String projectId) {
        return server.computeOnServer(instance -> {
            var runtime = ServerRuntimeRegistry.get(instance);
            if (runtime == null) {
                throw new AssertionError("Foundation UI 必须使用隔离的真实 runtime store");
            }
            var player = instance.getPlayerList().getPlayers().getFirst();
            PlayerIdentity owner = new PlayerIdentity(player.getUUID(), player.getName().getString());
            runtime.store().ingest(new SchematicMetadata(projectId, "Foundation 真实材料界面",
                            Path.of("foundation-production-ui.litematic"), "foundation-ui", owner),
                    List.of(new MaterialCount(STONE, Long.MAX_VALUE),
                            new MaterialCount(DIRT, Long.MAX_VALUE)), runtime.interpretationId()).join();
            var snapshot = runtime.store().findProject(projectId).join().orElseThrow();
            int stone = snapshot.materials().stream().filter(material -> material.itemId().equals(STONE))
                    .findFirst().orElseThrow().id();
            int dirt = snapshot.materials().stream().filter(material -> material.itemId().equals(DIRT))
                    .findFirst().orElseThrow().id();
            runtime.requestBroadcast(projectId);
            return new Fixture(owner, stone, dirt);
        });
    }

    private static GuiMaterialList openRealProject(ClientGameTestContext context, String projectId,
                                                    Fixture fixture) {
        // 资源重载后旧握手状态可能短暂降级；本场景验证协议5真实视图，不能把旧包容量
        // 拒绝误当成 UI 数据缺失，也不能用旧协议路径替代协议5覆盖。
        await(context, () -> ClientProtocolState.isUsable()
                        && ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS),
                "协议5握手未在真实项目打开前恢复");
        context.runOnClient(client -> {
            // 本场景要求活动项目的 owner 视图；requestMaterialList 在已有活动项目时只打开
            // 预览，必须使用生产的显式提升入口，不能依赖旧项目删除广播的到达时序。
            if (!SyncMaterialClient.promoteToCurrentProject(projectId)) {
                throw new AssertionError("真实协议5活动项目材料请求未建立");
            }
        });
        context.waitForScreen(GuiMaterialList.class);
        GuiMaterialList gui = ProductionUiScenario.currentGui(context);
        context.runOnClient(client -> ProjectViewClient.current().orElseThrow().openEditor(projectId));
        // OPEN already carries empty-area authority; rescanning an unconfigured project
        // only adds a temporary production message over the owner evidence frame.
        await(context, () -> context.computeOnClient(client -> hasFixtureMaterials(gui, fixture)),
                "数据库自增材料 ID 未通过协议5回流");
        return gui;
    }

    private static int addUnknownArea(TestDedicatedServerContext server, String projectId) {
        return server.computeOnServer(instance -> {
            var runtime = ServerRuntimeRegistry.get(instance);
            var area = runtime.store().addArea(projectId, AreaKind.STAGING_AREA,
                    new AreaSpec("未加载下界备货区", "minecraft:the_nether",
                            new AreaBounds(100000, 64, 100000, 100002, 66, 100002))).join();
            runtime.areas().refreshConfiguration();
            runtime.requestBroadcast(projectId);
            return area.id();
        });
    }

    private static PlayerIdentity transferOwnership(TestDedicatedServerContext server, String projectId,
                                                     PlayerIdentity owner) {
        return server.computeOnServer(instance -> {
            var runtime = ServerRuntimeRegistry.get(instance);
            PlayerIdentity newOwner = new PlayerIdentity(UUID.nameUUIDFromBytes(
                    (projectId + "-new-owner").getBytes(StandardCharsets.UTF_8)), "FoundationMemberOwner");
            runtime.store().reconcilePlayers(List.of(newOwner)).join();
            TeamOutcome outcome = runtime.teams().execute(new TeamCommand(projectId, 1, TeamAction.TRANSFER,
                    -1, List.of(), List.of(newOwner)), owner, () -> true).join();
            if (!outcome.success() || outcome.state() == null || !outcome.state().isMainOwner(newOwner)) {
                throw new AssertionError("真实 Foundation 团队转让失败: " + outcome);
            }
            return newOwner;
        });
    }

    private static void verifyLongQuantitiesAndWarning(ClientGameTestContext context,
                                                        ProductionUiScenario scenario,
                                                        GuiMaterialList gui, Fixture fixture, int areaId) {
        BigInteger expected = BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.TWO);
        context.computeOnClient(client -> {
            scenario.check(expected.equals(gui.getMaterialList().getExactCountTotal()),
                    "foundation_long_exact_total", "expected=" + expected
                            + " actual=" + gui.getMaterialList().getExactCountTotal());
            scenario.check(gui.getMaterialList().getMaterialsAll().stream().allMatch(entry ->
                            entry.getCountTotal() == Long.MAX_VALUE
                                    && MaterialRowStatus.of(entry.progressView(gui.getMaterialList()))
                                    == MaterialRowStatus.UNKNOWN),
                    "foundation_unknown_rows", "expected two Long.MAX UNKNOWN rows, actual="
                            + gui.getMaterialList().getMaterialsAll());
            scenario.check(unknownVisible(gui, areaId), "foundation_unknown_warning",
                    "authoritative area warning did not reach the production GUI");
            scenario.check(hasFixtureMaterials(gui, fixture), "foundation_real_material_ids",
                    "database ids changed during language/geometry checks");
            return null;
        });
        var geometry = ProductionUiScenario.metrics(context);
        scenario.check(geometry.horizontalOverflow() > 0,
                "foundation_long_overflow", "19-digit Foundation quantities need horizontal overflow");
        var header = geometry.rows().stream().filter(row -> row.id() < 0).findFirst().orElse(null);
        scenario.check(header != null && header.y() >= 48 + 18 + 4,
                "foundation_warning_header_geometry", "unknown banner must reserve an 18px line; header="
                        + header);
        scenario.check(header != null && geometry.rows().stream().filter(row -> row.id() > 0)
                        .allMatch(row -> row.y() >= header.y() + header.height()),
                "foundation_warning_row_geometry", "material rows must remain below the warning/header");
    }

    private static boolean unknownVisible(GuiMaterialList gui, int areaId) {
        return !gui.getMaterialList().isPreparationKnown()
                && gui.getMaterialList().getAreaFreshness().stream().anyMatch(warning ->
                        warning.areaId() == areaId && AreaKind.STAGING_AREA.wireName().equals(warning.areaType())
                                && AreaInventoryWarning.STATUS_UNKNOWN.equals(warning.status()))
                && gui.getFreshnessWarnings().stream().anyMatch(warning -> warning.areaId() == areaId
                        && AreaInventoryWarning.STATUS_UNKNOWN.equals(warning.status()));
    }

    private static boolean hasFixtureMaterials(GuiMaterialList gui, Fixture fixture) {
        return gui.getMaterialList().getMaterialsAll().size() == MATERIAL_COUNT
                && gui.getMaterialList().getMaterialsAll().stream().anyMatch(entry ->
                        entry.getDatabaseId() == fixture.stoneId() && entry.getCountTotal() == Long.MAX_VALUE)
                && gui.getMaterialList().getMaterialsAll().stream().anyMatch(entry ->
                        entry.getDatabaseId() == fixture.dirtId() && entry.getCountTotal() == Long.MAX_VALUE);
    }

    private static void cleanup(TestDedicatedServerContext server, String projectId) {
        server.computeOnServer(instance -> {
            var runtime = ServerRuntimeRegistry.get(instance);
            if (runtime != null && runtime.isOpen()) runtime.removeProject(projectId).join();
            return null;
        });
    }

    private static void await(ClientGameTestContext context, BooleanSupplier condition, String failure) {
        for (int elapsed = 0; elapsed <= 400; elapsed += 5) {
            if (condition.getAsBoolean()) return;
            if (elapsed == 400) break;
            context.waitTicks(5);
        }
        String state = context.computeOnClient(client -> {
            var current = ClientScreenAccess.currentScreen(client);
            if (!(current instanceof GuiMaterialList gui)) {
                return "currentScreen=" + (current == null ? "null" : current.getClass().getName())
                        + ", protocol5=" + ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS);
            }
            var model = gui.getMaterialList();
            return "project=" + model.getSchematicId()
                    + ", owner=" + gui.isOwner() + ", mainOwner=" + gui.isMainOwner()
                    + ", progress=" + model.hasProjectProgress()
                    + ", preparationKnown=" + model.isPreparationKnown()
                    + ", catalogRevision=" + model.getCatalogRevision()
                    + ", materials=" + model.getMaterialsAll().stream()
                    .map(entry -> entry.getDatabaseId() + ":" + entry.getCountTotal()).toList()
                    + ", protocol5=" + ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS);
        });
        throw new AssertionError(failure + "; " + state);
    }

    private record Fixture(PlayerIdentity owner, int stoneId, int dirtId) {}
}
