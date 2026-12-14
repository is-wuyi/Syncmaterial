package net.syncmaterial.syncmaterial.gametest.common;

import net.minecraft.server.MinecraftServer;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;

/** Shared negative assertions proving that Foundation tests never fall back to legacy state. */
public final class BackendIsolationProbe {
    private BackendIsolationProbe() {}

    public static void assertLegacyBackendAbsent(MinecraftServer server) {
        if (LegacyServerRegistry.get(server) != null) {
            throw new AssertionError("Foundation 模式不得安装 legacy 上下文");
        }
        LegacyServerContext owner = LegacyServerRegistry.onlyOpenContext();
        if (owner != null && owner.database() != null) {
            throw new AssertionError("Foundation 模式不得打开旧数据库");
        }
        if (owner != null && owner.staging() != null) {
            throw new AssertionError("Foundation 模式不得启用旧扫描器");
        }
    }
}
