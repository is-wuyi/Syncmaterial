package net.syncmaterial.syncmaterial.client;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 仓库线框隐藏状态的键格式与内存集合。
 *
 * <p>仓库 ID 是服务端数据库自增值，不同服务器、不同单人存档都会重复，因此持久化
 * 键必须带来源前缀：</p>
 *
 * <ul>
 *   <li>多人：{@code <serverInfo.ip>#<warehouseId>}，保持原有语义；</li>
 *   <li>单人：{@code singleplayer:<存档文件夹名>#<warehouseId>}。只取存档文件夹名，
 *       不使用完整路径：绝对路径会泄露本机目录结构，且移动/重命名存档目录后旧记录
 *       会失效。</li>
 * </ul>
 *
 * <p>旧版本把全部单人世界都记为 {@code singleplayer#<warehouseId>}，无法反推属于
 * 哪个存档。按已批准方案，这类旧键在读取时直接丢弃（恢复可见），不做归属猜测；
 * 新键正常加载并持久化。</p>
 *
 * <p>本类只做纯键逻辑与内存状态，不依赖平台类，便于在 shared 模块单测。</p>
 */
public final class WarehouseVisibility {
    /** 新单人键前缀；旧格式是裸的 {@code singleplayer#id}，两者不会混淆。 */
    public static final String SINGLEPLAYER_PREFIX = "singleplayer:";

    /**
     * 无世界上下文（主菜单、尚未进入世界等）时的显式兜底键。
     *
     * <p>必须带 {@code singleplayer:} 前缀，不能退回旧的裸 {@code singleplayer}，
     * 否则会与历史模糊键混在一起。</p>
     */
    public static final String NO_WORLD_SERVER_KEY = SINGLEPLAYER_PREFIX + "<no-world>";

    /** 旧版单人键前缀，只用于识别并在加载时丢弃。 */
    private static final String LEGACY_SINGLEPLAYER_PREFIX = "singleplayer#";

    private final Set<String> hidden = ConcurrentHashMap.newKeySet();

    /**
     * 多人服务器键：原样保留 {@code serverInfo.ip} 语义；地址缺失时才用兜底键。
     */
    public static String multiplayerServerKey(String serverIp) {
        return serverIp == null || serverIp.isBlank() ? NO_WORLD_SERVER_KEY : serverIp;
    }

    /**
     * 由单人世界根目录生成服务器键，只取最后一级目录名（存档文件夹名）。
     */
    public static String singleplayerServerKey(Path worldRoot) {
        Path folder = worldRoot == null ? null : worldRoot.getFileName();
        return folder == null ? NO_WORLD_SERVER_KEY : singleplayerServerKey(folder.toString());
    }

    /**
     * 由单人存档文件夹名生成服务器键；名称为空时返回显式兜底键。
     */
    public static String singleplayerServerKey(String saveFolderName) {
        return saveFolderName == null || saveFolderName.isBlank()
                ? NO_WORLD_SERVER_KEY
                : SINGLEPLAYER_PREFIX + saveFolderName;
    }

    /** 持久化条目键：{@code serverKey#warehouseId}。 */
    public static String warehouseKey(String serverKey, int warehouseId) {
        return serverKey + "#" + warehouseId;
    }

    /**
     * 是否为旧版单人模糊键。
     *
     * <p>只匹配裸的 {@code singleplayer#} 前缀；新键形如
     * {@code singleplayer:Alpha#7}，不会命中。</p>
     */
    public static boolean isLegacyAmbiguousKey(String storedKey) {
        return storedKey != null && storedKey.startsWith(LEGACY_SINGLEPLAYER_PREFIX);
    }

    /**
     * 从配置文件加载持久化条目：丢弃空白项与旧单人模糊键，保留其他键。
     */
    public void replaceFromStoredKeys(Collection<String> storedKeys) {
        hidden.clear();
        if (storedKeys == null) {
            return;
        }
        for (String key : storedKeys) {
            if (key == null || key.isBlank() || isLegacyAmbiguousKey(key)) {
                continue;
            }
            hidden.add(key);
        }
    }

    public boolean isHidden(String serverKey, int warehouseId) {
        return hidden.contains(warehouseKey(serverKey, warehouseId));
    }

    /**
     * 写入隐藏状态。
     *
     * @return 集合是否真的发生变化（调用方据此决定是否落盘）
     */
    public boolean setHidden(String serverKey, int warehouseId, boolean hide) {
        String key = warehouseKey(serverKey, warehouseId);
        return hide ? hidden.add(key) : hidden.remove(key);
    }

    /** 当前需要持久化的条目快照。 */
    public Set<String> storedKeys() {
        return Set.copyOf(hidden);
    }

    /** 仅供测试或配置重载时整体清空。 */
    public void clear() {
        hidden.clear();
    }
}
