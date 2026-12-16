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
}
