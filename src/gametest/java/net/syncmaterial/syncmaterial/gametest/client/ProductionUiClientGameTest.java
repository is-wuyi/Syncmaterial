package net.syncmaterial.syncmaterial.gametest.client;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.syncmaterial.syncmaterial.gametest.common.ProductionUiScenario;

/** Legacy production-UI evidence: the original eight-language, 26-screenshot suite. */
public final class ProductionUiClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        new ProductionUiScenario().runLegacy(context);
    }
}
