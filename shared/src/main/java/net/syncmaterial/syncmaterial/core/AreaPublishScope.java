package net.syncmaterial.syncmaterial.core;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Pure before/after classification for configuration publication, independent of Minecraft. */
public record AreaPublishScope(
        Set<String> broadcastProjects,
        Set<String> listProjects,
        Set<String> referenceListProjects,
        Set<String> typedStagingProjects,
        Set<String> typedReferenceProjects,
        Set<String> pickupProjects,
        Set<String> referenceChangedProjects,
        boolean warehouseDefinitionsChanged) {

    public AreaPublishScope {
        broadcastProjects = Set.copyOf(broadcastProjects);
        listProjects = Set.copyOf(listProjects);
        referenceListProjects = Set.copyOf(referenceListProjects);
        typedStagingProjects = Set.copyOf(typedStagingProjects);
        typedReferenceProjects = Set.copyOf(typedReferenceProjects);
        pickupProjects = Set.copyOf(pickupProjects);
        referenceChangedProjects = Set.copyOf(referenceChangedProjects);
    }

    public static AreaPublishScope diff(AreaCatalog before, AreaCatalog after) {
        Objects.requireNonNull(before, "before");
        Objects.requireNonNull(after, "after");
        Set<String> broadcast = new HashSet<>();
        Set<String> staging = new HashSet<>();
        Set<String> stagingGeometry = new HashSet<>();
        Set<String> references = new HashSet<>();
        Set<String> warehouseAffected = new HashSet<>();
        Set<String> warehouseGeometryAffected = new HashSet<>();
        Set<String> renamed = new HashSet<>();
        Set<String> deleted = new HashSet<>();
        boolean warehouseDefinitions = false;

        Map<Integer, AreaDefinition> oldAreas = before.areas().stream()
                .collect(java.util.stream.Collectors.toMap(AreaDefinition::id, area -> area));
        Map<Integer, AreaDefinition> newAreas = after.areas().stream()
                .collect(java.util.stream.Collectors.toMap(AreaDefinition::id, area -> area));
        Map<Integer, Set<String>> oldOwners = invert(before);
        Map<Integer, Set<String>> newOwners = invert(after);
        Set<Integer> ids = new HashSet<>();
        ids.addAll(oldAreas.keySet());
        ids.addAll(newAreas.keySet());
        for (int id : ids) {
            AreaDefinition oldArea = oldAreas.get(id);
            AreaDefinition newArea = newAreas.get(id);
            if (oldArea != null && newArea != null && sameDefinition(oldArea, newArea)) continue;
            boolean geometryChanged = oldArea == null || newArea == null
                    || !sameGeometry(oldArea, newArea);
            if (oldArea != null && oldArea.kind() == AreaKind.STAGING_AREA) {
                staging.add(oldArea.projectId());
                if (geometryChanged) stagingGeometry.add(oldArea.projectId());
            }
            if (newArea != null && newArea.kind() == AreaKind.STAGING_AREA) {
                staging.add(newArea.projectId());
                if (geometryChanged) stagingGeometry.add(newArea.projectId());
            }
            if (oldArea != null && oldArea.kind() == AreaKind.WAREHOUSE
                    || newArea != null && newArea.kind() == AreaKind.WAREHOUSE) {
                warehouseDefinitions = true;
                warehouseAffected.addAll(oldOwners.getOrDefault(id, Set.of()));
                warehouseAffected.addAll(newOwners.getOrDefault(id, Set.of()));
                if (newArea == null || oldArea != null && geometryChanged) {
                    warehouseGeometryAffected.addAll(oldOwners.getOrDefault(id, Set.of()));
                    warehouseGeometryAffected.addAll(newOwners.getOrDefault(id, Set.of()));
                }
            }
        }

        Set<String> projectIds = new HashSet<>();
        projectIds.addAll(before.projectNames().keySet());
        projectIds.addAll(after.projectNames().keySet());
        projectIds.addAll(before.warehouseReferences().keySet());
        projectIds.addAll(after.warehouseReferences().keySet());
        for (String projectId : projectIds) {
            String oldName = before.projectNames().get(projectId);
            String newName = after.projectNames().get(projectId);
            if (oldName != null && newName == null) deleted.add(projectId);
            else if (oldName != null && newName != null && !oldName.equals(newName)) renamed.add(projectId);
            if (!before.referencedWarehouseIds(projectId).equals(after.referencedWarehouseIds(projectId))) {
                references.add(projectId);
            }
        }

        broadcast.addAll(staging);
        broadcast.addAll(references);
        broadcast.addAll(warehouseAffected);
        broadcast.addAll(renamed);
        broadcast.addAll(deleted);

        Set<String> lists = union(staging, renamed);
        Set<String> typedReferences = union(references, warehouseAffected);
        Set<String> pickups = union(stagingGeometry, references, warehouseGeometryAffected);
        Set<String> refLists = typedReferences;
        Set<String> existing = after.projectNames().keySet();
        return new AreaPublishScope(broadcast, intersection(lists, existing),
                intersection(refLists, existing), intersection(staging, existing),
                intersection(typedReferences, existing), intersection(pickups, existing),
                intersection(references, existing), warehouseDefinitions);
    }

    private static boolean sameDefinition(AreaDefinition first, AreaDefinition second) {
        return sameGeometry(first, second) && first.name().equals(second.name());
    }

    private static boolean sameGeometry(AreaDefinition first, AreaDefinition second) {
        return first.kind() == second.kind()
                && Objects.equals(first.projectId(), second.projectId())
                && first.world().equals(second.world())
                && first.bounds().equals(second.bounds())
                && first.geometryRevision() == second.geometryRevision();
    }

    private static Map<Integer, Set<String>> invert(AreaCatalog catalog) {
        Map<Integer, Set<String>> result = new HashMap<>();
        catalog.warehouseReferences().forEach((projectId, warehouseIds) -> {
            for (int warehouseId : warehouseIds) {
                result.computeIfAbsent(warehouseId, ignored -> new HashSet<>()).add(projectId);
            }
        });
        return result;
    }

    @SafeVarargs
    private static Set<String> union(Set<String>... sets) {
        Set<String> result = new HashSet<>();
        for (Set<String> set : sets) result.addAll(set);
        return result;
    }

    private static Set<String> intersection(Set<String> values, Set<String> retained) {
        Set<String> result = new HashSet<>(values);
        result.retainAll(retained);
        return result;
    }
}
