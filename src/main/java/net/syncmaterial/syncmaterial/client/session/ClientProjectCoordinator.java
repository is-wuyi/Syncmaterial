package net.syncmaterial.syncmaterial.client.session;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import fi.dy.masa.malilib.gui.GuiBase;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.syncmaterial.syncmaterial.api.MaterialEntry;
import net.syncmaterial.syncmaterial.client.ClientProjectViewStore;
import net.syncmaterial.syncmaterial.client.ClientScreenAccess;
import net.syncmaterial.syncmaterial.client.InventoryScanner;
import net.syncmaterial.syncmaterial.client.InventoryWatcher;
import net.syncmaterial.syncmaterial.client.gui.MaterialListUtils;
import net.syncmaterial.syncmaterial.client.ProjectInterestLeases;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.TeamManagementClient;
import net.syncmaterial.syncmaterial.client.gui.CollaborationResultLabels;
import net.syncmaterial.syncmaterial.client.gui.EditorResponseRouter;
import net.syncmaterial.syncmaterial.client.gui.GuiMaterialList;
import net.syncmaterial.syncmaterial.client.gui.StagingAreaSelector;
import net.syncmaterial.syncmaterial.client.gui.SyncMaterialList;
import net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer;
import net.syncmaterial.syncmaterial.core.AreaDefinition;
import net.syncmaterial.syncmaterial.core.AreaKind;
import net.syncmaterial.syncmaterial.core.ProjectViewAction;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.network.ClientProtocolState;
import net.syncmaterial.syncmaterial.network.ProjectViewS2CPacket;
import net.syncmaterial.syncmaterial.network.ProtocolVersion;

/** Owns one session's active project projection and its screen-independent consumers. */
public final class ClientProjectCoordinator {
    private final ClientConnectionSession session;
    private final ProjectViewClient view;
    private final ClientScreenBindings screenBindings;
    private SyncMaterialList model;
    private GuiMaterialList materialScreen;
    private String requestedProject;
    private boolean legacyMainOwner;
    private String legacyOwnerName = "";
    private List<String> legacyDeputyOwners = List.of();
    private SyncMaterialList previewModel;
    private GuiMaterialList previewScreen;
    private String previewRequested;
    private String autoPromoteProject;
    private boolean previewLegacyMainOwner;
    private String previewLegacyOwnerName = "";
    private List<String> previewLegacyDeputyOwners = List.of();
    private long previewCatalogRevision = -1;
    /** Last preview close, consumed by a deletion notification for the same project. */
    private String pendingPreviewCloseProject;
    private String pendingPreviewCloseTitle;
    private boolean pendingPreviewCloseLoaded;
    private boolean closed;

    public ClientProjectCoordinator(ClientConnectionSession session) {
        this.session = Objects.requireNonNull(session, "session");
        this.view = session.projectView();
        this.screenBindings = session.screenBindings();
        this.view.setOpenedListener(this::opened);
        this.view.setStateListener(this::state);
        this.view.setActiveProjectListener(this::projectAccepted);
        this.view.setOperationListener(this::operation);
        this.view.setOperationTimeoutListener(this::operationTimeout);
        this.view.setPreviewOpenedListener(this::previewOpened);
        this.view.setPreviewClosedListener(this::previewClosed);
        this.view.setPreviewFailedListener(this::previewFailed);
        this.view.setDeletionListener(scope -> {
            if (scope.isProject()) this.deleted(scope.projectId());
            else this.globalDeleted();
        });
    }

    public SyncMaterialList materialList() {
        return this.model;
    }

    public GuiMaterialList materialScreen() {
        return this.materialScreen;
    }

    public SyncMaterialList previewMaterialList() {
        return this.previewModel;
    }

    public GuiMaterialList previewScreen() {
        return this.previewScreen;
    }

    /** A material request is a UI intent; project data itself survives closing that UI. */
    public boolean requestMaterialList(String projectId) {
        return requestMaterialList(projectId, false);
    }

    private boolean requestMaterialList(String projectId, boolean explicitPromotion) {
        if (!this.session.isOpen() || this.closed || projectId == null || projectId.isBlank()) {
            return false;
        }
        if (!explicitPromotion) this.autoPromoteProject = null;
        String activeProject = activeProjectId();
        if (projectId.equals(activeProject)) {
            this.closePreview(false);
            this.requestedProject = projectId;
            model(projectId, projectId);
            showMaterialScreen();
            return true;
        }
        if (activeProject != null) {
            if (!projectId.equals(this.previewRequested)) {
                if (explicitPromotion) discardPreview(true, false);
                else closePreview(false);
                clearPendingPreviewClose();
            }
            this.previewRequested = projectId;
            if (this.previewModel != null && projectId.equals(this.previewModel.getSchematicId())) {
                showPreviewScreen();
                return true;
            }
            if (supportsViews()) {
                long request = this.view.openPreview(projectId, ProjectInterestLeases.BASE_MASK);
                // Opening another preview may close the previous one; that is not a deletion.
                clearPendingPreviewClose();
                return request > 0;
            }
            this.session.sendPacket(
                    new net.syncmaterial.syncmaterial.network.MaterialStatsRequestC2SPacket(projectId));
            return true;
        }
        this.requestedProject = projectId;
        if (supportsViews()) {
            return this.view.openProject(projectId, ProjectInterestLeases.BASE_MASK) > 0;
        }
        this.session.sendPacket(
                new net.syncmaterial.syncmaterial.network.MaterialStatsRequestC2SPacket(projectId));
        return true;
    }

