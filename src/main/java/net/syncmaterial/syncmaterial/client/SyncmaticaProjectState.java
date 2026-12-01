package net.syncmaterial.syncmaterial.client;

/** Current-project presentation shared by Syncmatica rows and focused tests. */
public final class SyncmaticaProjectState {
    private SyncmaticaProjectState() {}

    public static boolean isCurrentProject(String projectId) {
        var active = SyncMaterialClient.getActiveMaterialList();
        return active != null && projectId != null && projectId.equals(active.getSchematicId());
    }
}
