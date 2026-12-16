package net.syncmaterial.syncmaterial.gametest.foundation;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.syncmaterial.syncmaterial.gametest.common.DisconnectCleanupScenario;

/**
 * Foundation 真实断线清理：全部按服务器隔离的客户端状态清空，重连产生新连接代次。
 */
public final class FoundationDisconnectCleanupClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        DisconnectCleanupScenario.run(context);
    }
}