    /** Explicit user intent shared by the Syncmatica pin and the preview footer button. */
    public boolean promoteToCurrentProject(String projectId) {
        if (!this.session.isOpen() || this.closed || projectId == null || projectId.isBlank()) return false;
        if (projectId.equals(activeProjectId())) {
            // Choosing the already-current project cancels any older pending pin/preview intent.
            closePreview(false);
            model(projectId, projectId);
            showMaterialScreen();
            return true;
        }
        if (this.previewModel != null && projectId.equals(this.previewModel.getSchematicId())) {
            return promotePreview();
        }
        this.autoPromoteProject = projectId;
        if (!requestMaterialList(projectId, true)) {
            this.autoPromoteProject = null;
            return false;
        }
        return true;
    }

    private String activeProjectId() {
        SyncMaterialList active = materialList();
        if (active != null) return active.getSchematicId();
        return this.view.projectStore().map(ClientProjectViewStore::scope)
                .filter(ProjectViewScope::isProject).map(ProjectViewScope::projectId).orElse(null);
    }

    /** A frozen legacy response is accepted only when the peer lacks protocol 5. */
    public void acceptLegacyMaterialList(String projectId, String name, List<MaterialEntry> materials,
            boolean owner, boolean mainOwner, String ownerName, List<String> deputies,
            boolean allowSelfClaim) {
        if (supportsViews()) return;
        // A late response for the previous browse intent must not replace a visible preview.
        if (this.previewRequested != null && !projectId.equals(this.previewRequested)) return;
        if (projectId.equals(this.previewRequested) && !projectId.equals(activeProjectId())) {
            presentLegacyPreview(projectId, name, materials, owner, mainOwner,
                    ownerName, deputies, allowSelfClaim);
            return;
        }
        presentMaterialList(projectId, name, materials, owner, mainOwner, ownerName, deputies, allowSelfClaim);
    }

    private void presentLegacyPreview(String projectId, String name, List<MaterialEntry> materials,
            boolean owner, boolean mainOwner, String ownerName, List<String> deputies,
            boolean allowSelfClaim) {
        SyncMaterialList next = new SyncMaterialList(projectId, name);
        next.bindSession(this.session);
        next.setIsOwner(owner || mainOwner);
        next.setAllowSelfClaim(allowSelfClaim);
        next.setMaterialEntries(materials);
        next.getHudRenderer().setShouldRender(false);
        this.previewLegacyMainOwner = mainOwner;
        this.previewLegacyOwnerName = ownerName == null ? "" : ownerName;
        this.previewLegacyDeputyOwners = deputies == null ? List.of() : List.copyOf(deputies);
        this.previewModel = next;
        this.previewCatalogRevision = -1;
        showPreviewScreen();
        if (projectId.equals(this.autoPromoteProject)) {
            this.autoPromoteProject = null;
            promotePreview();
        }
    }

    /** Trusted direct presentation for synthetic UI fixtures and local callers, never a packet route. */
    public void presentMaterialList(String projectId, String name, List<MaterialEntry> materials,
            boolean owner, boolean mainOwner, String ownerName, List<String> deputies,
            boolean allowSelfClaim) {
        if (!this.session.isOpen() || this.closed) return;
        SyncMaterialList previous = this.model;
        boolean replacing = previous != null && !previous.getSchematicId().equals(projectId);
        if (replacing) {
            if (supportsViews()) this.view.closeProject(true);
            else retireLegacyProject(previous.getSchematicId());
        }
        SyncMaterialList next = model(projectId, name);
        next.setIsOwner(owner || mainOwner);
        next.setAllowSelfClaim(allowSelfClaim);
        this.legacyMainOwner = mainOwner;
        this.legacyOwnerName = ownerName == null ? "" : ownerName;
        this.legacyDeputyOwners = deputies == null ? List.of() : List.copyOf(deputies);
        next.setMaterialEntries(materials);
        this.session.catalogRevision(-1);
        this.requestedProject = projectId;
        showMaterialScreen();
        syncInventory();
        if (replacing && !supportsViews() && this.session.pickup().isActive()) restoreLegacyPickup(projectId);
    }

    private void projectAccepted(String projectId) {
        if (this.closed || this.model != null && this.model.getSchematicId().equals(projectId)) return;
        // Initial OPEN has no old projection to retire; preserve caller-owned pickup/HUD state.
        if (this.model == null && this.previewModel == null) return;
        boolean pickup = this.session.pickup().isActive();
        boolean adoptPreview = this.previewModel != null
                && projectId.equals(this.previewModel.getSchematicId());
        closeMaterialScreen(this.materialScreen);
        if (this.model != null) this.model.clearBindings();
        this.model = null;
        this.session.catalogRevision(-1);
        InventoryWatcher.clearContext();
        this.session.pickup().clear();
        if (adoptPreview) {
            adoptPreview(projectId, pickup);
        } else {
            if (projectId.equals(this.requestedProject)) model(projectId, projectId);
            // Direct editor/project switches do not transfer the material GUI, but the
            // background pickup preference must match the lease restored by ProjectViewClient.
            this.session.pickup().setActive(pickup);
        }
    }

