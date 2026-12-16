package net.syncmaterial.syncmaterial.gametest.common;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.network.ProjectViewCommandC2SPacket;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntimeRegistry;

/**
 * 真实 Foundation 客户端/服务端背包同步场景（原 legacy InventorySyncClientGameTest 的中立化迁移）。
 *
 * <p>项目经真实 placements 发现导入；认领走协议 5 typed JOIN；关闭材料列表后背包变化仍须经真实
 * {@code InventoryWatcher -> InventoryUpdateC2SPacket -> FoundationNetworkAdapter -> 生产 store}
 * 上报。除拾取计数外还断言清空后的显式 0 观测：持久化行必须存在且为 0，而不是"没有行所以读 0"。</p>
 */
public final class InventorySyncScenario {
    private static final String ITEM = "minecraft:stone";
    private static final long REQUIRED = 64L;
    private static final int WAIT_TICKS = 400;

    private InventorySyncScenario() {}

    public static void run(ClientGameTestContext ctx) {
        try (var server = ctx.worldBuilder().createServer();
             var connection = server.connect()) {
            ctx.waitTicks(20);
            FoundationStoreFixture.Project project = FoundationStoreFixture.seedProject(
                    ctx, server, "inventory-sync", Blocks.STONE, REQUIRED);
            UUID playerId = playerId(server);
            openProject(ctx, project);
            claim(ctx, server, project, playerId);
            awaitClient(ctx, "项目打开后背包监听未启用", client -> InventoryWatcher.isWatching());

            // 关闭界面是原 bug 的触发点：HUD/背包监听的生命周期长于 GUI。
            closeScreen(ctx);
            if (ctx.computeOnClient(client -> SyncMaterialClient.getActiveMaterialList() == null)) {
                throw new AssertionError("关闭材料列表后 HUD 材料清单被清空");
            }
            if (!ctx.computeOnClient(client -> InventoryWatcher.isWatching())) {
                throw new AssertionError("关闭材料列表后背包监听被解除，背包变化将不再上报");
            }

            server.runCommand("give @a " + ITEM + " 4");
            Map<Integer, Long> picked = waitPersisted(ctx, server, project, playerId, 4L);
            long afterPickup = picked.getOrDefault(project.materialId(), -1L);
            if (afterPickup != 4L) {
                throw new AssertionError("关闭界面后拾取 4 个石头，服务端持久化应记录 4，实际为 " + afterPickup);
            }

            // 零观测必须是真实上报并落库的 0，而不是行缺失被读成 0。
            server.runCommand("clear @a " + ITEM);
            Map<Integer, Long> cleared = waitPersisted(ctx, server, project, playerId, 0L);
            if (!cleared.containsKey(project.materialId())) {
                throw new AssertionError("清空石头后服务端没有留下零观测行: " + cleared);
            }
            if (cleared.get(project.materialId()) != 0L) {
                throw new AssertionError("清空石头后服务端应记录 0，实际为 " + cleared.get(project.materialId()));
            }
            long online = FoundationStoreFixture.onlineCount(server, project, playerId);
            if (online != 0L) {
                throw new AssertionError("清空石头后在线权威背包观测应为 0，实际为 " + online);
            }

            FoundationStoreFixture.cleanup(server, project, null);
        } finally {
            closeScreen(ctx);
            ctx.runOnClient(client -> InventoryWatcher.clearContext());
        }
    }

    private static void openProject(ClientGameTestContext ctx, FoundationStoreFixture.Project project) {
        if (!ctx.computeOnClient(client -> SyncMaterialClient.requestMaterialList(project.id()))) {
            throw new AssertionError("协议5项目视图请求未被接受: " + project.id());
        }
        ctx.waitForScreen(GuiMaterialList.class);
        GuiMaterialList gui = ctx.computeOnClient(client ->
                (GuiMaterialList) ClientScreenAccess.currentScreen(client));
        awaitClient(ctx, "协议5真实项目进度/材料未交付: " + project.id(), client -> {
            if (ClientScreenAccess.currentScreen(client) != gui) return false;
            var list = gui.getMaterialList();
            return list.hasProjectProgress() && list.getMaterialsAll().stream().anyMatch(entry ->
                    entry.getDatabaseId() == project.materialId()
                            && entry.itemId().equals(project.itemId())
                            && entry.getCountTotal() == project.required());
        });
    }

    private static void claim(ClientGameTestContext ctx, TestDedicatedServerContext server,
            FoundationStoreFixture.Project project, UUID playerId) {
        long requestId = ctx.computeOnClient(client -> ProjectViewClient.current()
                .orElseThrow(() -> new AssertionError("协议5客户端视图未建立"))
                .join(project.id(), project.materialId(), List.of(
                        new ProjectViewCommandC2SPacket.InventoryCount(project.materialId(), 0L))));
        if (requestId <= 0L) throw new AssertionError("协议5 typed 认领请求未发出");
        awaitServer(ctx, server, "协议5 typed 认领未落库", instance -> {
            ServerRuntime runtime = ServerRuntimeRegistry.get(instance);
            return runtime != null && runtime.store().claims(project.id()).join().stream()
                    .anyMatch(claim -> claim.materialId() == project.materialId()
                            && claim.player().uuid().equals(playerId));
        });
    }

    private static UUID playerId(TestDedicatedServerContext server) {
        return server.computeOnServer(instance -> {
            ServerPlayer player = instance.getPlayerList().getPlayerByName(FoundationStoreFixture.OWNER_NAME);
            if (player == null) throw new AssertionError("测试玩家不在线");
            return player.getUUID();
        });
    }

    private static Map<Integer, Long> waitPersisted(ClientGameTestContext ctx,
            TestDedicatedServerContext server, FoundationStoreFixture.Project project,
            UUID playerId, long expected) {
        Map<Integer, Long> last = Map.of();
        for (int elapsed = 0; elapsed <= WAIT_TICKS; elapsed += 5) {
            last = FoundationStoreFixture.persistedInventory(server, project, playerId);
            if (last.getOrDefault(project.materialId(), -1L) == expected) return last;
            if (elapsed == WAIT_TICKS) break;
            ctx.waitTicks(5);
        }
        return last;
    }

    private static void awaitClient(ClientGameTestContext ctx, String message,
            java.util.function.Predicate<Minecraft> condition) {
        for (int elapsed = 0; elapsed <= WAIT_TICKS; elapsed += 5) {
            if (Boolean.TRUE.equals(ctx.computeOnClient(condition::test))) return;
            if (elapsed == WAIT_TICKS) break;
            ctx.waitTicks(5);
        }
        throw new AssertionError(message);
    }

    private static void awaitServer(ClientGameTestContext ctx, TestDedicatedServerContext server,
            String message, java.util.function.Predicate<net.minecraft.server.MinecraftServer> condition) {
        for (int elapsed = 0; elapsed <= WAIT_TICKS; elapsed += 5) {
            if (Boolean.TRUE.equals(server.computeOnServer(condition::test))) return;
            if (elapsed == WAIT_TICKS) break;
            ctx.waitTicks(5);
        }
        throw new AssertionError(message);
    }

    private static void closeScreen(ClientGameTestContext ctx) {
        ctx.runOnClient(client -> {
            if (ClientScreenAccess.currentScreen(client) instanceof GuiMaterialList gui) gui.closeGui(false);
            else ClientScreenAccess.showScreen(client, null);
        });
    }
}
