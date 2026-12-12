package net.syncmaterial.syncmaterial.gametest.foundation;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.level.block.Block;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/** Real compressed litematic fixtures shared by discovery/lifecycle and optional-absence tests. */
public final class FoundationLitematicFixtures {
    private FoundationLitematicFixtures() {}

    /** Writes native compressed NBT only; safe for runtimes without optional mods. */
    public static void writeSchematic(Path file, Block block, int count) throws IOException {
        SharedConstants.tryDetectVersion();
        ListTag palette = new ListTag();
        palette.add(NbtUtils.writeBlockState(block.defaultBlockState()));
        CompoundTag size = new CompoundTag();
        size.put("x", IntTag.valueOf(count));
        size.put("y", IntTag.valueOf(1));
        size.put("z", IntTag.valueOf(1));
        CompoundTag position = new CompoundTag();
        position.putInt("x", 0);
        position.putInt("y", 0);
        position.putInt("z", 0);
        CompoundTag region = new CompoundTag();
        region.put("Position", position);
        region.put("Size", size);
        region.put("BlockStatePalette", palette);
        region.put("BlockStates", new LongArrayTag(new long[Math.max(1, (count * 2 + 63) / 64)]));
        CompoundTag regions = new CompoundTag();
        regions.put("main", region);
        CompoundTag root = new CompoundTag();
        root.putInt("Version", 7);
        root.putInt("MinecraftDataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
        root.put("Regions", regions);
        NbtIo.writeCompressed(root, file);
    }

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
