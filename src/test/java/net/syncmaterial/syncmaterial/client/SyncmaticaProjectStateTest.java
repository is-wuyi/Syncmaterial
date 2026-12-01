package net.syncmaterial.syncmaterial.client;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import net.syncmaterial.syncmaterial.client.gui.SyncMaterialList;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class SyncmaticaProjectStateTest {
    @Test
    void currentProjectBadgeMatchesOnlyActiveProject() {
        SyncMaterialList active = mock(SyncMaterialList.class);
        when(active.getSchematicId()).thenReturn("project-a");
        try (MockedStatic<SyncMaterialClient> client = org.mockito.Mockito.mockStatic(SyncMaterialClient.class)) {
            client.when(SyncMaterialClient::getActiveMaterialList).thenReturn(active);

            assertTrue(SyncmaticaProjectState.isCurrentProject("project-a"));
            assertFalse(SyncmaticaProjectState.isCurrentProject("project-b"));
            assertFalse(SyncmaticaProjectState.isCurrentProject(null));
        }
    }
}
