package net.syncmaterial.syncmaterial.adapter.minecraft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.syncmaterial.syncmaterial.server.StagingAreaManager;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class LegacyContainerEventsTest {
    private final BlockPos pos = new BlockPos(1, 64, 2);
    private ServerLevel world;
    private LegacyServerContext owner;
    private StagingAreaManager staging;
    private MockedStatic<LegacyServerRegistry> registry;

    @BeforeAll
    static void setup() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp() {
        MinecraftServer server = mock(MinecraftServer.class);
        world = mock(ServerLevel.class);
        owner = mock(LegacyServerContext.class);
        staging = mock(StagingAreaManager.class);
        when(world.getServer()).thenReturn(server);
        when(owner.staging()).thenReturn(staging);
        registry = mockStatic(LegacyServerRegistry.class);
        registry.when(() -> LegacyServerRegistry.get(server)).thenReturn(owner);
    }

    @Test
    void changedContainerInsideAreaKeepsOriginalDeferredScanBoundary() {
        when(staging.isInAnyContainerArea(pos, world)).thenReturn(true);

        LegacyContainerEvents.containerChanged(world, pos);

        verify(staging).scheduleContainerScan(pos, world);
        verify(staging, never()).onContainerRemoved(pos, world);
    }

    @Test
    void changedContainerOutsideAreaDoesNotSchedule() {
        when(staging.isInAnyContainerArea(pos, world)).thenReturn(false);

        LegacyContainerEvents.containerChanged(world, pos);

        verify(staging, never()).scheduleContainerScan(pos, world);
    }

    @Test
    void removedContainerInsideAreaUsesOriginalRemovalPath() {
        when(staging.isInAnyContainerArea(pos, world)).thenReturn(true);

        LegacyContainerEvents.containerRemoved(world, pos);

        verify(staging).onContainerRemoved(pos, world);
        verify(staging, never()).scheduleContainerScan(pos, world);
    }

    @Test
    void removedContainerOutsideAreaDoesNotTouchInventory() {
        when(staging.isInAnyContainerArea(pos, world)).thenReturn(false);

        LegacyContainerEvents.containerRemoved(world, pos);

        verify(staging, never()).onContainerRemoved(pos, world);
    }

    @Test
    void loadedChunkUsesOriginalOwnerQueueBeforeScanning() {
        LevelChunk chunk = mock(LevelChunk.class);
        List<Runnable> tasks = new ArrayList<>();
        doAnswer(invocation -> {
            tasks.add(invocation.getArgument(0));
            return null;
        }).when(owner).execute(any(Runnable.class));

        LegacyContainerEvents.chunkLoaded(world, chunk);

        assertEquals(1, tasks.size());
        verifyNoInteractions(staging);
        tasks.getFirst().run();
        verify(staging).scanChunkForContainerAreas(chunk, world);
    }

    @Test
    void absentOwnerIgnoresContainerAndChunkEvents() {
        registry.reset();
        LevelChunk chunk = mock(LevelChunk.class);

        LegacyContainerEvents.containerChanged(world, pos);
        LegacyContainerEvents.containerRemoved(world, pos);
        LegacyContainerEvents.chunkLoaded(world, chunk);

        verifyNoInteractions(staging);
        verifyNoInteractions(owner);
    }

    @AfterEach
    void tearDown() {
        registry.close();
    }
}
