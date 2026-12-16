package net.syncmaterial.syncmaterial.gametest.common;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.syncmaterial.syncmaterial.client.config.Configs;

/**
 * 配置持久化真实客户端场景（原 legacy ConfigPersistenceClientGameTest 的中立化迁移）。
 *
 * <p>不依赖任何后端：改值 → 保存到磁盘 → 内存篡改 → 从磁盘重载 → 恢复，并用渲染器读取值锁住
 * "渲染用配置而非硬编码"。finally 恢复原值，不污染同一次运行的其他测试。</p>
 */
public final class ConfigPersistenceScenario {
    private static final String SAVED = "#FF112233";
    private static final String TAMPERED = "#FF445566";

    private ConfigPersistenceScenario() {}

    public static void run(ClientGameTestContext ctx) {
        // saveToFile/loadFromFile 内部经 malilib 读取 MinecraftClient 单例，必须在客户端线程执行。
        ctx.computeOnClient(client -> {
            runPersistenceAssertions();
            return true;
        });
    }

    private static void runPersistenceAssertions() {
        var config = Configs.Render.CONTAINER_HIGHLIGHT_COLOR;
        String original = config.getStringValue();
        try {
            config.setValueFromString(SAVED);
            Configs.saveToFile();
            assertEquals(SAVED, config.getStringValue(), "改值后内存值应生效");

            config.setValueFromString(TAMPERED);
            assertNotEquals(SAVED, config.getStringValue(), "篡改后内存值应与保存值不同");

            Configs.loadFromFile();
            assertEquals(SAVED, config.getStringValue(), "重载后应恢复为保存的值");

            String afterReload = config.getStringValue();
            var rendererColor = net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer
                    .getInstance().getContainerHighlightColor();
            assertEquals(afterReload, toArgbString(rendererColor),
                    "渲染器读取的颜色应与配置值一致");
        } finally {
            config.setValueFromString(original);
            Configs.saveToFile();
        }
    }

    private static String toArgbString(fi.dy.masa.malilib.util.data.Color4f color) {
        return color.toHexString();
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + "：期望 " + expected + "，实际 " + actual);
        }
    }

    private static void assertNotEquals(Object unexpected, Object actual, String message) {
        if (java.util.Objects.equals(unexpected, actual)) {
            throw new AssertionError(message + "：不应为 " + unexpected);
        }
    }
}
