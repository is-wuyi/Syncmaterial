package net.syncmaterial.syncmaterial.server.ingest;

import java.lang.reflect.Method;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/**
 * Keeps an active world's Syncmatica server context independent of a client disconnect.
 * Syncmatica clears its process-wide contexts on every client disconnect, even when a
 * dedicated server in the same JVM is still running. Only the owning server restores it.
 */
public final class SyncmaticaServerContextLifecycle {
    private static final int RETRY_TICKS = 20;

    private SyncmaticaServerContextLifecycle() {}

    public static void register() {
        if (!FabricLoader.getInstance().isModLoaded("syncmatica")) return;
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (server.getTickCount() % RETRY_TICKS == 0) ensureContext(server);
        });
    }

    private static void ensureContext(MinecraftServer server) {
        if (ServerRuntimeRegistry.get(server) == null) return;
        Path world = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
                .toAbsolutePath().normalize();
        try {
            Class<?> entrypoint = Class.forName("ch.endte.syncmatica.Syncmatica");
            Object key = entrypoint.getField("SERVER_CONTEXT").get(null);
            Method lookup = entrypoint.getMethod("getContext", key.getClass());
            Object context = lookup.invoke(null, key);
            if (matches(context, world)) return;
            if (context != null) {
                if (!Boolean.TRUE.equals(context.getClass().getMethod("isStarted").invoke(context))) return;
                SyncMaterial.LOGGER.warn("发现其他世界的 Syncmatica 上下文，不替换其所有权");
                return;
            }
            // The previous Syncmatica context was deinitialized before its server shutdown.
            // Construct the same services as Syncmatica's server-start callback, then let its
            // normal initServer publish the context and restore manager placements on disk.
            Class<?> communication = Class.forName("ch.endte.syncmatica.communication.ServerCommunicationManager");
            Class<?> storage = Class.forName("ch.endte.syncmatica.data.FileStorage");
            Class<?> manager = Class.forName("ch.endte.syncmatica.data.SyncmaticManager");
            Object restored = entrypoint.getMethod("initServer",
                    Class.forName("ch.endte.syncmatica.communication.CommunicationManager"),
                    Class.forName("ch.endte.syncmatica.data.IFileStorage"), manager,
                    boolean.class, Path.class).invoke(null,
                    communication.getConstructor().newInstance(), storage.getConstructor().newInstance(),
                    manager.getConstructor().newInstance(), !server.isDedicatedServer(), world);
            if (!matches(restored, world)) throw new IllegalStateException("恢复的服务端上下文不属于当前世界");
            restored.getClass().getMethod("startup").invoke(restored);
            SyncMaterial.LOGGER.info("已恢复仍在运行世界的 Syncmatica 服务端上下文");
        } catch (ReflectiveOperationException | RuntimeException error) {
            SyncMaterial.LOGGER.warn("恢复 Syncmatica 服务端上下文失败，文件发现继续工作", error);
        }
    }

    private static boolean matches(Object context, Path world) throws ReflectiveOperationException {
        if (context == null) return false;
        if (!Boolean.TRUE.equals(context.getClass().getMethod("isServer").invoke(context))) return false;
        Object config = context.getClass().getMethod("getConfigFolder").invoke(context);
        return config instanceof Path path && path.toAbsolutePath().normalize()
                .equals(world.resolve("syncmatica"));
    }
}
