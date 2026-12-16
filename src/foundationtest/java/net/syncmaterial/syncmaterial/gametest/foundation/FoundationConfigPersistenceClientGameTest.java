package net.syncmaterial.syncmaterial.gametest.foundation;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.syncmaterial.syncmaterial.gametest.common.ConfigPersistenceScenario;

/**
 * Foundation 运行下的配置持久化往返，中立于后端且不污染其他测试。
 */
public final class FoundationConfigPersistenceClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        ConfigPersistenceScenario.run(context);
    }
}
