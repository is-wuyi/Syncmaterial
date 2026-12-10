package net.syncmaterial.syncmaterial.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AreaPublishScopeTest {
    private static final String WORLD = "minecraft:overworld";
    private static final AreaBounds FIRST = new AreaBounds(0, 0, 0, 1, 1, 1);
    private static final AreaBounds SECOND = new AreaBounds(2, 2, 2, 3, 3, 3);

    @Test
    void stagingMutationOnlyAffectsItsProjectAndRenameIsNotGeometry() {
        AreaDefinition beforeArea = staging(1, "before", FIRST);
        AreaDefinition afterArea = staging(1, "after", FIRST);
        AreaPublishScope renamed = AreaPublishScope.diff(catalog(List.of(beforeArea), Map.of()),
                catalog(List.of(afterArea), Map.of()));
        assertEquals(Set.of("p1"), renamed.broadcastProjects());
        assertEquals(Set.of("p1"), renamed.listProjects());
        assertTrue(renamed.referenceListProjects().isEmpty());
        assertEquals(Set.of("p1"), renamed.typedStagingProjects());
        assertTrue(renamed.typedReferenceProjects().isEmpty());
        assertTrue(renamed.pickupProjects().isEmpty());
        assertTrue(renamed.referenceChangedProjects().isEmpty());
        assertFalse(renamed.warehouseDefinitionsChanged());

        AreaPublishScope moved = AreaPublishScope.diff(catalog(List.of(beforeArea), Map.of()),
                catalog(List.of(staging(1, "after", SECOND)), Map.of()));
        assertEquals(Set.of("p1"), moved.pickupProjects());
        assertTrue(moved.referenceListProjects().isEmpty());
        assertFalse(moved.warehouseDefinitionsChanged());
    }

    @Test
    void areaRowRevisionAlonePublishesNothing() {
        AreaDefinition before = staging(1, "same", FIRST);
        AreaDefinition after = new AreaDefinition(1, "p1", AreaKind.STAGING_AREA, "same", WORLD,
                FIRST, 99, 0);
        AreaPublishScope scope = AreaPublishScope.diff(catalog(List.of(before), Map.of()),
                catalog(List.of(after), Map.of()));
        assertTrue(scope.broadcastProjects().isEmpty());
        assertTrue(scope.listProjects().isEmpty());
        assertTrue(scope.referenceListProjects().isEmpty());
        assertTrue(scope.typedStagingProjects().isEmpty());
        assertTrue(scope.typedReferenceProjects().isEmpty());
        assertTrue(scope.pickupProjects().isEmpty());
        assertTrue(scope.referenceChangedProjects().isEmpty());
        assertFalse(scope.warehouseDefinitionsChanged());
    }

    @Test
    void warehouseGeometryAffectsOnlyReferencingProjects() {
        AreaDefinition warehouse = warehouse(7, "warehouse", FIRST);
        Map<String, Set<Integer>> references = Map.of("p1", Set.of(7), "p2", Set.of(7));
        AreaPublishScope scope = AreaPublishScope.diff(catalog(List.of(warehouse), references),
                catalog(List.of(warehouse(7, "warehouse", SECOND)), references));
        assertEquals(Set.of("p1", "p2"), scope.broadcastProjects());
        assertTrue(scope.listProjects().isEmpty());
        assertEquals(Set.of("p1", "p2"), scope.referenceListProjects());
        assertTrue(scope.typedStagingProjects().isEmpty());
        assertEquals(Set.of("p1", "p2"), scope.typedReferenceProjects());
        assertEquals(Set.of("p1", "p2"), scope.pickupProjects());
        assertTrue(scope.referenceChangedProjects().isEmpty());
        assertTrue(scope.warehouseDefinitionsChanged());
        assertFalse(scope.broadcastProjects().contains("p3"));
    }

    @Test
    void warehouseRenameNeedsConfigurationButNotPickup() {
        AreaDefinition before = warehouse(7, "before", FIRST);
        AreaDefinition after = warehouse(7, "after", FIRST);
        Map<String, Set<Integer>> references = Map.of("p1", Set.of(7));
        AreaPublishScope scope = AreaPublishScope.diff(catalog(List.of(before), references),
                catalog(List.of(after), references));
        assertEquals(Set.of("p1"), scope.broadcastProjects());
        assertTrue(scope.listProjects().isEmpty());
        assertTrue(scope.warehouseDefinitionsChanged());
        assertEquals(Set.of("p1"), scope.referenceListProjects());
        assertTrue(scope.typedStagingProjects().isEmpty());
        assertEquals(Set.of("p1"), scope.typedReferenceProjects());
        assertTrue(scope.pickupProjects().isEmpty());
    }

    @Test
    void unreferencedWarehouseAddIsGlobalOnlyAndDeleteClearsReferencingPickup() {
        AreaPublishScope added = AreaPublishScope.diff(catalog(List.of(), Map.of()),
                catalog(List.of(warehouse(7, "new", FIRST)), Map.of()));
        assertTrue(added.broadcastProjects().isEmpty());
        assertTrue(added.listProjects().isEmpty());
        assertTrue(added.referenceListProjects().isEmpty());
        assertTrue(added.typedStagingProjects().isEmpty());
        assertTrue(added.typedReferenceProjects().isEmpty());
        assertTrue(added.pickupProjects().isEmpty());
        assertTrue(added.warehouseDefinitionsChanged());

        Map<String, Set<Integer>> beforeRefs = Map.of("p1", Set.of(7));
        AreaPublishScope deleted = AreaPublishScope.diff(catalog(List.of(warehouse(7, "old", FIRST)), beforeRefs),
                catalog(List.of(), Map.of()));
        assertTrue(deleted.warehouseDefinitionsChanged());
        assertEquals(Set.of("p1"), deleted.pickupProjects());
    }

    @Test
    void removingLastReferenceUsesMissingKeyAsEmptySet() {
        AreaDefinition warehouse = warehouse(7, "warehouse", FIRST);
        AreaPublishScope scope = AreaPublishScope.diff(catalog(List.of(warehouse), Map.of("p1", Set.of(7))),
                catalog(List.of(warehouse), Map.of()));
        assertEquals(Set.of("p1"), scope.broadcastProjects());
        assertTrue(scope.listProjects().isEmpty());
        assertEquals(Set.of("p1"), scope.referenceListProjects());
        assertTrue(scope.typedStagingProjects().isEmpty());
        assertEquals(Set.of("p1"), scope.typedReferenceProjects());
        assertEquals(Set.of("p1"), scope.pickupProjects());
        assertEquals(Set.of("p1"), scope.referenceChangedProjects());
        assertFalse(scope.warehouseDefinitionsChanged());
    }

    @Test
    void projectRenameDeleteAndAddHaveDifferentPublicationRules() {
        AreaDefinition warehouse = warehouse(7, "warehouse", FIRST);
        AreaPublishScope scope = AreaPublishScope.diff(
                catalog(List.of(warehouse), Map.of("p2", Set.of(7)),
                        Map.of("p1", "Before", "p2", "Deleted", "p3", "Added")),
                catalog(List.of(warehouse), Map.of(), Map.of("p1", "After", "p3", "Added")));
        assertEquals(Set.of("p1", "p2"), scope.broadcastProjects());
        assertEquals(Set.of("p1"), scope.listProjects());
        assertTrue(scope.referenceListProjects().isEmpty(), "deleted projects must not receive new reference lists");
        assertTrue(scope.typedStagingProjects().isEmpty());
        assertTrue(scope.typedReferenceProjects().isEmpty());
        assertTrue(scope.pickupProjects().isEmpty(), "deleted projects must not receive pickup snapshots");
        assertTrue(scope.referenceChangedProjects().isEmpty());
        assertFalse(scope.warehouseDefinitionsChanged());
    }

    @Test
    void compositeDiffUsesUnionOfEveryAffectedProject() {
        AreaDefinition staging = staging(1, "before", FIRST);
        AreaDefinition warehouse = warehouse(7, "warehouse", FIRST);
        Map<String, Set<Integer>> beforeRefs = Map.of("p1", Set.of(7), "p2", Set.of(7));
        Map<String, Set<Integer>> afterRefs = Map.of("p1", Set.of(7));
        AreaPublishScope scope = AreaPublishScope.diff(
                catalog(List.of(staging, warehouse), beforeRefs, Map.of("p1", "One", "p2", "Two", "p3", "Three")),
                catalog(List.of(staging(1, "after", FIRST), warehouse(7, "warehouse", SECOND)), afterRefs,
                        Map.of("p1", "Renamed", "p3", "Three")));
        assertEquals(Set.of("p1", "p2"), scope.broadcastProjects());
        assertEquals(Set.of("p1"), scope.listProjects());
        assertEquals(Set.of("p1"), scope.referenceListProjects());
        assertEquals(Set.of("p1"), scope.typedStagingProjects());
        assertEquals(Set.of("p1"), scope.typedReferenceProjects());
        assertEquals(Set.of("p1"), scope.pickupProjects());
        assertTrue(scope.warehouseDefinitionsChanged());
    }

    private static AreaDefinition staging(int id, String name, AreaBounds bounds) {
        return new AreaDefinition(id, "p1", AreaKind.STAGING_AREA, name, WORLD, bounds, 0, 0);
    }

    private static AreaDefinition warehouse(int id, String name, AreaBounds bounds) {
        return new AreaDefinition(id, null, AreaKind.WAREHOUSE, name, WORLD, bounds, 0, 0);
    }

    private static AreaCatalog catalog(List<AreaDefinition> areas, Map<String, Set<Integer>> references) {
        return new AreaCatalog(areas, references, Map.of("p1", "One", "p2", "Two", "p3", "Three"), 1);
    }

    private static AreaCatalog catalog(List<AreaDefinition> areas, Map<String, Set<Integer>> references,
            Map<String, String> names) {
        return new AreaCatalog(areas, references, names, 1);
    }
}
