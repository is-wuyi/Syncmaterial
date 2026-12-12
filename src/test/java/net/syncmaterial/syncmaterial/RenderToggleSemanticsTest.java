package net.syncmaterial.syncmaterial;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import fi.dy.masa.malilib.util.FileUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import net.minecraft.server.Bootstrap;
import net.minecraft.SharedConstants;
import net.syncmaterial.syncmaterial.client.config.Configs;
import net.syncmaterial.syncmaterial.client.gui.MaterialListBase;
import net.syncmaterial.syncmaterial.client.gui.MaterialListHudRenderer;

/**
 * HUD 与仓库线框的"总闸 / 分闸"语义测试。
 *
 * 约定：总闸（配置项 + 热键）只参与渲染判断，绝不写入分闸状态；
 * 关掉总闸后分闸保持原值，重新打开总闸时分闸原样恢复。
 */
class RenderToggleSemanticsTest {

    private static final String SERVER = "semantics-test-server";

    @TempDir
    Path configDirectory;
    private MockedStatic<FileUtils> configFiles;

    @BeforeAll
    static void setup() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        net.syncmaterial.syncmaterial.TestGameBootstrap.bindDataComponents();
    }

    @BeforeEach
    void isolateConfiguration() {
        this.configFiles = mockStatic(FileUtils.class, CALLS_REAL_METHODS);
        this.configFiles.when(FileUtils::getConfigDirectoryAsPath).thenReturn(this.configDirectory);
        Configs.Generic.HUD_ENABLED.setBooleanValue(true);
        Configs.Generic.WAREHOUSE_RENDER_ENABLED.setBooleanValue(true);
        Configs.clearHiddenWarehouses();
    }

    @AfterEach
    void tearDown() {
        Configs.Generic.HUD_ENABLED.setBooleanValue(true);
        Configs.Generic.WAREHOUSE_RENDER_ENABLED.setBooleanValue(true);
        Configs.clearHiddenWarehouses();
        this.configFiles.close();
    }

    private Path configFile() {
        return this.configDirectory.resolve(SyncMaterial.MOD_ID + ".json");
    }

    private static MaterialListHudRenderer hudRenderer() {
        return new MaterialListHudRenderer(mock(MaterialListBase.class));
    }

    // ========== HUD 分闸 ==========

    @Test
    void hud_subToggleDefaultsToOn() {
        assertTrue(hudRenderer().getShouldRender(),
            "HUD 分闸应有独立默认值 true，不派生于总闸");
    }

    @Test
    void hud_masterToggleOff_doesNotMutateSubToggle() {
        var renderer = hudRenderer();
        assertTrue(renderer.getShouldRender());

        Configs.Generic.HUD_ENABLED.setBooleanValue(false);

        assertTrue(renderer.getShouldRender(),
            "关闭总闸不得篡改分闸状态（分闸仍应为开）");
    }

    @Test
    void hud_subToggleOff_survivesMasterToggleCycle() {
        var renderer = hudRenderer();
        renderer.setShouldRender(false);

        // 总闸关 → 开，走完整一轮
        Configs.Generic.HUD_ENABLED.setBooleanValue(false);
        Configs.Generic.HUD_ENABLED.setBooleanValue(true);

        assertFalse(renderer.getShouldRender(),
            "手动关闭的分闸不应被总闸的开关循环重置为开");
    }

    @Test
    void hud_bothMustBeOnToRender() {
        var renderer = hudRenderer();

        // 分闸开 + 总闸开 → 渲染
        Configs.Generic.HUD_ENABLED.setBooleanValue(true);
        renderer.setShouldRender(true);
        assertTrue(Configs.Generic.HUD_ENABLED.getBooleanValue() && renderer.getShouldRender());

        // 总闸关 → 不渲染（分闸仍开）
        Configs.Generic.HUD_ENABLED.setBooleanValue(false);
        assertFalse(Configs.Generic.HUD_ENABLED.getBooleanValue() && renderer.getShouldRender());
        assertTrue(renderer.getShouldRender(), "分闸未被改动");

        // 总闸开 + 分闸关 → 不渲染
        Configs.Generic.HUD_ENABLED.setBooleanValue(true);
        renderer.setShouldRender(false);
        assertFalse(Configs.Generic.HUD_ENABLED.getBooleanValue() && renderer.getShouldRender());
    }

    @Test
    void hud_toggleFlipsOnlySubToggle() {
        var renderer = hudRenderer();
        boolean masterBefore = Configs.Generic.HUD_ENABLED.getBooleanValue();

        renderer.toggleShouldRender();

        assertFalse(renderer.getShouldRender());
        assertEquals(masterBefore, Configs.Generic.HUD_ENABLED.getBooleanValue(),
            "切换分闸不得反向影响总闸");
    }

    // ========== 仓库线框分闸（同一语义） ==========

    @Test
    void warehouse_masterToggleOff_doesNotMutateHiddenSet() {
        Configs.setWarehouseHidden(SERVER, 7, true);

        Configs.Generic.WAREHOUSE_RENDER_ENABLED.setBooleanValue(false);
        Configs.Generic.WAREHOUSE_RENDER_ENABLED.setBooleanValue(true);

        assertTrue(Configs.isWarehouseHidden(SERVER, 7),
            "总闸开关循环后，单独隐藏的仓库应保持隐藏");
        assertFalse(Configs.isWarehouseHidden(SERVER, 8),
            "未被隐藏的仓库不受影响");
    }

    @Test
    void warehouse_hiddenStateIsolatedPerServer() {
        Configs.setWarehouseHidden(SERVER, 3, true);

        assertTrue(Configs.isWarehouseHidden(SERVER, 3));
        assertFalse(Configs.isWarehouseHidden("another-server", 3),
            "仓库 ID 是服务端自增值，跨服不得互相影响");
    }

    @Test
    void hiddenWarehousesJsonDropsLegacyKeysAndRoundTripsScopedWorlds() throws Exception {
        String alpha = net.syncmaterial.syncmaterial.client.WarehouseVisibility
                .singleplayerServerKey("Alpha");
        String beta = net.syncmaterial.syncmaterial.client.WarehouseVisibility
                .singleplayerServerKey("Beta");
        var root = new com.google.gson.JsonObject();
        root.addProperty("UnknownRootKey", "preserve-me");
        var hidden = new com.google.gson.JsonArray();
        hidden.add("singleplayer#7");
        hidden.add(alpha + "#7");
        hidden.add(beta + "#8");
        root.add("HiddenWarehouses", hidden);
        Files.writeString(configFile(), root.toString());

        Configs.loadFromFile();

        assertFalse(Configs.isWarehouseHidden("singleplayer", 7), "旧单人模糊键必须丢弃");
        assertTrue(Configs.isWarehouseHidden(alpha, 7));
        assertFalse(Configs.isWarehouseHidden(beta, 7), "相同仓库 ID 不得跨单人世界串联");
        assertFalse(Configs.isWarehouseHidden(alpha, 8));
        assertTrue(Configs.isWarehouseHidden(beta, 8));

        Configs.saveToFile();
        var saved = com.google.gson.JsonParser.parseString(Files.readString(configFile())).getAsJsonObject();
        assertEquals("preserve-me", saved.get("UnknownRootKey").getAsString(), "未知 root key 必须原样保留");
        assertEquals(java.util.Set.of(alpha + "#7", beta + "#8"), storedHiddenKeys(saved),
                "保存后只能留下可确定来源的新键");

        Configs.clearHiddenWarehouses();
        Configs.loadFromFile();
        assertFalse(Configs.isWarehouseHidden("singleplayer", 7));
        assertTrue(Configs.isWarehouseHidden(alpha, 7));
        assertFalse(Configs.isWarehouseHidden(beta, 7));
        assertTrue(Configs.isWarehouseHidden(beta, 8));
    }

    private static java.util.Set<String> storedHiddenKeys(com.google.gson.JsonObject root) {
        var keys = new java.util.HashSet<String>();
        for (var element : root.getAsJsonArray("HiddenWarehouses")) keys.add(element.getAsString());
        return keys;
    }
}
