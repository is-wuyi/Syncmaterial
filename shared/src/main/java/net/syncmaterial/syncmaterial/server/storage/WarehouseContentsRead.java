package net.syncmaterial.syncmaterial.server.storage;

import java.util.List;
import java.util.Objects;
import net.syncmaterial.syncmaterial.core.AreaInventoryView;
import net.syncmaterial.syncmaterial.core.ContainerObservation;

/** Containers and their freshness authority sampled by one SQLite read transaction. */
public record WarehouseContentsRead(List<ContainerObservation> containers, AreaInventoryView inventory) {
    public WarehouseContentsRead {
        containers = List.copyOf(Objects.requireNonNull(containers, "containers"));
        Objects.requireNonNull(inventory, "inventory");
    }
}