    private void opened(ProjectViewS2CPacket packet) {
        if (this.closed || !packet.scope().isProject() || packet.requestId() <= 0
                || !packet.scope().projectId().equals(this.requestedProject)) return;
        ProjectViewClient.ViewToken current = this.view.viewToken(packet.scope());
        if (current == null || current.viewId() != packet.viewId()
                || current.generation() != packet.generation()) return;
        String projectId = packet.scope().projectId();
        SyncMaterialList projection = model(projectId, projectId);
        this.view.projectStore().filter(store -> packet.scope().equals(store.scope()))
                .flatMap(ClientProjectViewStore::progress).ifPresent(progress -> {
                    if (projection.applyProjectProgress(progress)) this.syncInventory();
                });
        showMaterialScreen();
    }

    private void previewOpened(ProjectViewS2CPacket packet) {
        if (this.closed || !packet.scope().isProject()) return;
        String projectId = packet.scope().projectId();
        if (!projectId.equals(this.previewRequested) || projectId.equals(activeProjectId())) return;
        SyncMaterialList next = new SyncMaterialList(projectId, projectId);
        next.bindSession(this.session);
        next.getHudRenderer().setShouldRender(false);
        this.previewModel = next;
        this.previewCatalogRevision = -1;
        this.previewLegacyMainOwner = false;
        this.previewLegacyOwnerName = "";
        this.previewLegacyDeputyOwners = List.of();
        this.view.previewStore().filter(store -> packet.scope().equals(store.scope()))
                .flatMap(ClientProjectViewStore::progress).ifPresent(next::applyProjectProgress);
        showPreviewScreen();
        if (projectId.equals(this.autoPromoteProject)) {
            // A refresh may temporarily block promotion; reconcileScreen retries the same intent.
            promotePreview();
        }
    }

    public boolean promotePreview() {
        if (this.closed || this.previewModel == null) return false;
        String projectId = this.previewModel.getSchematicId();
        if (supportsViews()) {
            return this.view.promotePreview() && projectId.equals(activeProjectId());
        }
        String previous = activeProjectId();
        boolean pickup = this.session.pickup().isActive();
        if (previous != null && !previous.equals(projectId)) retireLegacyProject(previous);
        closeMaterialScreen(this.materialScreen);
        if (this.model != null) this.model.clearBindings();
        this.model = null;
        this.session.catalogRevision(-1);
        InventoryWatcher.clearContext();
        this.session.pickup().clear();
        adoptPreview(projectId, pickup);
        if (pickup && projectId.equals(activeProjectId())) restoreLegacyPickup(projectId);
        return projectId.equals(activeProjectId());
    }

    private void retireLegacyProject(String projectId) {
        this.session.sendPacket(new net.syncmaterial.syncmaterial.network.MaterialListCloseC2SPacket(projectId));
        this.session.sendPacket(new net.syncmaterial.syncmaterial.network.WarehouseContainerRequestC2SPacket(
                projectId, false));
    }

    private void restoreLegacyPickup(String projectId) {
        this.session.sendPacket(new net.syncmaterial.syncmaterial.network.WarehouseContainerRequestC2SPacket(
                projectId, true));
    }

    private void adoptPreview(String projectId, boolean pickup) {
        SyncMaterialList next = this.previewModel;
        if (next == null || !projectId.equals(next.getSchematicId())) return;
        if (this.previewScreen != null) this.previewScreen.suspendBinding();
        this.previewScreen = null;
        this.previewModel = null;
        this.previewRequested = null;
        this.autoPromoteProject = null;
        this.model = next;
        this.legacyMainOwner = this.previewLegacyMainOwner;
        this.legacyOwnerName = this.previewLegacyOwnerName;
        this.legacyDeputyOwners = this.previewLegacyDeputyOwners;
        this.previewLegacyMainOwner = false;
        this.previewLegacyOwnerName = "";
        this.previewLegacyDeputyOwners = List.of();
        next.bindSession(this.session);
        next.getHudRenderer().setShouldRender(this.session.hudVisible());
        this.session.catalogRevision(this.previewCatalogRevision);
        this.previewCatalogRevision = -1;
        this.requestedProject = projectId;
        StagingAreaRenderer.getInstance().activateProject(projectId);
        StagingAreaRenderer.getInstance().setSchematicName(projectId, next.getTitle());
        this.session.pickup().setActive(pickup);
        showMaterialScreen();
        syncInventory();
        InventoryWatcher.enablePeriodicReports();
        InventoryWatcher.forceUpdate();
    }

    private void previewClosed(String projectId) {
        if (projectId.equals(this.autoPromoteProject)) this.autoPromoteProject = null;
        if (this.previewModel == null && !projectId.equals(this.previewRequested)) return;
        // Remember why the preview screen disappeared until the matching deletion
        // notification arrives; a user-driven close clears this marker below.
        this.pendingPreviewCloseProject = projectId;
        this.pendingPreviewCloseTitle = this.previewModel != null
                ? this.previewModel.getTitle() : projectId;
        this.pendingPreviewCloseLoaded = projectWasLoaded(this.previewModel, projectId);
        discardPreview(false, false);
    }

