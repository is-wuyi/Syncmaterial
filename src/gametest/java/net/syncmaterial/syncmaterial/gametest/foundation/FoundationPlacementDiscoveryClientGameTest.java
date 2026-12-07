package net.syncmaterial.syncmaterial.gametest.foundation;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.core.ProjectProgressMaterial;
import net.syncmaterial.syncmaterial.core.ProjectProgressSnapshot;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/** Real placements recovery file -> compressed litematic -> Foundation store -> subscribed client. */
public final class FoundationPlacementDiscoveryClientGameTest implements FabricClientGameTest {
    private static final String PROJECT = "foundation-discovery-" + UUID.randomUUID();
    private static final String PRESERVED_PROJECT = "foundation-preserved-" + UUID.randomUUID();
    private static final String BEFORE_HASH = UUID.randomUUID().toString();
    private static final String AFTER_HASH = UUID.randomUUID().toString();
    private static final String RECOVERY_HASH = UUID.randomUUID().toString();

    @Override
    public void runTest(ClientGameTestContext context) {
        Path worldRoot;
        Path configRoot;
        Path schematicsRoot;
        try (var server = context.worldBuilder().createServer();
             var connection = server.connect()) {
            if (connection == null) throw new AssertionError("发现链客户端连接未建立");
            worldRoot = server.computeOnServer(instance ->
                    ServerRuntimeRegistry.get(instance).worldRoot());
            configRoot = worldRoot.resolve("syncmatica");
            schematicsRoot = FabricLoader.getInstance().getGameDir().resolve("syncmatics")
                    .toAbsolutePath().normalize();
            Path main = configRoot.resolve("placements.json");
            Path recovery = configRoot.resolve("placements.json.new");
            Path beforeSchematic = schematicsRoot.resolve(BEFORE_HASH + ".litematic");
            Path afterSchematic = schematicsRoot.resolve(AFTER_HASH + ".litematic");
            Path recoveredSchematic = schematicsRoot.resolve(RECOVERY_HASH + ".litematic");
            try {
                context.waitTicks(20);
                server.computeOnServer(instance -> {
                    Files.createDirectories(configRoot);
                    Files.createDirectories(schematicsRoot);
                    if (Files.exists(main)) {
                        var initial = JsonParser.parseString(Files.readString(main)).getAsJsonObject();
                        var entries = initial.getAsJsonArray("placements");
                        if (entries == null || !entries.isEmpty()) {
                            throw new AssertionError("恢复夹具不能覆盖非空 placements 主文件");
                        }
                        // World preparation may have stopped an initial Syncmatica context,
                        // leaving an empty primary document. Model atomic-write recovery explicitly.
                        Files.delete(main);
                    }
                    writeSchematic(beforeSchematic, Blocks.STONE, 4);
                    Files.writeString(recovery, placements(
                            placement(PROJECT, BEFORE_HASH, "Discovery before"),
                            placement(PRESERVED_PROJECT, BEFORE_HASH, "Preserved project")));
                    return null;
                });
                waitFor(context, "recovery import", () -> hasMaterials(server, "minecraft:stone", 4));
                waitFor(context, "recovery second project", () -> server.computeOnServer(instance ->
                        ServerRuntimeRegistry.get(instance).store().findProject(PRESERVED_PROJECT).join().isPresent()));
                context.waitFor(client -> ClientProtocolState.serverSupports(
                        ProtocolVersion.SCOPED_PROJECT_VIEWS));
                context.runOnClient(client -> {
                    long request = ProjectViewClient.current().orElseThrow()
                            .openProject(PROJECT, InterestKind.MATERIALS.bit() | InterestKind.TEAM.bit());
                    if (request <= 0) throw new AssertionError("发现项目 MATERIALS|TEAM 视图未发送");
                });
                waitFor(context, "recovery client view",
                        () -> hasClientMaterials(context, "Discovery before", "minecraft:stone", 4));

                // A bad row cannot block a valid content update or delete an omitted project.
                // The primary document still takes precedence over the stale recovery document.
                server.computeOnServer(instance -> {
                    writeSchematic(afterSchematic, Blocks.DIRT, 7);
                    Files.writeString(main, placements("{\"id\":\"broken\"}",
                            placement(PROJECT, AFTER_HASH, "Discovery after")));
                    return null;
                });
                waitFor(context, "primary reparse", () -> hasMaterials(server, "minecraft:dirt", 7));
                waitFor(context, "primary client update",
                        () -> hasClientMaterials(context, "Discovery after", "minecraft:dirt", 7));
                if (!server.computeOnServer(instance -> ServerRuntimeRegistry.get(instance).store()
                        .findProject(PRESERVED_PROJECT).join().isPresent())) {
                    throw new AssertionError("坏条目导致省略的已提交项目被删除");
                }

                // Announcing a missing file must preserve the old rows and retry the same intent.
                server.computeOnServer(instance -> {
                    Files.writeString(main, placements(
                            placement(PROJECT, RECOVERY_HASH, "Discovery recovered"),
                            placement(PRESERVED_PROJECT, BEFORE_HASH, "Preserved project")));
                    return null;
                });
                waitFor(context, "missing-file freshness", () -> server.computeOnServer(instance -> {
                    ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
                    return runtime.store().findProject(PROJECT).join()
                            .map(project -> project.hash().equals(AFTER_HASH)
                                    && !runtime.isMaterialSnapshotCurrent(project)).orElse(false);
                }));
                context.waitTicks(25);
                if (!hasMaterials(server, "minecraft:dirt", 7)) {
                    throw new AssertionError("缺失原理图文件改写或删除了已提交材料");
                }
                server.computeOnServer(instance -> {
                    writeSchematic(recoveredSchematic, Blocks.STONE, 9);
                    return null;
                });
                waitFor(context, "same-intent file recovery", () -> hasMaterials(server, "minecraft:stone", 9));
                waitFor(context, "recovered client update",
                        () -> hasClientMaterials(context, "Discovery recovered", "minecraft:stone", 9));

                server.computeOnServer(instance -> {
                    Files.writeString(main, placements(
                            placement(PROJECT, RECOVERY_HASH, "Discovery renamed"),
                            placement(PRESERVED_PROJECT, BEFORE_HASH, "Preserved project")));
                    return null;
                });
                waitFor(context, "same-hash client rename",
                        () -> hasClientMaterials(context, "Discovery renamed", "minecraft:stone", 9));

                // Only a present, valid complete list authorizes omission-based deletion.
                server.computeOnServer(instance -> {
                    Files.writeString(main, placements());
                    return null;
                });
                waitFor(context, "complete-list server removal", () -> server.computeOnServer(instance -> {
                    var store = ServerRuntimeRegistry.get(instance).store();
                    return store.findProject(PROJECT).join().isEmpty()
                            && store.findProject(PRESERVED_PROJECT).join().isEmpty();
                }));
                waitFor(context, "client removal", () -> context.computeOnClient(client ->
                        ProjectViewClient.current().map(view -> view.projectStore().isEmpty()).orElse(false)));
                waitFor(context, "server view cleanup", () -> server.computeOnServer(instance -> {
                    ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
                    return runtime.views().interestedViews(ProjectViewScope.project(PROJECT)).isEmpty()
                            && runtime.subscribers(PROJECT).isEmpty();
                }));
            } finally {
                context.runOnClient(client -> ProjectViewClient.current()
                        .ifPresent(view -> view.closeProject(true)));
                server.computeOnServer(instance -> {
                    var runtime = ServerRuntimeRegistry.get(instance);
                    if (runtime != null) {
                        runtime.removeProject(PROJECT).join();
                        runtime.removeProject(PRESERVED_PROJECT).join();
                    }
                    Files.deleteIfExists(main);
                    Files.deleteIfExists(recovery);
                    Files.deleteIfExists(beforeSchematic);
                    Files.deleteIfExists(afterSchematic);
                    Files.deleteIfExists(recoveredSchematic);
                    return null;
                });
            }
        } catch (Exception error) {
            throw new AssertionError("Foundation placements 真实发现链失败", error);
        }
    }

