package net.syncmaterial.syncmaterial.gametest.foundation;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.core.InterestKind;
import net.syncmaterial.syncmaterial.core.ProjectProgressMaterial;
import net.syncmaterial.syncmaterial.core.ProjectProgressSnapshot;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/**
 * Real Syncmatica {@code SyncmaticManager} events -> Foundation ingest -> client view.
 *
 * <p>The fixture litematic is written into the manager's own litematic folder (the
 * production listener never reads outside it), and the periodic placements-file
 * scanner is isolated by making its recovery path unwritable. Each manager call is
 * executed while holding the runtime ingest monitor: the listener records its
 * accepted intent synchronously during dispatch, so the assertion can observe that
 * intent before {@code addPlacement}/{@code removePlacement} returns and before any
 * scanner work could be recorded.</p>
 */
public final class FoundationSyncmaticaEventsClientGameTest implements FabricClientGameTest {
    private static final String PROJECT = UUID.randomUUID().toString();
    private static final UUID FIRST_HASH = UUID.randomUUID();
    private static final UUID SECOND_HASH = UUID.randomUUID();

    @Override
    public void runTest(ClientGameTestContext context) {
        AtomicReference<Object> oldManager = new AtomicReference<>();
        AtomicReference<Object> oldConsumer = new AtomicReference<>();
        Path worldRoot = null;
        Path firstFile = null;
        Path secondFile = null;
        try (var server = context.worldBuilder().createServer();
             var connection = server.connect()) {
            if (connection == null) throw new AssertionError("事件链客户端连接未建立");
            context.waitTicks(20);
            worldRoot = server.computeOnServer(instance -> ServerRuntimeRegistry.get(instance).worldRoot());
            Path litematicFolder = server.computeOnServer(instance -> {
                Object syncmatica = serverContext(instance);
                Path folder = litematicFolder(syncmatica).toAbsolutePath().normalize();
                Files.createDirectories(folder);
                isolatePeriodicScanner(instance);
                return folder;
            });
            firstFile = litematicFolder.resolve(FIRST_HASH + ".litematic");
            secondFile = litematicFolder.resolve(SECOND_HASH + ".litematic");
            Path first = firstFile;
            Path second = secondFile;
            server.computeOnServer(instance -> {
                writeSchematic(first, Blocks.STONE, 4, "Event add");
                return null;
            });

            waitForListener(context, server);
            server.computeOnServer(instance -> {
                Object syncmatica = serverContext(instance);
                Object manager = manager(syncmatica);
                List<Object> registered = consumers(manager);
                Object adapter = adapterConsumer(registered);
                if (adapter == null || registered.size() != 1) {
                    throw new AssertionError("所属世界应有唯一 Foundation consumer，实际: " + registered.size());
                }
                oldManager.set(manager);
                oldConsumer.set(adapter);
                return null;
            });

            addPlacement(server, PROJECT, first, FIRST_HASH, "Event add");
            waitFor(context, "真实 manager 新增事件", () -> hasMaterials(server, "minecraft:stone", 4));

            context.waitFor(client -> ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS));
            context.runOnClient(client -> {
                long request = ProjectViewClient.current().orElseThrow()
                        .openProject(PROJECT, InterestKind.MATERIALS.bit() | InterestKind.TEAM.bit());
                if (request <= 0) throw new AssertionError("事件项目 MATERIALS|TEAM 视图未发送");
            });
            waitFor(context, "新增事件客户端视图", () -> hasClientMaterials(context, "Event add", "minecraft:stone", 4));

            server.computeOnServer(instance -> {
                writeSchematic(second, Blocks.DIRT, 7, "Event update");
                return null;
            });
            Object secondPlacement = addPlacement(server, PROJECT, second, SECOND_HASH, "Event update");
            waitFor(context, "真实 manager 更新事件", () -> hasMaterials(server, "minecraft:dirt", 7));
            waitFor(context, "更新事件客户端刷新",
                    () -> hasClientMaterials(context, "Event update", "minecraft:dirt", 7));

            removePlacement(server, PROJECT, secondPlacement);
            waitFor(context, "真实 manager 删除事件", () -> server.computeOnServer(instance ->
                    ServerRuntimeRegistry.get(instance).store().findProject(PROJECT).join().isEmpty()));
            waitFor(context, "删除事件客户端清理", () -> context.computeOnClient(client ->
                    ProjectViewClient.current().map(view -> view.projectStore().isEmpty()).orElse(false)));

            context.runOnClient(client -> ProjectViewClient.current()
                    .ifPresent(view -> view.closeProject(true)));
            // Close the runtime while the server and manager are still live: the exact
            // callback must disappear before the next periodic registration tick.
            server.computeOnServer(instance -> {
                Object liveManager = manager(serverContext(instance));
                Object liveConsumer = oldConsumer.get();
                if (liveConsumer == null) throw new AssertionError("未捕获真实 listener");
                ServerRuntimeRegistry.close(instance);
                if (consumers(liveManager).contains(liveConsumer)) {
                    throw new AssertionError("runtime 关闭后真实 manager 仍保留 Foundation consumer");
                }
                return null;
            });
        } catch (Exception error) {
            throw new AssertionError("真实 Syncmatica manager 事件链失败", error);
        } finally {
            try {
                if (firstFile != null) Files.deleteIfExists(firstFile);
                if (secondFile != null) Files.deleteIfExists(secondFile);
                if (worldRoot != null) {
                    Files.deleteIfExists(worldRoot.resolve("syncmatica/placements.json.new"));
                }
            } catch (Exception error) {
                throw new AssertionError("清理事件夹具失败", error);
            }
        }

