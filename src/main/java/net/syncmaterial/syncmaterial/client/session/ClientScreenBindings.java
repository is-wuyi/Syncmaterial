package net.syncmaterial.syncmaterial.client.session;

import fi.dy.masa.malilib.gui.GuiBase;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import net.minecraft.client.gui.screens.Screen;
import net.syncmaterial.syncmaterial.client.ClientProjectViewStore;
import net.syncmaterial.syncmaterial.client.ProjectViewClient;
import net.syncmaterial.syncmaterial.client.gui.StagingAreaSelector;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;

/** Screen-bound configuration callbacks and warehouse leases owned by one connection session. */
public final class ClientScreenBindings implements AutoCloseable {
    private final ProjectViewClient view;
    private final StagingAreaSelector selector;
    private final Map<Long, ConfigurationSubscription> configurations = new HashMap<>();
    private final Map<GuiBase, ProjectViewClient.GlobalLease> warehouseLeases = new IdentityHashMap<>();
    private long nextSubscription;
    private boolean closed;

    ClientScreenBindings(ProjectViewClient view, StagingAreaSelector selector) {
        this.view = Objects.requireNonNull(view, "view");
        this.selector = Objects.requireNonNull(selector, "selector");
    }

    /** Hidden screens still receive authoritative snapshots; visibility only gates widgets. */
    public ConfigurationSubscription subscribeConfigurations(GuiBase owner, ProjectViewScope scope,
            BiConsumer<String, List<net.syncmaterial.syncmaterial.core.AreaDefinition>> listener) {
        return subscribeConfigurations(owner, scope, listener, true);
    }

    public ConfigurationSubscription subscribeConfigurations(GuiBase owner, ProjectViewScope scope,
            BiConsumer<String, List<net.syncmaterial.syncmaterial.core.AreaDefinition>> listener,
            boolean replayCurrent) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(listener, "listener");
        if (this.closed) {
            // Preserve the AutoCloseable API without registering or replaying into a closed session.
            return new ConfigurationSubscription(0, owner, scope, listener);
        }
        ClientProjectViewStore store = scope.isProject() ? this.view.projectStore().orElse(null)
                : this.view.globalStore().orElse(null);
        for (ConfigurationSubscription existing : this.configurations.values()) {
            if (existing.owner == owner && existing.scope.equals(scope)) {
                if (replayCurrent && store != null && scope.equals(store.scope()) && store.valid()) {
                    publish(existing, store);
                }
                return existing;
            }
        }
        long id = ++this.nextSubscription;
        ConfigurationSubscription subscription = new ConfigurationSubscription(id, owner, scope, listener);
        this.configurations.put(id, subscription);
        if (replayCurrent && store != null && scope.equals(store.scope()) && store.valid()) {
            publish(subscription, store);
        }
        return subscription;
    }

    /** Retain a screen's lease through child dialogs and through its own crosshair selection. */
    public void trackWarehouseLease(GuiBase screen, ProjectViewClient.GlobalLease lease) {
        if (this.closed) {
            lease.close();
            return;
        }
        var previous = this.warehouseLeases.put(screen, lease);
        if (previous != null && previous != lease) previous.close();
    }

    void reconcileWarehouseLeases(Screen visible) {
        if (this.warehouseLeases.isEmpty()) return;
        Screen selectionReturn = this.selector.selectionReturnScreen();
        this.warehouseLeases.entrySet().removeIf(entry -> {
            var lease = entry.getValue();
            if (lease.isHeld() && (isVisibleOrAncestor(entry.getKey(), visible)
                    || isVisibleOrAncestor(entry.getKey(), selectionReturn))) return false;
            lease.close();
            return true;
        });
    }

    void reconcileConfigurationSubscriptions(Screen visible) {
        for (ConfigurationSubscription subscription : List.copyOf(this.configurations.values())) {
            if (!isVisibleOrAncestor(subscription, visible)) subscription.close();
        }
    }

    private boolean isVisibleOrAncestor(ConfigurationSubscription subscription, Screen visible) {
        if (visible == null) {
            var selection = this.selector.getScope();
            if (this.selector.isActive() && selection != null) {
                return subscription.scope.global() ? selection.global()
                        : subscription.scope.isProject()
                        && subscription.scope.projectId().equals(selection.projectId());
            }
        }
        return isVisibleOrAncestor(subscription.owner, visible);
    }

    private static boolean isVisibleOrAncestor(GuiBase owner, Screen visible) {
        Screen cursor = visible;
        while (cursor instanceof GuiBase gui) {
            if (cursor == owner) return true;
            cursor = gui.getParent();
        }
        return false;
    }

    void publishConfigurations(ClientProjectViewStore store) {
        ProjectViewScope scope = store.scope();
        if (scope == null || !store.valid()) return;
        for (ConfigurationSubscription subscription : List.copyOf(this.configurations.values())) {
            if (!subscription.scope.equals(scope)) continue;
            publish(subscription, store);
        }
    }

    private void publish(ConfigurationSubscription subscription, ClientProjectViewStore store) {
        for (String action : List.of("LIST", "LIST_WAREHOUSE_REFS", "LIST_WAREHOUSES")) {
            // A listener may close itself (or another subscriber) from any action callback.
            if (this.configurations.get(subscription.id) != subscription) return;
            store.configuration(action).ifPresent(areas -> subscription.listener.accept(action, areas));
        }
    }

    public final class ConfigurationSubscription implements AutoCloseable {
        private final long id;
        private final GuiBase owner;
        private final ProjectViewScope scope;
        private final BiConsumer<String, List<net.syncmaterial.syncmaterial.core.AreaDefinition>> listener;

        private ConfigurationSubscription(long id, GuiBase owner, ProjectViewScope scope,
                BiConsumer<String, List<net.syncmaterial.syncmaterial.core.AreaDefinition>> listener) {
            this.id = id;
            this.owner = owner;
            this.scope = scope;
            this.listener = listener;
        }

        @Override
        public void close() {
            ClientScreenBindings.this.configurations.remove(this.id, this);
        }
    }

    @Override
    public void close() {
        if (this.closed) return;
        this.closed = true;
        this.configurations.clear();
        this.warehouseLeases.values().forEach(ProjectViewClient.GlobalLease::close);
        this.warehouseLeases.clear();
    }
}