    private static boolean hasMaterials(TestDedicatedServerContext server, String itemId, long required) {
        return Boolean.TRUE.equals(server.computeOnServer(instance -> {
            var project = ServerRuntimeRegistry.get(instance).store().findProject(PROJECT).join();
            return project.isPresent() && project.get().materials().size() == 1
                    && project.get().materials().getFirst().itemId().equals(itemId)
                    && project.get().materials().getFirst().required() == required;
        }));
    }

    private static boolean hasClientMaterials(ClientGameTestContext context, String name,
                                              String itemId, long required) {
        return Boolean.TRUE.equals(context.computeOnClient(client -> ProjectViewClient.current()
                .flatMap(ProjectViewClient::projectStore)
                .flatMap(store -> store.valid() ? store.progress() : Optional.empty())
                .filter(snapshot -> snapshot.projectName().equals(name)
                        && snapshot.materials().size() == 1)
                .map(ProjectProgressSnapshot::materials)
                .filter(materials -> matches(materials.getFirst(), itemId, required))
                .isPresent()));
    }

    private static boolean matches(ProjectProgressMaterial material, String itemId, long required) {
        return material.itemId().equals(itemId) && material.required() == required;
    }

    private static String placement(String id, String hash, String name) {
        return """
                {"id":"%s","hash":"%s","display_name":"%s","owner":{"name":"Player0"}}
                """.formatted(id, hash, name);
    }

    private static String placements(String... entries) {
        return "{\"placements\":[" + String.join(",", entries) + "]}";
    }

    private static void writeSchematic(Path file, Block block, int count) throws IOException {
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

    private static void waitFor(ClientGameTestContext context, String phase, BooleanSupplier condition) {
        for (int attempt = 0; attempt < 240; attempt++) {
            if (condition.getAsBoolean()) return;
            context.waitTicks(5);
        }
        throw new AssertionError("Foundation placements 真实发现链等待超时: " + phase);
    }
}