        // SERVER_STOPPING must remove the exact callback the manager registered.
        Object manager = oldManager.get();
        Object consumer = oldConsumer.get();
        if (manager == null || consumer == null) throw new AssertionError("未捕获真实 listener");
        if (consumers(manager).contains(consumer)) {
            throw new AssertionError("关服后真实 Syncmatica manager 仍保留 Foundation consumer");
        }
    }

    private static Object addPlacement(TestDedicatedServerContext server, String projectId,
                                       Path file, UUID hash, String name) {
        return server.computeOnServer(instance -> {
            Object ingest = ingest(instance);
            synchronized (ingest) {
                Object manager = manager(serverContext(instance));
                Object placement = placement(UUID.fromString(projectId), file, hash, name);
                invoke(manager, "addPlacement", placementType(), placement);
                if (!hash.toString().equals(announcedHashes(ingest).get(projectId))) {
                    throw new AssertionError("manager 返回前未观察到 listener 接受的 ingest intent");
                }
                if (removedProjects(ingest).contains(projectId)) {
                    throw new AssertionError("新增事件被旧删除 intent 覆盖");
                }
                return placement;
            }
        });
    }

    private static void removePlacement(TestDedicatedServerContext server, String projectId,
                                        Object placement) {
        server.computeOnServer(instance -> {
            Object ingest = ingest(instance);
            synchronized (ingest) {
                Object manager = manager(serverContext(instance));
                invoke(manager, "removePlacement", placementType(), placement);
                if (!removedProjects(ingest).contains(projectId)) {
                    throw new AssertionError("manager 返回前未观察到 listener 接受的删除 intent");
                }
                if (announcedHashes(ingest).containsKey(projectId)) {
                    throw new AssertionError("删除后仍保留旧的 ingest hash");
                }
            }
            return null;
        });
    }

    private static void waitForListener(ClientGameTestContext context,
                                        TestDedicatedServerContext server) {
        AtomicReference<String> lastState = new AtomicReference<>("未执行");
        for (int attempt = 0; attempt < 240; attempt++) {
            String state = server.computeOnServer(
                    instance -> listenerState(instance));
            if (state.equals("ready")) return;
            lastState.set(state);
            context.waitTicks(5);
        }
        throw new AssertionError("Syncmatica listener 注册超时: " + lastState.get());
    }

    private static String listenerState(MinecraftServer server) {
        String contextState = contextState(server);
        if (!contextState.equals("context=ready")) return contextState;
        Object syncmatica = serverContext(server);
        List<Object> registered = consumers(manager(syncmatica));
        return adapterConsumer(registered) == null
                ? "context=ready, consumers=" + registered.size() : "ready";
    }

    private static String contextState(MinecraftServer server) {
        try {
            Class<?> entrypoint = Class.forName("ch.endte.syncmatica.Syncmatica");
            Object key = entrypoint.getField("SERVER_CONTEXT").get(null);
            Object context = entrypoint.getMethod("getContext", key.getClass()).invoke(null, key);
            if (context == null) return "context=null";
            ServerRuntime runtime = ServerRuntimeRegistry.get(server);
            if (runtime == null) return "runtime=null";
            Path expected = runtime.worldRoot().resolve("syncmatica").toAbsolutePath().normalize();
            Path actual = ((Path) context.getClass().getMethod("getConfigFolder").invoke(context))
                    .toAbsolutePath().normalize();
            if (!actual.equals(expected)) return "config=" + actual + " expected=" + expected;
            Object serverFlag = context.getClass().getMethod("isServer").invoke(context);
            return Boolean.TRUE.equals(serverFlag) ? "context=ready" : "context=client";
        } catch (ReflectiveOperationException error) {
            return "reflection=" + error;
        }
    }

    /** Makes the periodic placements scanner unable to see test-only manager events. */
    private static void isolatePeriodicScanner(MinecraftServer server) {
        try {
            ServerRuntime runtime = ServerRuntimeRegistry.get(server);
            if (runtime == null) throw new AssertionError("Foundation runtime 未安装");
            Path config = runtime.worldRoot().resolve("syncmatica");
            Files.createDirectories(config);
            Files.deleteIfExists(config.resolve("placements.json"));
            Path recovery = config.resolve("placements.json.new");
            if (!Files.isDirectory(recovery)) {
                Files.deleteIfExists(recovery);
                Files.createDirectory(recovery);
            }
        } catch (java.io.IOException error) {
            throw new AssertionError("隔离周期 placements 扫描失败", error);
        }
    }

    private static Object serverContextOrNull(MinecraftServer server) {
        try {
            Class<?> entrypoint = Class.forName("ch.endte.syncmatica.Syncmatica");
            Object key = entrypoint.getField("SERVER_CONTEXT").get(null);
            Object context = entrypoint.getMethod("getContext", key.getClass()).invoke(null, key);
            if (context == null) return null;
            ServerRuntime runtime = ServerRuntimeRegistry.get(server);
            if (runtime == null) return null;
            Path expected = runtime.worldRoot().resolve("syncmatica").toAbsolutePath().normalize();
            Path actual = ((Path) context.getClass().getMethod("getConfigFolder").invoke(context))
                    .toAbsolutePath().normalize();
            return actual.equals(expected) ? context : null;
        } catch (ReflectiveOperationException error) {
            return null;
        }
    }

    private static Object serverContext(MinecraftServer server) {
        Object context = serverContextOrNull(server);
        if (context == null) throw new AssertionError("真实 Syncmatica 服务端 context 不属于当前世界");
        return context;
    }

    private static Object manager(Object syncmatica) {
        try {
            return syncmatica.getClass().getMethod("getSyncmaticManager").invoke(syncmatica);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("读取真实 SyncmaticManager 失败", error);
        }
    }

    private static Path litematicFolder(Object syncmatica) {
        try {
            return (Path) syncmatica.getClass().getMethod("getLitematicFolder").invoke(syncmatica);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("读取真实 Syncmatica litematic 目录失败", error);
        }
    }

    private static List<Object> consumers(Object manager) {
        try {
            Field field = manager.getClass().getDeclaredField("consumers");
            field.setAccessible(true);
            return new ArrayList<>((Collection<?>) field.get(manager));
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("读取真实 SyncmaticManager consumers 失败", error);
        }
    }

    private static Object adapterConsumer(Collection<?> consumers) {
        Object found = null;
        for (Object consumer : consumers) {
            if (consumer.getClass().getName().contains("SyncmaticaDiscoveryAdapter")) {
                if (found != null) throw new AssertionError("真实 manager 存在多个 Foundation consumer");
                found = consumer;
            }
        }
        return found;
    }

    private static Class<?> placementType() {
        try {
            return Class.forName("ch.endte.syncmatica.data.ServerPlacement");
        } catch (ClassNotFoundException error) {
            throw new AssertionError("真实 ServerPlacement 类型不存在", error);
        }
    }

    private static Object placement(UUID id, Path file, UUID hash, String name) {
        try {
            Class<?> placementType = placementType();
            Class<?> positionType = Class.forName("ch.endte.syncmatica.data.ServerPosition");
            Class<?> ownerType = Class.forName("ch.endte.syncmatica.extended_core.PlayerIdentifier");
            Object owner = ownerType.getField("MISSING_PLAYER").get(null);
            Object placement = placementType.getConstructor(UUID.class, Path.class, String.class,
                            String.class, UUID.class, ownerType, int.class, int.class)
                    .newInstance(id, file, file.getFileName().toString(), name, hash, owner, 7,
                            SharedConstants.getCurrentVersion().dataVersion().version());
            Object position = positionType.getConstructor(BlockPos.class, String.class)
                    .newInstance(BlockPos.ZERO, "minecraft:overworld");
            placementType.getMethod("move", positionType, Rotation.class, Mirror.class)
                    .invoke(placement, position, Rotation.NONE, Mirror.NONE);
            return placement;
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("构造真实 ServerPlacement 失败", error);
        }
    }

    private static Object invoke(Object target, String method, Class<?> parameter, Object argument) {
        try {
            return target.getClass().getMethod(method, parameter).invoke(target, argument);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("调用真实 SyncmaticManager." + method + " 失败", error);
        }
    }

    private static Object ingest(MinecraftServer server) {
        ServerRuntime runtime = ServerRuntimeRegistry.get(server);
        if (runtime == null) throw new AssertionError("Foundation runtime 未安装");
        return field(runtime, "ingest");
    }

    private static Map<?, ?> announcedHashes(Object ingest) {
        return (Map<?, ?>) field(ingest, "announcedHashes");
    }

    private static Set<?> removedProjects(Object ingest) {
        return (Set<?>) field(ingest, "removedProjects");
    }

    private static Object field(Object target, String name) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw new AssertionError("读取 runtime 状态字段 " + name + " 失败", error);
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

    private static void writeSchematic(Path file, Block block, int count, String name)
            throws java.io.IOException {
        SharedConstants.tryDetectVersion();
        ListTag palette = new ListTag();
        palette.add(NbtUtils.writeBlockState(block.defaultBlockState()));
        CompoundTag size = new CompoundTag();
        size.put("x", IntTag.valueOf(count));
        size.put("y", IntTag.valueOf(1));
        size.put("z", IntTag.valueOf(1));
        CompoundTag region = new CompoundTag();
        CompoundTag position = new CompoundTag();
        position.put("x", IntTag.valueOf(0));
        position.put("y", IntTag.valueOf(0));
        position.put("z", IntTag.valueOf(0));
        region.put("Position", position);
        region.put("Size", size);
        region.put("BlockStatePalette", palette);
        region.put("BlockStates", new LongArrayTag(new long[Math.max(1, (count * 2 + 63) / 64)]));
        region.put("TileEntities", new ListTag());
        region.put("Entities", new ListTag());
        CompoundTag regions = new CompoundTag();
        regions.put("main", region);
        CompoundTag metadata = new CompoundTag();
        metadata.putString("Name", name);
        metadata.putString("Author", "Player0");
        CompoundTag root = new CompoundTag();
        root.putInt("MinecraftDataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
        root.putInt("Version", 7);
        root.put("Metadata", metadata);
        root.put("Regions", regions);
        NbtIo.writeCompressed(root, file);
    }

    private static void waitFor(ClientGameTestContext context, String phase,
                                java.util.function.BooleanSupplier condition) {
        for (int attempt = 0; attempt < 240; attempt++) {
            if (condition.getAsBoolean()) return;
            context.waitTicks(5);
        }
        throw new AssertionError("真实 Syncmatica 事件等待超时: " + phase);
    }
}
