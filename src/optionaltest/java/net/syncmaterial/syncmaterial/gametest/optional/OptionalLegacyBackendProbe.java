package net.syncmaterial.syncmaterial.gametest.optional;

import java.sql.SQLException;
import net.minecraft.server.MinecraftServer;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/** Optional-runtime assertions for the positive legacy branch and its real old database. */
final class OptionalLegacyBackendProbe {
    private OptionalLegacyBackendProbe() {}

    static LegacyServerContext assertActive(MinecraftServer server) {
        LegacyServerContext owner = LegacyServerRegistry.get(server);
        if (owner == null || owner.server() != server || !owner.isOpen() || !owner.isCurrent()) {
            throw new AssertionError("legacy 模式必须安装属于当前 server 的打开上下文");
        }
        if (owner.database() == null || LegacyServerRegistry.onlyOpenContext() != owner) {
            throw new AssertionError("legacy 全局数据库必须属于当前 server 上下文");
        }
        if (ServerRuntimeRegistry.get(server) != null) {
            throw new AssertionError("legacy 模式不得安装新 runtime");
        }
        return owner;
    }

    static void assertQueryable(MinecraftServer server) {
        LegacyServerContext owner = assertActive(server);
        try (var result = owner.database().executeQuery("SELECT 1")) {
            if (!result.next() || result.getInt(1) != 1) {
                throw new AssertionError("legacy 数据库必须可查询");
            }
        } catch (SQLException error) {
            throw new AssertionError("legacy 数据库不可查询", error);
        }
    }
}
