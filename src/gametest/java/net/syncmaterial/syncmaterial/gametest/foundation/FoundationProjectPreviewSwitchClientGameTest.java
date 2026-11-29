package net.syncmaterial.syncmaterial.gametest.foundation;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.syncmaterial.syncmaterial.gametest.client.ProjectPreviewSwitchClientGameTest;

/** Runs the same real two-project preview contract against the isolated Foundation runtime. */
public final class FoundationProjectPreviewSwitchClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        ProjectPreviewSwitchClientGameTest.runScenario(context);
    }
}