    private void previewFailed(String message) {
        this.autoPromoteProject = null;
        discardPreview(false, false);
        clearPendingPreviewClose();
        String detail = message == null || message.isBlank()
                ? fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.result.failed") : message;
        fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.ERROR,
                fi.dy.masa.malilib.util.StringUtils.translate(
                        "syncmaterial.gui.result.preview_failed", detail));
    }

    /** Closing the visible preview returns to the surviving active material page. */
    public void closePreview() {
        closePreview(true);
    }

    /**
     * @param restoreActiveScreen true for a user-driven close; internal preview switches and
     *                             third-party screen replacements close without restoring a page
     */
    public void closePreview(boolean restoreActiveScreen) {
        this.autoPromoteProject = null;
        discardPreview(true, restoreActiveScreen);
        // A user-driven close must never be re-interpreted as a server-side deletion.
        clearPendingPreviewClose();
    }

    private void clearPendingPreviewClose() {
        this.pendingPreviewCloseProject = null;
        this.pendingPreviewCloseTitle = null;
        this.pendingPreviewCloseLoaded = false;
    }

    private void discardPreview(boolean notifyServer, boolean restoreActiveScreen) {
        String projectId = this.previewModel != null ? this.previewModel.getSchematicId() : this.previewRequested;
        GuiMaterialList screen = this.previewScreen;
        this.previewScreen = null;
        if (this.previewModel != null) this.previewModel.clearBindings();
        this.previewModel = null;
        this.previewRequested = null;
        this.previewLegacyMainOwner = false;
        this.previewLegacyOwnerName = "";
        this.previewLegacyDeputyOwners = List.of();
        this.previewCatalogRevision = -1;
        boolean restore = false;
        if (screen != null) {
            screen.suspendBinding();
            Minecraft mc = Minecraft.getInstance();
            Screen visible = ClientScreenAccess.currentScreen(mc);
            if (visible == null || visible == screen) {
                restore = restoreActiveScreen && this.model != null && !this.closed;
                if (!restore) ClientScreenAccess.showScreen(mc, null);
            }
        }
        // Even without a server notification the local preview lease must not outlive the
        // coordinator state (for example after a legacy deletion notification).
        if (projectId != null) {
            if (supportsViews()) this.view.closePreview(notifyServer);
            else if (notifyServer) this.session.sendPacket(
                    new net.syncmaterial.syncmaterial.network.MaterialListCloseC2SPacket(projectId));
        }
        // The preview screen was visible and an active project still exists: restore its
        // material page instead of dropping the player into the world (matches deletion UX).
        if (restore) showMaterialScreen();
    }

    private SyncMaterialList model(String projectId, String name) {
        if (this.model != null && this.model.getSchematicId().equals(projectId)) {
            return this.model;
        }
        if (this.materialScreen != null) {
            if (!projectId.equals(this.materialScreen.getSchematicId())) {
                closeMaterialScreen(this.materialScreen);
            } else {
                this.materialScreen.suspendBinding();
                this.materialScreen = null;
            }
        }
        if (this.model != null) this.model.clearBindings();
        this.legacyMainOwner = false;
        this.legacyOwnerName = "";
        this.legacyDeputyOwners = List.of();
        this.model = new SyncMaterialList(projectId, name);
        this.model.bindSession(this.session);
        this.model.getHudRenderer().setShouldRender(this.session.hudVisible());
        this.session.catalogRevision(-1);
        StagingAreaRenderer.getInstance().activateProject(projectId);
        StagingAreaRenderer.getInstance().setSchematicName(projectId, name);
        return this.model;
    }

    private void showMaterialScreen() {
        if (this.model == null || this.closed) return;
        // Every visible active list owns AREA_CONFIG, including preview promotion and reopening A.
        if (supportsViews()) this.view.openGui(this.model.getSchematicId());
        Minecraft mc = Minecraft.getInstance();
        if (this.materialScreen != null
                && ClientScreenAccess.currentScreen(mc) == this.materialScreen) {
            this.materialScreen.resumeBinding();
            return;
        }
        if (this.materialScreen != null) this.materialScreen.suspendBinding();
        GuiMaterialList next = new GuiMaterialList(this.model, this.legacyMainOwner,
                this.legacyOwnerName, this.legacyDeputyOwners);
        this.materialScreen = next;
        TeamManagementClient.onMaterialListOpened(next);
        ClientScreenAccess.showScreen(mc, next);
    }

    private void showPreviewScreen() {
        if (this.previewModel == null || this.closed) return;
        if (this.materialScreen != null) closeMaterialScreen(this.materialScreen);
        Minecraft mc = Minecraft.getInstance();
        if (this.previewScreen != null
                && ClientScreenAccess.currentScreen(mc) == this.previewScreen) {
            this.previewScreen.resumeBinding();
            return;
        }
        if (this.previewScreen != null) this.previewScreen.suspendBinding();
        GuiMaterialList next = new GuiMaterialList(this.previewModel, this.previewLegacyMainOwner,
                this.previewLegacyOwnerName, this.previewLegacyDeputyOwners, true);
        this.previewScreen = next;
        ClientScreenAccess.showScreen(mc, next);
    }

    /** A child screen pauses only its parent's visible binding, not the project data lease. */
    public void materialScreenRemoved(GuiMaterialList screen, Screen replacement) {
        if (screen == null || this.closed) return;
        if (screen == this.previewScreen) {
            if (isTemporaryTransition(screen, replacement)) {
                screen.suspendBinding();
            } else {
                closePreview(false);
            }
            return;
        }
        if (screen != this.materialScreen) return;
        if (isTemporaryTransition(screen, replacement)) {
            screen.suspendBinding();
            return;
        }
        closeMaterialScreen(screen);
    }

    public void materialScreenShown(GuiMaterialList screen) {
        if (this.closed) return;
        if (screen != null && screen == this.previewScreen) screen.resumeBinding();
        if (screen != null && screen == this.materialScreen) screen.resumeBinding();
    }

    private boolean isTemporaryTransition(GuiMaterialList parent, Screen replacement) {
        if (replacement == null) {
            var selector = StagingAreaSelector.getInstance();
            var scope = selector.getScope();
            return selector.isActive() && scope != null
                    && parent.getSchematicId().equals(scope.projectId());
        }
        Screen cursor = replacement;
        while (cursor instanceof GuiBase gui) {
            if (cursor == parent) return true;
            cursor = gui.getParent();
        }
        return false;
    }

    public void closeMaterialScreen(GuiMaterialList screen) {
        if (screen == null || this.closed) return;
        boolean current = screen == this.materialScreen;
        if (current) this.materialScreen = null;
        this.session.hudVisible(screen.getMaterialList().getHudRenderer().getShouldRender());
        screen.suspendBinding();
        if (current) {
            TeamManagementClient.onMaterialListClosed(screen);
            this.view.closeGui(screen.getSchematicId());
            if (screen.getSchematicId().equals(this.requestedProject)) this.requestedProject = null;
        }
    }

    /** Reconciles third-party setScreen calls as well as the mod's explicit transitions. */
    public void reconcileScreen(Screen visible) {
        if (this.closed) return;
        clearPendingPreviewClose();
        this.screenBindings.reconcileWarehouseLeases(visible);
        if (this.autoPromoteProject != null && this.previewModel != null
                && this.autoPromoteProject.equals(this.previewModel.getSchematicId())
                && !this.autoPromoteProject.equals(activeProjectId()) && promotePreview()) {
            return;
        }
        this.screenBindings.reconcileConfigurationSubscriptions(visible);
        if (this.previewScreen != null) {
            if (visible == this.previewScreen) {
                this.previewScreen.resumeBinding();
            } else if (!isTemporaryTransition(this.previewScreen, visible)) {
                closePreview(false);
            }
        }
        if (this.materialScreen == null) return;
        if (visible == this.materialScreen) {
            this.materialScreen.resumeBinding();
        } else if (!isTemporaryTransition(this.materialScreen, visible)) {
            closeMaterialScreen(this.materialScreen);
        }
    }

    private void state(ClientProjectViewStore store) {
        if (this.closed) return;
        ProjectViewScope scope = store.scope();
        if (scope == null) return;
        if (scope.isProject() && this.previewModel != null
                && scope.projectId().equals(this.previewModel.getSchematicId())
                && this.view.previewStore().filter(store::equals).isPresent()) {
            if (!store.valid()) {
                this.previewModel.invalidateProjectProgress();
            } else {
                store.configuration("LIST").ifPresent(areas ->
                        this.previewModel.setHasStagingAreas(hasStagingAreas(areas)));
                store.progress().ifPresent(this.previewModel::applyProjectProgress);
            }
            return;
        }
        ProjectViewClient.ViewToken accepted = this.view.viewToken(scope);
        if (!this.view.isAcceptedView(accepted)) return;
        if (scope.isProject()) {
            String projectId = scope.projectId();
            StagingAreaRenderer renderer = StagingAreaRenderer.getInstance();
            renderer.activateProject(projectId);
            if (store.valid()) {
                store.configuration("LIST").ifPresent(areas -> {
                    if (this.model != null && projectId.equals(this.model.getSchematicId())) {
                        this.model.setHasStagingAreas(hasStagingAreas(areas));
                    }
                    renderer.applyProjectConfiguration(projectId, areas,
                            store.configurationSequence("LIST"), accepted);
                });
                store.configuration("LIST_WAREHOUSE_REFS").ifPresent(areas ->
                        renderer.applyWarehouseReferences(projectId, areas));
            } else if (this.model != null && projectId.equals(this.model.getSchematicId())) {
                this.model.invalidateProjectProgress();
            }
            if (!store.valid() || store.warehouseUnavailable()) {
                renderer.clearWarehouseContainers(projectId);
            }
        } else if (scope.global() && store.valid()) {
            store.configuration("LIST_WAREHOUSES").ifPresent(
                    StagingAreaRenderer.getInstance()::applyWarehouseDefinitions);
        }
        this.screenBindings.publishConfigurations(store);
        store.progress().ifPresent(progress -> {
            if (this.model != null && progress.projectId().equals(this.model.getSchematicId())
                    && this.model.applyProjectProgress(progress)) {
                this.session.catalogRevision(progress.catalogRevision());
                InventoryWatcher.enablePeriodicReports();
                this.syncInventory();
                StagingAreaRenderer.getInstance().setSchematicName(
                        progress.projectId(), progress.projectName());
            }
        });
        if (store.valid() && store.hasWarehouseSnapshot() && store.pendingWarehouseParts() == 0
                && scope.isProject() && !store.warehouseUnavailable()) {
            var entries = store.warehouse().stream().map(observation ->
                    new net.syncmaterial.syncmaterial.network.WarehouseContainerResponseS2CPacket.ContainerEntry(
                            observation.key().x(), observation.key().y(), observation.key().z(),
                            observation.presentItemIds().stream().sorted().toList())).toList();
            StagingAreaRenderer.getInstance().updateWarehouseContainers(scope.projectId(),
                    entries, store.warehouseWorld());
        }
        this.recomputePickup();
    }

    private void operation(ProjectViewS2CPacket packet) {
        if (this.closed) return;
        EditorResponseRouter.complete(packet);
        if (this.model != null) this.model.completeClaim(packet);
        if (packet.action() == ProjectViewAction.RESCAN) {
            if (this.materialScreen != null && packet.scope().isProject()
                    && packet.scope().projectId().equals(this.materialScreen.getSchematicId())) {
                // The visible material page owns the single RESCAN message and refreshes its
                // widgets; do not also emit the generic operation toast below.
                this.materialScreen.onRescanResponse(packet.success(), packet.message());
                return;
            }
        }
        if (packet.action() == ProjectViewAction.AREA_CONFIG && packet.success()) {
            // Editors render their own save state; write ACKs must not add a second success toast.
            return;
        }
        String message;
        if (packet.result() == ProjectViewS2CPacket.Result.OPERATION
                && (packet.action() == ProjectViewAction.JOIN
                || packet.action() == ProjectViewAction.LEAVE)) {
            message = CollaborationResultLabels.message(packet.message());
        } else {
            message = packet.message() == null || packet.message().isBlank()
                    ? fi.dy.masa.malilib.util.StringUtils.translate(
                    packet.success() ? "syncmaterial.gui.result.applied" : "syncmaterial.gui.result.failed")
                    : packet.message();
        }
        fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                packet.success() ? fi.dy.masa.malilib.gui.Message.MessageType.SUCCESS
                        : fi.dy.masa.malilib.gui.Message.MessageType.ERROR, message);
    }

    private void operationTimeout(ProjectViewClient.OperationTimeout timeout) {
        if (this.closed) return;
        boolean cleared = false;
        if (timeout.action() == ProjectViewAction.AREA_CONFIG) {
            cleared = EditorResponseRouter.timeout(timeout.requestId());
        } else if ((timeout.action() == ProjectViewAction.JOIN
                || timeout.action() == ProjectViewAction.LEAVE)
                && timeout.scope().isProject() && this.model != null
                && this.model.getSchematicId().equals(timeout.scope().projectId())) {
            cleared = this.model.claimTimeout(timeout.requestId());
        } else if (timeout.action() == ProjectViewAction.RESCAN && this.materialScreen != null
                && timeout.scope().isProject()
                && timeout.scope().projectId().equals(this.materialScreen.getSchematicId())) {
            this.materialScreen.onRescanUnconfirmed();
            cleared = true;
        }
        if (cleared) showUnconfirmed();
    }

    private static void showUnconfirmed() {
        fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                fi.dy.masa.malilib.gui.Message.MessageType.WARNING,
                fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.result.unconfirmed"));
    }

    public void managementCatalog(net.syncmaterial.syncmaterial.network.MaterialCatalogUpdateS2CPacket update) {
        if (this.closed || !ClientProtocolState.serverSupports(ProtocolVersion.MATERIAL_CATALOG_UPDATES)) return;
        if (this.previewModel != null && this.previewModel.getSchematicId().equals(update.schematicId())) {
            if (update.revision() <= this.previewCatalogRevision) return;
            this.previewCatalogRevision = update.revision();
            this.previewModel.applyManagementCatalog(update);
            if (!this.previewModel.hasProjectProgress()) {
                this.previewModel.setTitle(update.schematicName());
                this.previewModel.setMaterialEntries(update.materials(), update.revision());
                this.previewModel.useFoundationBackend();
            }
            return;
        }
        if (this.model == null || !this.model.getSchematicId().equals(update.schematicId())
                || update.revision() <= this.session.catalogRevision()) return;
        this.session.catalogRevision(update.revision());
        this.model.applyManagementCatalog(update);
        if (this.model.hasProjectProgress()) {
            InventoryWatcher.enablePeriodicReports();
            return;
        }
        this.model.setMaterialEntries(update.materials(), update.revision());
        this.model.setTitle(update.schematicName());
        this.model.useFoundationBackend();
        InventoryWatcher.enablePeriodicReports();
        StagingAreaRenderer.getInstance().setSchematicName(update.schematicId(), update.schematicName());
        this.syncInventory();
    }

    public void collaboration(net.syncmaterial.syncmaterial.network.CollaborationStatusS2CPacket update) {
        if (this.closed) return;
        if (this.previewModel != null && this.previewModel.getSchematicId().equals(update.schematicId())) {
            this.previewModel.onCollaborationStatus(update);
            return;
        }
        SyncMaterialList current = materialList();
        if (current != null && current.getSchematicId().equals(update.schematicId())) {
            current.onCollaborationStatus(update);
        }
    }

    public void areaInventory(net.syncmaterial.syncmaterial.network.AreaInventorySnapshotS2CPacket snapshot) {
        if (this.closed || !ClientProtocolState.serverSupports(ProtocolVersion.AREA_INVENTORY_SNAPSHOTS)) return;
        if (this.previewModel != null && this.previewModel.getSchematicId().equals(snapshot.schematicId())) {
            this.previewModel.applyAreaInventorySnapshot(snapshot);
            return;
        }
        if (this.model == null || !this.model.getSchematicId().equals(snapshot.schematicId())) return;
        if (this.model.applyAreaInventorySnapshot(snapshot)) this.recomputePickup();
    }

    public void dimensionChanged() {
        if (this.closed) return;
        if (!supportsViews()) closePreview(false);
        this.session.selector().onDimensionChanged();
        String projectId = this.view.projectStore().map(ClientProjectViewStore::scope)
                .filter(ProjectViewScope::isProject).map(ProjectViewScope::projectId).orElse(null);
        if (projectId == null) {
            StagingAreaRenderer.getInstance().clearWarehouseContainers();
            return;
        }
        StagingAreaRenderer.getInstance().invalidateProjectProjection(projectId);
        if (supportsViews()) this.view.dimensionChanged(projectId);
        this.recomputePickup();
        if (!supportsViews() && this.session.pickup().isActive()) {
            this.session.sendPacket(
                    new net.syncmaterial.syncmaterial.network.WarehouseContainerRequestC2SPacket(
                            projectId, true));
        }
    }

    public void deleted(String projectId) {
        if (this.closed || projectId == null) return;
        Minecraft mc = Minecraft.getInstance();
        Screen beforeDeletion = ClientScreenAccess.currentScreen(mc);
        GuiMaterialList previewScreenBefore = this.previewScreen;
        boolean previewDeleted = projectId.equals(this.pendingPreviewCloseProject);
        String previewTitle = this.pendingPreviewCloseTitle;
        boolean previewLoaded = this.pendingPreviewCloseLoaded;
        clearPendingPreviewClose();
        boolean previewScope = this.previewModel != null
                && projectId.equals(this.previewModel.getSchematicId())
                || projectId.equals(this.previewRequested);
        if (previewScope) {
            if (!previewDeleted) {
                previewDeleted = true;
                previewTitle = this.previewModel != null
                        ? this.previewModel.getTitle() : projectId;
                previewLoaded = projectWasLoaded(this.previewModel, projectId);
            }
            this.autoPromoteProject = null;
            discardPreview(false, false);
        }
        TeamManagementClient.onProjectDeleted(projectId);
        StagingAreaRenderer.getInstance().clearProject(projectId);
        var selection = StagingAreaSelector.getInstance().getScope();
        if (selection != null && projectId.equals(selection.projectId())) {
            StagingAreaSelector.getInstance().discard();
        }
        Screen visible = ClientScreenAccess.currentScreen(mc);
        // Include dialogs whose parent chain belongs to the deleted project, so cancel/submit
        // cannot reopen a disposed material or editor screen.
        boolean deletedProjectScreen = screenChainMatchesProject(visible, projectId);
        if (deletedProjectScreen) ClientScreenAccess.showScreen(mc, null);
        if (previewDeleted && (this.model == null || !projectId.equals(this.model.getSchematicId()))) {
            // Explain the preview's disappearance and return to the surviving material page;
            // never open a material page for an unrelated project.
            boolean previewAffectedVisible = beforeDeletion == null
                    || beforeDeletion == previewScreenBefore
                    || screenChainMatchesProject(beforeDeletion, projectId);
            boolean returnedToActive = this.model != null && previewAffectedVisible;
            if (returnedToActive) showMaterialScreen();
            if (previewLoaded) {
                fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                        fi.dy.masa.malilib.gui.Message.MessageType.WARNING,
                        fi.dy.masa.malilib.util.StringUtils.translate(
                                returnedToActive
                                        ? "syncmaterial.gui.result.preview_deleted_returned"
                                        : "syncmaterial.gui.result.preview_deleted",
                                previewTitle == null ? projectId : previewTitle));
            } else {
                // The view vanished before delivering any authoritative content. That is a
                // missing or not-yet-ready project, not a confirmed deletion: never claim
                // "deleted" and never show the raw project id as a project name.
                this.previewFailed(fi.dy.masa.malilib.util.StringUtils.translate(
                        "syncmaterial.gui.result.project_missing"));
            }
            return;
        }
        if (this.model == null || !this.model.getSchematicId().equals(projectId)) return;
        boolean loaded = projectWasLoaded(this.model, projectId);
        String activeTitle = this.model.getTitle();
        if (this.materialScreen != null) {
            this.materialScreen.suspendBinding();
            this.materialScreen = null;
        }
        this.model.clearBindings();
        this.model = null;
        this.session.catalogRevision(-1);
        this.requestedProject = null;
        InventoryWatcher.clearContext();
        this.session.pickup().clear();
        if (supportsViews()) this.view.closeActiveProject(true);
        else retireLegacyProject(projectId);
        if (loaded) {
            fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                    fi.dy.masa.malilib.gui.Message.MessageType.WARNING,
                    projectDeletedMessage(activeTitle));
        } else {
            fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                    fi.dy.masa.malilib.gui.Message.MessageType.ERROR,
                    fi.dy.masa.malilib.util.StringUtils.translate(
                            "syncmaterial.gui.result.project_missing"));
        }
    }

    private void globalDeleted() {
        StagingAreaRenderer.getInstance().clearWarehouseAreas();
    }

    public void syncInventory() {
        if (this.model == null || this.closed) return;
        Map<String, Integer> whitelist = new HashMap<>();
        Map<Integer, Integer> observed = new HashMap<>();
        for (var material : this.model.getMaterialsAll()) {
            whitelist.put(net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(
                    material.getStack().getItem()).toString(), material.getDatabaseId());
            observed.put(material.getDatabaseId(), observedPersonalCount(material));
        }
        InventoryWatcher.setContext(this.model.getSchematicId(), whitelist, observed);
        MaterialListUtils.updateAvailableCounts(this.model.getMaterialsAll(), Minecraft.getInstance().player);
        this.recomputePickup();
    }

    private int observedPersonalCount(net.syncmaterial.syncmaterial.client.gui.MaterialListEntry material) {
        if (this.model.hasProjectProgress()) {
            return observedInt(material.progressView(this.model).myObserved());
        }
        var player = Minecraft.getInstance().player;
        String playerName = player == null ? "" : player.getName().getString();
        return material.getParticipants().stream()
                .filter(participant -> participant.playerName().equals(playerName))
                .mapToInt(participant -> observedInt(participant.count())).findFirst().orElse(0);
    }

    private static int observedInt(long count) {
        return (int) Math.min(count, Integer.MAX_VALUE);
    }

    public void recomputePickup() {
        this.session.pickup().recompute(this.model == null ? null : this.model.getMaterialsAll(),
                InventoryScanner.liveCountsByItemId(Minecraft.getInstance().player));
    }

    public void close() {
        if (this.closed) return;
        this.closed = true;
        TeamManagementClient.onMaterialListClosed(this.materialScreen);
        this.screenBindings.close();
        if (this.materialScreen != null) this.materialScreen.suspendBinding();
        this.materialScreen = null;
        if (this.previewScreen != null) this.previewScreen.suspendBinding();
        this.previewScreen = null;
        if (this.previewModel != null) this.previewModel.clearBindings();
        this.previewModel = null;
        this.previewRequested = null;
        this.autoPromoteProject = null;
        clearPendingPreviewClose();
        this.previewCatalogRevision = -1;
        if (this.model != null) this.model.clearBindings();
        this.model = null;
        this.requestedProject = null;
        InventoryWatcher.clearContext();
    }

    /**
     * A view that already materialized progress, catalog rows, or a resolved display name is a
     * loaded project. An empty shell still carrying only the requested id is missing/unready.
     */
    private static boolean projectWasLoaded(SyncMaterialList list, String projectId) {
        if (list == null) return false;
        if (list.hasProjectProgress()) return true;
        if (!list.getMaterialsAll().isEmpty()) return true;
        String title = list.getTitle();
        return title != null && !title.isBlank() && !projectId.equals(title);
    }

    /**
     * Reuses the existing generic "target no longer exists" text: adding a dedicated locale key
     * would also require updating all language files and the language-key baseline, which is
     * outside this fix's scope.
     */
    private static String projectDeletedMessage(String title) {
        String missing = fi.dy.masa.malilib.util.StringUtils.translate(
                "syncmaterial.gui.error.warehouse_missing");
        if (title == null || title.isBlank()) return missing;
        return fi.dy.masa.malilib.util.StringUtils.translate(
                "syncmaterial.gui.label.current_project", title) + " — " + missing;
    }

    private static boolean supportsViews() {
        return ClientProtocolState.serverSupports(ProtocolVersion.SCOPED_PROJECT_VIEWS);
    }

    private static boolean hasStagingAreas(List<AreaDefinition> areas) {
        return areas != null && areas.stream().anyMatch(area -> area.kind() == AreaKind.STAGING_AREA);
    }

    /** True when the visible screen or any parent dialog belongs to the given project. */
    private static boolean screenChainMatchesProject(Screen visible, String projectId) {
        Screen cursor = visible;
        int guard = 0;
        while (cursor != null && guard++ < 16) {
            if (screenMatchesProject(cursor, projectId)) return true;
            cursor = cursor instanceof GuiBase gui ? gui.getParent() : null;
        }
        return false;
    }

    private static boolean screenMatchesProject(Screen visible, String projectId) {
        return switch (visible) {
            case null -> false;
            case net.syncmaterial.syncmaterial.client.gui.GuiStagingAreaEditorNormal editor ->
                    projectId.equals(editor.getSchematicId());
            case net.syncmaterial.syncmaterial.client.gui.GuiStagingAreaEditorSubRegion editor ->
                    projectId.equals(editor.getSchematicId());
            case net.syncmaterial.syncmaterial.client.gui.GuiWarehouseRefPopup popup ->
                    projectId.equals(popup.getSchematicId());
            case GuiMaterialList gui -> projectId.equals(gui.getSchematicId());
            default -> false;
        };
    }
}
