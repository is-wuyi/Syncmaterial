package net.syncmaterial.syncmaterial.adapter.minecraft;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;

/** legacy 容器事件桥，保留原有区块补扫和区域内延迟扫描边界。 */
public final class LegacyContainerEvents {
    private LegacyContainerEvents() {
    }

    public static void chunkLoaded(ServerLevel world, LevelChunk chunk) {
        var owner = LegacyServerRegistry.get(world.getServer());
        if (owner != null) {
            owner.execute(() -> owner.staging().scanChunkForContainerAreas(chunk, world));
        }
    }

    public static void containerChanged(ServerLevel world, BlockPos pos) {
        var owner = LegacyServerRegistry.get(world.getServer());
        if (owner != null && owner.staging().isInAnyContainerArea(pos, world)) {
            owner.staging().scheduleContainerScan(pos, world);
        }
    }

    public static void containerRemoved(ServerLevel world, BlockPos pos) {
        var owner = LegacyServerRegistry.get(world.getServer());
        if (owner != null && owner.staging().isInAnyContainerArea(pos, world)) {
            owner.staging().onContainerRemoved(pos, world);
        }
    }
}
