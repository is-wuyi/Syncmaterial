package net.syncmaterial.syncmaterial.gametest.foundation;

import java.nio.file.Path;
import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.server.MinecraftServer;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.core.MaterialCount;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.SchematicMetadata;
import net.syncmaterial.syncmaterial.gametest.client.ProjectPreviewSwitchScenario;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/** Runs the same real two-project preview contract against the isolated Foundation runtime. */
public final class FoundationProjectPreviewSwitchClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        ProjectPreviewSwitchScenario.runScenario(context, new Backend());
    }

    private static final class Backend implements ProjectPreviewSwitchScenario.Backend {
        @Override
        public int insertProject(TestDedicatedServerContext server, String projectId, String name) {
            return server.computeOnServer(instance -> {
                var runtime = runtime(instance);
                var player = instance.getPlayerList().getPlayers().get(0);
                var owner = new PlayerIdentity(player.getUUID(), player.getName().getString());
                runtime.store().ingest(new SchematicMetadata(projectId, name,
                                Path.of("preview.litematic"), "preview", owner),
                        List.of(new MaterialCount("minecraft:dirt", 64)), runtime.interpretationId()).join();
                return runtime.store().findProject(projectId).join().orElseThrow()
                        .materials().get(0).id();
            });
        }

        @Override
        public int persistedInventory(TestDedicatedServerContext server, String projectId, int materialId) {
            return server.computeOnServer(instance -> {
                var runtime = runtime(instance);
                var player = instance.getPlayerList().getPlayers().get(0);
                var identity = new PlayerIdentity(player.getUUID(), player.getName().getString());
                return runtime.store().inventory(projectId, identity).join()
                        .getOrDefault(materialId, 0L).intValue();
            });
        }

        @Override
        public void removeProject(TestDedicatedServerContext server, String projectId) {
            server.computeOnServer(instance -> {
                runtime(instance).store().removeProject(projectId).join();
                return null;
            });
        }

        @Override
        public boolean hasInterest(TestDedicatedServerContext server, String projectId, InterestKind kind) {
            return server.computeOnServer(instance -> {
                var views = runtime(instance).views().views(projectId, kind);
                return views.size() == 1 && (views.get(0).mask() & kind.bit()) != 0;
            });
        }

        private static ServerRuntime runtime(MinecraftServer server) {
            ServerRuntime runtime = ServerRuntimeRegistry.get(server);
            if (runtime == null || !runtime.isOpen()) {
                throw new AssertionError("Foundation 预览夹具必须绑定当前 server 的打开 runtime");
            }
            if (SyncMaterial.getSharedDatabase() != null) {
                throw new AssertionError("Foundation 预览夹具不得打开旧数据库");
            }
            return runtime;
        }
    }
}
