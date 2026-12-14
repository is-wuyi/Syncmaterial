package net.syncmaterial.syncmaterial.gametest.common;

import java.io.IOException;
import java.nio.file.Path;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.level.block.Block;

/** Real compressed litematic fixtures that do not require optional mods. */
public final class LitematicFixtures {
    private LitematicFixtures() {}

    /** Writes native compressed NBT only; safe for runtimes without optional mods. */
    public static void writeSchematic(Path file, Block block, int count) throws IOException {
        NbtIo.writeCompressed(schematicTag(block, count), file);
    }

    /** Builds the same native NBT for tests that inspect metadata before writing it. */
    public static CompoundTag schematicTag(Block block, int count) {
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
        return root;
    }
}
