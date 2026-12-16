package net.syncmaterial.syncmaterial.gametest.foundation;

import java.util.UUID;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.TeamManagementClient;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.core.PlayerIdentity;
import net.syncmaterial.syncmaterial.core.ProjectViewAction;
import net.syncmaterial.syncmaterial.gametest.common.ClientTestInput;
import net.syncmaterial.syncmaterial.gametest.common.FoundationStoreFixture;
import net.syncmaterial.syncmaterial.gametest.foundation.FoundationTeamClientTestSupport.ViewRef;

import static net.syncmaterial.syncmaterial.gametest.foundation.FoundationTeamClientTestSupport.*;

/** Real JOIN/LEAVE buttons, stale replies, and deletion-driven typed unsubscription. */
public final class FoundationLeaveAndUnsubscribeClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        FoundationStoreFixture.Project project = null;
        try (var server = context.worldBuilder().createServer();
             var connection = server.connect()) {
            if (connection == null) throw new AssertionError("真实客户端连接未建立");
            try {
                project = seed(context, server, "leave-unsubscribe");
                GuiMaterialList gui = openMaterialList(context, project);
                PlayerIdentity player = owner(server, project);
                ViewRef view = view(server, project, player.uuid());
                if (view == null) {
                    throw new AssertionError("材料列表打开后没有真实 MATERIALS 订阅视图");
                }
                long staleRequest = context.computeOnClient(client ->
                        TeamManagementClient.allocateProjectViewRequestId());

                ClientTestInput.pressMaterialRowButton(context, gui, project.materialId(),
                        "syncmaterial.gui.button.join_collaboration");
                assertPending(context, gui, project, true, "JOIN");
                injectStaleOperation(context, project, view, staleRequest, ProjectViewAction.JOIN);
                assertPending(context, gui, project, true, "JOIN 收到迟到回包后");
                ClientTestInput.releaseLeftMouse(context);
                final FoundationStoreFixture.Project current = project;
                await(context, "真实 JOIN 收敛", () -> claimCount(server, current, player) == 1
                        && hasParticipant(context, gui, current.materialId(), player.name()));
                if (claimCount(server, project, player) != 1
                        || totalClaimCount(server, project) != 1) {
                    throw new AssertionError("JOIN 控制组未在 Foundation 存储恰好提交一次");
                }

                ClientTestInput.pressMaterialRowButton(context, gui, project.materialId(),
                        "syncmaterial.gui.button.leave_collaboration");
                assertPending(context, gui, project, true, "LEAVE");
                injectStaleOperation(context, project, view, staleRequest, ProjectViewAction.LEAVE);
                assertPending(context, gui, project, true, "LEAVE 收到迟到回包后");
                ClientTestInput.releaseLeftMouse(context);
                await(context, "主动 LEAVE 清空权威认领和参与者", () ->
                        claimCount(server, current, player) == 0
                                && totalClaimCount(server, current) == 0
                                && participantCount(context, gui, current.materialId()) == 0
                                && context.computeOnClient(client ->
                                !entry(gui, current.materialId()).isCurrentPlayerClaimed()));

                UUID playerId = player.uuid();
                context.runOnClient(client -> SyncMaterialClient.clearActiveSchematic(current.id()));
                await(context, "删除清理回收全部客户端订阅", () ->
                        unsubscribed(server, current, playerId));
                injectStaleOperation(context, current, view, staleRequest, ProjectViewAction.JOIN);
                if (!unsubscribed(server, current, playerId)) {
                    throw new AssertionError("删除后的迟到 typed 回包复活了订阅");
                }
                if (!context.computeOnClient(client -> ClientScreenAccess.currentScreen(client) == null)) {
                    throw new AssertionError("删除后的迟到 typed 回包重新打开了材料列表");
                }
            } finally {
                cleanup(server, project);
            }
        } finally {
            ClientTestInput.releaseLeftMouse(context);
            resetClient(context);
        }
    }

    private static void assertPending(ClientGameTestContext context, GuiMaterialList gui,
            FoundationStoreFixture.Project project, boolean expected, String phase) {
        boolean pending = context.computeOnClient(client ->
                gui.getMaterialList().isClaimPending(project.materialId()));
        if (pending != expected) {
            throw new AssertionError(phase + " 的认领意图状态错误: pending=" + pending);
        }
    }
}
