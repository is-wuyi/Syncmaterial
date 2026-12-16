package net.syncmaterial.syncmaterial.gametest.foundation;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.syncmaterial.syncmaterial.gametest.common.InventorySyncScenario;

/**
 * Foundation 真实背包同步：关闭材料列表后背包变化仍上报，清空后保留显式零观测。
 */
public final class FoundationInventorySyncClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        InventorySyncScenario.run(context);
    }
}
