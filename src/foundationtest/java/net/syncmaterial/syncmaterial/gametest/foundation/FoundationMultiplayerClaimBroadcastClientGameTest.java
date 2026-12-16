package net.syncmaterial.syncmaterial.gametest.foundation;

import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.core.TeamOutcome;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.gametest.foundation.FoundationTeamClientTestSupport.Bot;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationTeamClientTestSupport.*;

/** Pure observer and a second real connection both receive the same committed claim. */
public final class FoundationMultiplayerClaimBroadcastClientGameTest implements FabricClientGameTest {
    private static final String BOT_NAME = "FClaimBot";

    @Override
    public void runTest(ClientGameTestContext context) {
        FoundationStoreFixture.Project project = null;
        Bot bot = null;
        try (var server = context.worldBuilder().createServer();
             var connection = server.connect()) {
            if (connection == null) throw new AssertionError("真实客户端连接未建立");
            try {
                project = seed(context, server, "claim-broadcast");
                GuiMaterialList observer = openMaterialList(context, project);
                if (participantCount(context, observer, project.materialId()) != 0) {
                    throw new AssertionError("纯旁观者初始快照不应包含认领者");
                }
                bot = Bot.spawn(server, BOT_NAME, project);
                if (!bot.isOnline()) {
                    throw new AssertionError("认领假人未进入真实服务端玩家列表");
                }
                runtime(server).teams().reconcile(bot.identity()).join();
                TeamOutcome assigned = FoundationStoreFixture.assign(server, project,
                        List.of(project.materialId()), BOT_NAME);
                if (!assigned.success() || assigned.changedCount() != 1) {
                    throw new AssertionError("生产 ASSIGN 未提交恰好一次认领: " + assigned);
                }

                final FoundationStoreFixture.Project current = project;
                final GuiMaterialList list = observer;
                final Bot receiver = bot;
                await(context, "旁观者收到另一连接的认领广播", () ->
                        hasParticipant(context, list, current.materialId(), BOT_NAME));
                await(context, "另一连接收到完整 typed 认领广播", () ->
                        receiver.latestParticipantCount(current.materialId()) == 1);
                if (!hasParticipant(context, observer, project.materialId(), BOT_NAME)) {
                    throw new AssertionError("旁观者列表缺少另一连接的认领者");
                }
                if (claimCount(server, project, bot.identity()) != 1
                        || totalClaimCount(server, project) != 1) {
                    throw new AssertionError("认领存储必须恰好只有假人的一条记录");
                }
            } finally {
                if (bot != null) bot.close();
                cleanup(server, project);
            }
        } finally {
            resetClient(context);
        }
    }

}
