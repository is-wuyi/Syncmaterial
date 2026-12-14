package net.syncmaterial.syncmaterial.gametest;

import net.syncmaterial.syncmaterial.server.CollaborationManager;
import net.syncmaterial.syncmaterial.server.SchematicDatabase;
import net.syncmaterial.syncmaterial.server.StagingAreaManager;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;

/** Legacy-only database facade for tests, bound to the sole open test-server context. */
public final class LegacyDatabaseFixture {
    private LegacyDatabaseFixture() {}

    public static SchematicDatabase database() {
        LegacyServerContext owner = LegacyServerRegistry.onlyOpenContext();
        return owner == null ? null : owner.database();
    }

    public static StagingAreaManager staging() {
        LegacyServerContext owner = LegacyServerRegistry.onlyOpenContext();
        return owner == null ? null : owner.staging();
    }

    public static CollaborationManager collaboration() {
        LegacyServerContext owner = LegacyServerRegistry.onlyOpenContext();
        return owner == null ? null : owner.collaboration();
    }
}
