package net.syncmaterial.syncmaterial.gametest.foundation;

import java.nio.file.Path;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/** Foundation-only registration through the real Syncmatica manager. */
public final class FoundationLitematicFixtures {
    private FoundationLitematicFixtures() {}

    /** Registers through the real manager so its consumer and placements save path both run. */
    static void registerPlacement(MinecraftServer server, ServerPlayer player, Path schematicFile,
            UUID projectId, UUID hash, String displayName) {
        try {
            Class<?> entrypoint = Class.forName("ch.endte.syncmatica.Syncmatica");
            Object key = entrypoint.getField("SERVER_CONTEXT").get(null);
            Object context = entrypoint.getMethod("getContext", key.getClass()).invoke(null, key);
            if (context == null) throw new AssertionError("真实 Syncmatica context 不存在");
            Path actualRoot = ((Path) context.getClass().getMethod("getConfigFolder").invoke(context))
                    .toAbsolutePath().normalize();
            Path expectedRoot = ServerRuntimeRegistry.get(server).worldRoot().resolve("syncmatica")
                    .toAbsolutePath().normalize();
            if (!actualRoot.equals(expectedRoot)) throw new AssertionError("Syncmatica context 属于其他世界");
            Object provider = context.getClass().getMethod("getPlayerIdentifierProvider").invoke(context);
            Object owner = provider.getClass().getMethod("createOrGet", UUID.class, String.class)
                    .invoke(provider, player.getUUID(), player.getName().getString());
            Class<?> placementType = Class.forName("ch.endte.syncmatica.data.ServerPlacement");
            Object placement = placementType.getConstructor(UUID.class, Path.class, String.class,
                            String.class, UUID.class, owner.getClass(), int.class, int.class)
                    .newInstance(projectId, schematicFile, schematicFile.getFileName().toString(),
                            displayName, hash, owner, 7,
                            SharedConstants.getCurrentVersion().dataVersion().version());
            Class<?> positionType = Class.forName("ch.endte.syncmatica.data.ServerPosition");
            Object position = positionType.getConstructor(BlockPos.class, String.class)
                    .newInstance(BlockPos.ZERO, "minecraft:overworld");
            placementType.getMethod("move", positionType, Rotation.class, Mirror.class)
                    .invoke(placement, position, Rotation.NONE, Mirror.NONE);
            Object manager = context.getClass().getMethod("getSyncmaticManager").invoke(context);
            manager.getClass().getMethod("addPlacement", placementType).invoke(manager, placement);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("通过真实 SyncmaticManager 注册生命周期项目失败", error);
        }
    }
}
