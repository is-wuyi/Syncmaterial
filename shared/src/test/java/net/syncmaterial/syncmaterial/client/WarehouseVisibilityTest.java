package net.syncmaterial.syncmaterial.client;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 仓库线框隐藏键的隔离、持久化与旧键兼容测试。
 *
 * <p>这些用例锁定 beta.14 的回归：旧版所有单人世界共用一个
 * {@code singleplayer#id} 键，导致不同存档的同 ID 仓库互相误隐藏。</p>
 */
class WarehouseVisibilityTest {

    @Test
    void differentSingleplayerSavesWithSameWarehouseIdAreIndependent() {
        WarehouseVisibility visibility = new WarehouseVisibility();
        String firstSave = WarehouseVisibility.singleplayerServerKey("FirstWorld");
        String secondSave = WarehouseVisibility.singleplayerServerKey("SecondWorld");

        visibility.setHidden(firstSave, 7, true);

        assertTrue(visibility.isHidden(firstSave, 7));
        assertFalse(visibility.isHidden(secondSave, 7),
                "另一个单人存档的同 ID 仓库不得被隐藏");
        assertNotEquals(firstSave, secondSave, "不同存档必须生成不同服务器键");
    }

    @Test
    void hiddenWarehouseSurvivesReloadForTheSameSave() {
        String save = WarehouseVisibility.singleplayerServerKey("FirstWorld");
        WarehouseVisibility beforeReload = new WarehouseVisibility();
        beforeReload.setHidden(save, 12, true);

        // 配置文件只保存字符串条目；重新加载等价于把快照交给新实例
        Set<String> persisted = beforeReload.storedKeys();
        WarehouseVisibility afterReload = new WarehouseVisibility();
        afterReload.replaceFromStoredKeys(persisted);

        assertTrue(afterReload.isHidden(save, 12),
                "同一存档重启后，已隐藏的仓库应保持隐藏");
        assertFalse(afterReload.isHidden(save, 13),
                "未隐藏的仓库不得被顺带打开");
    }

    @Test
    void multiplayerKeyKeepsServerIpSemantics() {
        assertEquals("mc.example.net:25565",
                WarehouseVisibility.multiplayerServerKey("mc.example.net:25565"),
                "多人服务器键必须仍是 serverInfo.ip 原文");

        WarehouseVisibility visibility = new WarehouseVisibility();
        visibility.setHidden("mc.example.net:25565", 3, true);
        assertTrue(visibility.isHidden("mc.example.net:25565", 3));
        assertFalse(visibility.isHidden("other.example.net:25565", 3),
                "不同多人服务器之间仍需隔离");
    }

    @Test
    void legacyAmbiguousSingleplayerKeysAreIgnored() {
        String currentSave = WarehouseVisibility.singleplayerServerKey("FirstWorld");
        WarehouseVisibility visibility = new WarehouseVisibility();

        visibility.replaceFromStoredKeys(List.of(
                "singleplayer#7",
                "singleplayer#8",
                WarehouseVisibility.warehouseKey(currentSave, 9)));

        assertFalse(visibility.isHidden("singleplayer", 7),
                "旧版单人模糊键无法判断存档归属，必须恢复可见");
        assertFalse(visibility.isHidden("singleplayer", 8));
        assertFalse(visibility.storedKeys().contains("singleplayer#7"),
                "旧键不得在下次保存时继续写回");
        assertTrue(visibility.isHidden(currentSave, 9),
                "同一批加载中的新格式键不受旧键过滤影响");
    }

    @Test
    void newSingleplayerKeyIsReadNormallyAndPersisted() {
        String save = WarehouseVisibility.singleplayerServerKey("FirstWorld");
        String key = WarehouseVisibility.warehouseKey(save, 21);

        WarehouseVisibility visibility = new WarehouseVisibility();
        visibility.replaceFromStoredKeys(List.of(key));

        assertTrue(visibility.isHidden(save, 21));
        assertTrue(visibility.storedKeys().contains(key),
                "新格式键应原样持久化");
    }

    @Test
    void worldRootContributesOnlyTheSaveFolderName() {
        Path absoluteWorldRoot = Path.of("saves", "FirstWorld").toAbsolutePath();

        String key = WarehouseVisibility.singleplayerServerKey(absoluteWorldRoot);

        assertEquals("singleplayer:FirstWorld", key);
        assertFalse(key.contains(absoluteWorldRoot.toString()),
                "配置键不得包含完整绝对路径");
        assertFalse(key.startsWith(absoluteWorldRoot.getRoot().toString()),
                "配置键不得以文件系统根路径开头");
    }

    @Test
    void noWorldContextUsesExplicitNonLegacyFallback() {
        String fallback = WarehouseVisibility.singleplayerServerKey((Path) null);

        assertEquals(WarehouseVisibility.NO_WORLD_SERVER_KEY, fallback);
        assertTrue(fallback.startsWith(WarehouseVisibility.SINGLEPLAYER_PREFIX),
                "兜底键必须带单人前缀");
        assertFalse(WarehouseVisibility.isLegacyAmbiguousKey(fallback),
                "兜底键不得被识别为旧版模糊键");
        assertEquals(WarehouseVisibility.NO_WORLD_SERVER_KEY,
                WarehouseVisibility.singleplayerServerKey("   "),
                "空白存档名同样使用兜底键");
        assertFalse(WarehouseVisibility.isLegacyAmbiguousKey(
                        WarehouseVisibility.singleplayerServerKey("FirstWorld")),
                "新单人键不得被识别为旧版模糊键");
    }
}
