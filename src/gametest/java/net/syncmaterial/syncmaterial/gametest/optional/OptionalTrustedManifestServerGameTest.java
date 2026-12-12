package net.syncmaterial.syncmaterial.gametest.optional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.GameTestSequence;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.core.ProjectSnapshot;
import net.syncmaterial.syncmaterial.gametest.GameTestCleanup;
import net.syncmaterial.syncmaterial.gametest.foundation.FoundationLitematicFixtures;
import net.syncmaterial.syncmaterial.server.runtime.BackendMode;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/**
 * 无可选模组时，Foundation 的真实 placements 轮询、压缩 NBT 解码和 SQLite 材料入库。
 *
 * <p>本类不调用 ingest、PlacementsDiscovery.scan 或任何 decoder。文件出现后只通过 runtime 的
 * 生产定时轮询等待项目出现。异步数据库读取限制为每 5 tick 一次，服务端线程不等待解析或
 * writer；加速 GameTest 也不能用高频只读查询饿死生产导入。使用明确的 10 秒墙钟期限，
 * 框架 tick 只作后备保护，不能用加速 tick 提前判定真实的一秒生产轮询失败。</p>
 */
public final class OptionalTrustedManifestServerGameTest {
    private static final List<String> OPTIONAL_MODS = List.of("malilib", "litematica", "syncmatica");
    private static final String STONE = "minecraft:stone";
    private static final int QUERY_INTERVAL_TICKS = 5;

