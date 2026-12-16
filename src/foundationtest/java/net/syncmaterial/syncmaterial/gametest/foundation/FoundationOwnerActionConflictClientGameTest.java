package net.syncmaterial.syncmaterial.gametest.foundation;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.TeamAction;
import net.syncmaterial.syncmaterial.core.TeamOutcome;
import net.syncmaterial.syncmaterial.core.TeamState;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.gametest.foundation.FoundationTeamClientTestSupport.Bot;
import net.syncmaterial.syncmaterial.server.runtime.ServerRuntime;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationTeamClientTestSupport.*;

/** Transfer, stale-owner denial, and concurrent deputy writes use the real team writer. */
public final class FoundationOwnerActionConflictClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        FoundationStoreFixture.Project project = null;
        Bot newOwnerConnection = null;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (var server = context.worldBuilder().createServer();
             var connection = server.connect()) {
            if (connection == null) throw new AssertionError("真实客户端连接未建立");
            try {
                project = seed(context, server, "owner-conflict");
                ServerRuntime runtime = runtime(server);
                PlayerIdentity oldOwner = owner(server, project);
                newOwnerConnection = Bot.spawn(server, "FNewOwner", project);
                PlayerIdentity newOwner = newOwnerConnection.identity();
                PlayerIdentity deputyA = new PlayerIdentity(UUID.randomUUID(), "FDeputyA");
                PlayerIdentity deputyB = new PlayerIdentity(UUID.randomUUID(), "FDeputyB");
                PlayerIdentity raceTarget = new PlayerIdentity(UUID.randomUUID(), "FRaceTarget");
                runtime.teams().reconcile(newOwner).join();
                runtime.teams().reconcile(deputyA).join();
                runtime.teams().reconcile(deputyB).join();
                runtime.teams().reconcile(raceTarget).join();
                AtomicLong requests = new AtomicLong();

                TeamOutcome transferred = team(runtime, project, requests.incrementAndGet(),
                        TeamAction.TRANSFER, oldOwner, List.of(), List.of(newOwner));
                if (!transferred.success() || transferred.changedCount() != 1) {
                    throw new AssertionError("真实负责人转让未提交: " + transferred);
                }
                TeamState afterTransfer = FoundationStoreFixture.teamState(server, project);
                if (!sameIdentity(afterTransfer.owner(), newOwner) || afterTransfer.isOwner(oldOwner)) {
                    throw new AssertionError("转让后旧负责人仍保留权限或新负责人身份错误: " + afterTransfer);
                }

                TeamOutcome staleOwner = team(runtime, project, requests.incrementAndGet(),
                        TeamAction.ADD_DEPUTY, oldOwner, List.of(), List.of(deputyA));
                if (staleOwner.success() || staleOwner.status() != TeamOutcome.Status.DENIED
                        || !FoundationStoreFixture.teamState(server, project).deputies().isEmpty()) {
                    throw new AssertionError("旧负责人转让后仍能添加副负责人: " + staleOwner);
                }

                TeamOutcome addedA = team(runtime, project, requests.incrementAndGet(),
                        TeamAction.ADD_DEPUTY, newOwner, List.of(), List.of(deputyA));
                TeamOutcome addedB = team(runtime, project, requests.incrementAndGet(),
                        TeamAction.ADD_DEPUTY, newOwner, List.of(), List.of(deputyB));
                if (!addedA.success() || !addedB.success()) {
                    throw new AssertionError("新负责人无法添加副负责人");
                }
                TeamState twoDeputies = FoundationStoreFixture.teamState(server, project);
                if (twoDeputies.deputies().size() != 2
                        || twoDeputies.deputies().stream().noneMatch(value -> sameIdentity(value, deputyA))
                        || twoDeputies.deputies().stream().noneMatch(value -> sameIdentity(value, deputyB))) {
                    throw new AssertionError("两个副负责人未按身份提交: " + twoDeputies);
                }

                final FoundationStoreFixture.Project current = project;
                Future<?> add = pool.submit(() -> {
                    for (int iteration = 0; iteration < 50; iteration++) {
                        TeamOutcome outcome = team(runtime, current, requests.incrementAndGet(),
                                TeamAction.ADD_DEPUTY, newOwner, List.of(), List.of(raceTarget));
                        if (!outcome.success()) throw new AssertionError("并发 ADD_DEPUTY 失败: " + outcome);
                    }
                });
                Future<?> remove = pool.submit(() -> {
                    for (int iteration = 0; iteration < 50; iteration++) {
                        TeamOutcome outcome = team(runtime, current, requests.incrementAndGet(),
                                TeamAction.REMOVE_DEPUTY, newOwner, List.of(), List.of(raceTarget));
                        if (!outcome.success()) throw new AssertionError("并发 REMOVE_DEPUTY 失败: " + outcome);
                    }
                });
                try {
                    add.get();
                    remove.get();
                } catch (Exception failure) {
                    throw new AssertionError("并发负责人写操作异常", failure);
                }

                TeamState finalState = FoundationStoreFixture.teamState(server, project);
                long raceCount = finalState.deputies().stream()
                        .filter(value -> sameIdentity(value, raceTarget)).count();
                if (raceCount > 1 || finalState.deputies().size() != 2 + raceCount
                        || finalState.deputies().stream().map(PlayerIdentity::uuid).distinct().count()
                        != finalState.deputies().size()) {
                    throw new AssertionError("并发负责人写入产生重复或伤及既有副负责人: " + finalState);
                }
                if (finalState.deputies().stream().noneMatch(value -> sameIdentity(value, deputyA))
                        || finalState.deputies().stream().noneMatch(value -> sameIdentity(value, deputyB))) {
                    throw new AssertionError("并发变更误删了既有副负责人: " + finalState);
                }
            } finally {
                if (newOwnerConnection != null) newOwnerConnection.close();
                cleanup(server, project);
            }
        } finally {
            pool.shutdownNow();
            resetClient(context);
        }
    }
}
