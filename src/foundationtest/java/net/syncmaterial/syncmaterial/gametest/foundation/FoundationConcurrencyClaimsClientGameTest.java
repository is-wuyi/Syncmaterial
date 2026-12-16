package net.syncmaterial.syncmaterial.gametest.foundation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.ProjectViewAction;
import net.syncmaterial.syncmaterial.core.TeamAction;
import net.syncmaterial.syncmaterial.core.TeamOutcome;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.gametest.foundation.FoundationTeamClientTestSupport.Bot;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationTeamClientTestSupport.*;

/** Concurrent production ASSIGN/KICK writes retain unique claims and complete broadcasts. */
public final class FoundationConcurrencyClaimsClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        FoundationStoreFixture.Project project = null;
        Bot botA = null;
        Bot botB = null;
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try (var server = context.worldBuilder().createServer();
             var connection = server.connect()) {
            if (connection == null) throw new AssertionError("真实客户端连接未建立");
            try {
                project = seed(context, server, "concurrent-claims");
                GuiMaterialList observer = openMaterialList(context, project);
                botA = Bot.spawn(server, "FClaimA", project);
                botB = Bot.spawn(server, "FClaimB", project);
                ServerRuntime runtime = runtime(server);
                runtime.teams().reconcile(botA.identity()).join();
                runtime.teams().reconcile(botB.identity()).join();
                PlayerIdentity owner = owner(server, project);
                AtomicLong requests = new AtomicLong();

                List<Future<?>> joins = new ArrayList<>();
                for (int thread = 0; thread < 4; thread++) {
                    final Bot target = thread % 2 == 0 ? botA : botB;
                    final FoundationStoreFixture.Project current = project;
                    joins.add(pool.submit(() -> {
                        for (int iteration = 0; iteration < 40; iteration++) {
                            TeamOutcome outcome = team(runtime, current, requests.incrementAndGet(),
                                    TeamAction.ASSIGN, owner, List.of(current.materialId()),
                                    List.of(target.identity()));
                            if (!outcome.success()) {
                                throw new AssertionError("并发生产 ASSIGN 被拒绝: " + outcome);
                            }
                        }
                    }));
                }
                awaitFutures(joins, "并发 ASSIGN");
                if (claimCount(server, project, botA.identity()) != 1
                        || claimCount(server, project, botB.identity()) != 1
                        || totalClaimCount(server, project) != 2) {
                    throw new AssertionError("四线程重复 ASSIGN 后每个身份必须恰好一条 claim");
                }

                final Bot raceTarget = botA;
                final FoundationStoreFixture.Project current = project;
                Future<?> add = pool.submit(() -> {
                    for (int iteration = 0; iteration < 30; iteration++) {
                        team(runtime, current, requests.incrementAndGet(), TeamAction.ASSIGN, owner,
                                List.of(current.materialId()), List.of(raceTarget.identity()));
                    }
                });
                Future<?> remove = pool.submit(() -> {
                    for (int iteration = 0; iteration < 30; iteration++) {
                        team(runtime, current, requests.incrementAndGet(), TeamAction.KICK, owner,
                                List.of(current.materialId()), List.of(raceTarget.identity()));
                    }
                });
                awaitFutures(List.of(add, remove), "交错 ASSIGN/KICK");
                if (claimCount(server, project, botA.identity()) > 1
                        || claimCount(server, project, botB.identity()) != 1) {
                    throw new AssertionError("交错生产写入产生重复 claim 或影响另一身份");
                }

                TeamOutcome flattened = team(runtime, project, requests.incrementAndGet(),
                        TeamAction.ASSIGN, owner, List.of(project.materialId()), List.of(botA.identity()));
                if (!flattened.success()) throw new AssertionError("放平 ASSIGN 失败: " + flattened);
                final GuiMaterialList list = observer;
                final Bot first = botA;
                final Bot second = botB;
                await(context, "两个连接与旁观者都收到两名参与者", () ->
                        first.latestParticipantCount(current.materialId()) == 2
                                && second.latestParticipantCount(current.materialId()) == 2
                                && participantCount(context, list, current.materialId()) == 2);
                if (totalClaimCount(server, project) != 2) {
                    throw new AssertionError("广播放平后必须恰好保留两名认领者");
                }
                runNetworkJoinLeavePhase(context, server, project, observer, botA, botB, requests, pool);
            } finally {
                if (botA != null) botA.close();
                if (botB != null) botB.close();
                cleanup(server, project);
            }
        } finally {
            pool.shutdownNow();
            resetClient(context);
        }
    }

    private static void awaitFutures(List<Future<?>> futures, String phase) {
        try {
            for (Future<?> future : futures) future.get();
        } catch (Exception failure) {
            throw new AssertionError(phase + " 的生产写操作异常", failure);
        }
    }

    /** Real C2S JOIN/LEAVE traffic, not another ASSIGN/KICK or direct service stage. */
    private static void runNetworkJoinLeavePhase(ClientGameTestContext context,
            net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext server,
            FoundationStoreFixture.Project project, GuiMaterialList observer, Bot first, Bot second,
            AtomicLong requests, ExecutorService pool) {
        long resetA = requests.incrementAndGet();
        long resetB = requests.incrementAndGet();
        first.sendCollaboration(ProjectViewAction.LEAVE, resetA, project.materialId());
        second.sendCollaboration(ProjectViewAction.LEAVE, resetB, project.materialId());
        await(context, "网络 LEAVE 清空并发阶段前置成员", () ->
                first.operationSucceeded(resetA) && second.operationSucceeded(resetB)
                        && totalClaimCount(server, project) == 0
                        && !FoundationStoreFixture.persistedInventory(server, project, first.playerId())
                        .containsKey(project.materialId())
                        && !FoundationStoreFixture.persistedInventory(server, project, second.playerId())
                        .containsKey(project.materialId())
                        && FoundationStoreFixture.onlineCount(server, project, first.playerId()) == 0
                        && FoundationStoreFixture.onlineCount(server, project, second.playerId()) == 0);
        await(context, "网络 LEAVE 后旁观者与两连接进度一致为空", () ->
                first.latestParticipantCount(project.materialId()) == 0
                        && second.latestParticipantCount(project.materialId()) == 0
                        && participantCount(context, observer, project.materialId()) == 0);

        List<Long> joinA = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Long> joinB = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Future<?>> joins = new ArrayList<>();
        for (int thread = 0; thread < 4; thread++) {
            final Bot target = thread % 2 == 0 ? first : second;
            final List<Long> operations = thread % 2 == 0 ? joinA : joinB;
            joins.add(pool.submit(() -> {
                for (int iteration = 0; iteration < 40; iteration++) {
                    long requestId = requests.incrementAndGet();
                    operations.add(requestId);
                    target.sendCollaboration(ProjectViewAction.JOIN, requestId, project.materialId());
                }
            }));
        }
        awaitFutures(joins, "真实网络并发 JOIN");
        await(context, "真实网络 JOIN 全部产生已处理回包", () ->
                first.operationsSettled(joinA) && second.operationsSettled(joinB));
        if (claimCount(server, project, first.identity()) != 1
                || claimCount(server, project, second.identity()) != 1
                || totalClaimCount(server, project) != 2) {
            throw new AssertionError("真实网络并发 JOIN 后每个连接必须恰好一条 claim");
        }

        List<Long> mixed = new ArrayList<>();
        List<Long> mixedAdds = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Long> mixedRemoves = java.util.Collections.synchronizedList(new ArrayList<>());
        Future<?> add = pool.submit(() -> {
            for (int iteration = 0; iteration < 30; iteration++) {
                long requestId = requests.incrementAndGet();
                mixedAdds.add(requestId);
                first.sendCollaboration(ProjectViewAction.JOIN, requestId, project.materialId());
            }
        });
        Future<?> remove = pool.submit(() -> {
            for (int iteration = 0; iteration < 30; iteration++) {
                long requestId = requests.incrementAndGet();
                mixedRemoves.add(requestId);
                first.sendCollaboration(ProjectViewAction.LEAVE, requestId, project.materialId());
            }
        });
        awaitFutures(List.of(add, remove), "真实网络交错 JOIN/LEAVE");
        mixed.addAll(mixedAdds);
        mixed.addAll(mixedRemoves);
        await(context, "真实网络交错 JOIN/LEAVE 全部产生已处理回包", () ->
                first.operationsSettled(mixed));
        if (claimCount(server, project, first.identity()) > 1
                || claimCount(server, project, second.identity()) != 1) {
            throw new AssertionError("真实网络交错 JOIN/LEAVE 产生重复成员或影响另一连接");
        }

        long flattenA = requests.incrementAndGet();
        long flattenB = requests.incrementAndGet();
        first.sendCollaboration(ProjectViewAction.JOIN, flattenA, project.materialId());
        second.sendCollaboration(ProjectViewAction.JOIN, flattenB, project.materialId());
        await(context, "网络 JOIN 放平后三方进度均为两名参与者", () ->
                first.operationSucceeded(flattenA) && second.operationSucceeded(flattenB)
                        && totalClaimCount(server, project) == 2
                        && first.latestParticipantCount(project.materialId()) == 2
                        && second.latestParticipantCount(project.materialId()) == 2
                        && participantCount(context, observer, project.materialId()) == 2);

    }
}