    @GameTest(structure = "empty", maxTicks = 100000)
    public void optional_dependency_server_game_test_trusted_manifest_polls_real_litematic(
            GameTestHelper helper) {
        assertOptionalModsMissing(helper);
        var server = helper.getLevel().getServer();
        if (!BackendMode.isFoundationEnabled()) {
            // optional filter 同时运行双后端；legacy 没有 Foundation 文件发现 runtime，不能把
            // 直接导入或旧 watcher 的结果冒充本次 Foundation absence 证据。
            helper.assertTrue(ServerRuntimeRegistry.get(server) == null,
                    Component.literal("legacy 分支不得安装 Foundation runtime"));
            helper.succeed();
            return;
        }

        ServerRuntime runtime = ServerRuntimeRegistry.get(server);
        helper.assertTrue(runtime != null && runtime.isOpen(),
                Component.literal("Foundation absence 场景必须安装可用 runtime"));
        String projectId = "optional-polling-" + UUID.randomUUID();
        String hash = UUID.randomUUID().toString();
        Path worldRoot = runtime.worldRoot().toAbsolutePath().normalize();
        Path configRoot = worldRoot.resolve("syncmatica");
        Path placements = configRoot.resolve("placements.json");
        Path recovery = configRoot.resolve("placements.json.new");
        Path schematicsRoot = FabricLoader.getInstance().getGameDir().resolve("syncmatics")
                .toAbsolutePath().normalize();
        Path schematic = schematicsRoot.resolve(hash + ".litematic");
        helper.assertTrue(placements.toAbsolutePath().normalize().startsWith(worldRoot),
                Component.literal("placements 夹具必须属于当前测试世界"));
        helper.assertTrue(schematic.getFileName().toString().equals(hash + ".litematic"),
                Component.literal("原理图夹具必须使用本测试专有哈希资源"));

        try {
            Files.createDirectories(configRoot);
            Files.createDirectories(schematicsRoot);
            // absence 环境没有 Syncmatica 写主文件；若已有任何文档，不覆盖、不删除非本测试数据。
            helper.assertTrue(!Files.exists(placements) && !Files.exists(recovery),
                    Component.literal("optional 轮询夹具要求测试世界初始无 placements 文档"));
            helper.assertTrue(!Files.exists(schematic),
                    Component.literal("optional 原理图专有资源已存在，拒绝覆盖"));
        } catch (IOException failure) {
            throw new AssertionError("准备 optional 轮询目录失败", failure);
        }

        GameTestCleanup.register(helper, () -> cleanup(runtime, projectId, placements, recovery, schematic));
        try {
            // 先完整写专有 NBT，再发布可信清单；生产 discovery 每秒自行发现并解析。
            FoundationLitematicFixtures.writeSchematic(schematic, Blocks.STONE, 4);
            Files.writeString(placements, "{\"placements\":[{\"id\":\"" + projectId
                    + "\",\"hash\":\"" + hash
                    + "\",\"display_name\":\"Optional polling\""
                    + ",\"owner\":{\"name\":\"Player0\"}}]}");
        } catch (IOException failure) {
            throw new AssertionError("写入 optional 真实 placements/NBT 夹具失败", failure);
        }

        AtomicReference<CompletableFuture<Optional<ProjectSnapshot>>> read = new AtomicReference<>();
        AtomicReference<ProjectSnapshot> imported = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger queryDelay = new java.util.concurrent.atomic.AtomicInteger();
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
        GameTestSequence sequence = helper.startSequence();
        sequence.thenWaitUntil(() -> {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("真实生产轮询 10 秒仍未入库");
            }
            if (imported.get() != null) return;
            CompletableFuture<Optional<ProjectSnapshot>> pending = read.get();
            if (pending == null) {
                if (queryDelay.getAndIncrement() % QUERY_INTERVAL_TICKS != 0) {
                    throw helper.assertionException(Component.literal("等待下一次限频 SQLite 查询"));
                }
                read.set(runtime.store().findProject(projectId));
                throw helper.assertionException(Component.literal("等待生产 placements 轮询"));
            }
            if (!pending.isDone()) {
                throw helper.assertionException(Component.literal("等待异步 SQLite 读取，不阻塞服务端 tick"));
            }
            final Optional<ProjectSnapshot> snapshot;
            try {
                snapshot = pending.getNow(null);
            } catch (CompletionException failure) {
                throw new AssertionError("optional 轮询后的 SQLite 读取失败", failure.getCause());
            }
            read.set(null);
            if (snapshot == null) throw new AssertionError("SQLite 读取返回了 null Optional");
            if (snapshot.isPresent()) {
                imported.set(snapshot.get());
                return;
            }
            throw helper.assertionException(Component.literal("真实 NBT 尚未由生产轮询入库"));
        });
        sequence.thenExecute(() -> {
            ProjectSnapshot snapshot = imported.get();
            helper.assertTrue(snapshot != null, Component.literal("生产轮询未得到项目快照"));
            helper.assertTrue(projectId.equals(snapshot.id()) && hash.equals(snapshot.hash()),
                    Component.literal("入库项目身份必须来自可信 placements 清单"));
            helper.assertTrue("Optional polling".equals(snapshot.name()),
                    Component.literal("入库显示名必须来自可信 placements 清单"));
            helper.assertTrue(snapshot.materials().size() == 1
                            && STONE.equals(snapshot.materials().get(0).itemId())
                            && snapshot.materials().get(0).required() == 4,
                    Component.literal("真实 .litematic 应在 SQLite 解码为 4 个 stone，实际 "
                            + snapshot.materials()));
            helper.assertTrue(runtime.interpretationId().equals(snapshot.interpretationId())
                            && runtime.isMaterialSnapshotCurrent(snapshot),
                    Component.literal("轮询入库材料必须对当前 Foundation 解释版本有效"));
        });
        sequence.thenSucceed();
    }

    private static void assertOptionalModsMissing(GameTestHelper helper) {
        for (String modId : OPTIONAL_MODS) {
            helper.assertTrue(!FabricLoader.getInstance().isModLoaded(modId),
                    Component.literal("缺可选依赖验收环境不得加载 " + modId));
        }
    }

    private static void cleanup(ServerRuntime runtime, String projectId, Path placements,
            Path recovery, Path schematic) {
        try {
            Files.deleteIfExists(placements);
            Files.deleteIfExists(recovery);
            Files.deleteIfExists(schematic);
        } catch (IOException failure) {
            throw new AssertionError("清理 optional 轮询专有文件失败", failure);
        }
        if (runtime.isOpen()) runtime.removeProject(projectId);
    }
}
