package net.syncmaterial.syncmaterial.client.gui;

import java.util.Optional;
import java.util.function.Supplier;
import javax.annotation.Nullable;

import net.minecraft.core.BlockPos;
import net.syncmaterial.syncmaterial.core.ProjectViewScope;
import net.syncmaterial.syncmaterial.network.StagingAreaConfigC2SPacket;
import net.syncmaterial.syncmaterial.network.StagingAreaConfigC2SPacket.AreaData;
import net.syncmaterial.syncmaterial.selection.AreaSelection;
import net.syncmaterial.syncmaterial.selection.Box;
import fi.dy.masa.litematica.util.PositionUtils;
import fi.dy.masa.litematica.util.PositionUtils.Corner;
import fi.dy.masa.malilib.util.position.PositionUtils.CoordinateType;

/**
 * Non-GUI coordinate editing state machine shared by the normal and sub-region editors.
 * GUI classes only supply their target box and forward input/lifecycle events.
 */
final class AreaCoordinateEditor {
    static final int COORD_QUIET_TICKS = 10;

    enum TargetMode {
        /** Normal editor: origin editing is local, packets use the selected-box fallback. */
        SELECTED_WITH_ORIGIN,
        /** Sub-region editor: every operation addresses its fixed box. */
        FIXED_BOX
    }

    @FunctionalInterface
    interface PendingTargetListener {
        void onChange(@Nullable Integer serverId);
    }

    private final AreaSelection selection;
    @Nullable private final String schematicId;
    private final Supplier<Box> boxSupplier;
    private final TargetMode targetMode;
    private final UpdateDebouncer debouncer;
    private final EditorSaveTracker saveTracker;
    private final PendingTargetListener pendingTargetListener;
    @Nullable private Integer pendingCoordinateServerId;

    AreaCoordinateEditor(AreaSelection selection, @Nullable String schematicId,
            Supplier<Box> boxSupplier, TargetMode targetMode,
            UpdateDebouncer debouncer, EditorSaveTracker saveTracker,
            PendingTargetListener pendingTargetListener) {
        this.selection = selection;
        this.schematicId = schematicId;
        this.boxSupplier = boxSupplier;
        this.targetMode = targetMode;
        this.debouncer = debouncer;
        this.saveTracker = saveTracker;
        this.pendingTargetListener = pendingTargetListener;
    }

    static AreaData toAreaData(String name, BlockPos pos1, BlockPos pos2) {
        return new AreaData(name, pos1.getX(), pos1.getY(), pos1.getZ(),
                pos2.getX(), pos2.getY(), pos2.getZ(), Optional.empty());
    }

    static int legacyAreaId(int areaId) {
        // Zero is reserved by the old wire format for operations without an area target.
        return areaId == 0 ? -1 : areaId;
    }

    /** Apply valid numeric input; invalid intermediate text creates no edit version. */
    boolean updatePosition(String numberString, Corner corner, CoordinateType type) {
        try {
            int value = Integer.parseInt(numberString);
            this.selection.setCoordinate(this.boxSupplier.get(), corner, type, value);
            return true;
        } catch (NumberFormatException exception) {
            return false;
        }
    }

    void moveCoordinate(int amount, Corner corner, CoordinateType type) {
        Box box = this.boxSupplier.get();
        int oldValue = 0;
        if (corner == Corner.NONE) {
            oldValue = PositionUtils.getCoordinate(this.selection.getEffectiveOrigin(), type);
        } else if (box != null) {
            oldValue = box.getCoordinate(corner, type);
        }
        this.selection.setCoordinate(box, corner, type, oldValue + amount);
    }

    /** Flush older text input before sending the newer button action. */
    void sendCoordinateUpdate(Corner corner) {
        if ((this.targetMode == TargetMode.SELECTED_WITH_ORIGIN && corner == Corner.NONE)
                || this.schematicId == null) {
            return;
        }
        Box box = targetBox();
        if (box == null) return;
        Integer serverId = this.selection.getServerId(box.getName());
        if (serverId == null) return;

        flush();
        AreaData payload = toAreaData(box.getName(), box.getPos1(), box.getPos2());
        setPendingTarget(serverId);
        write("UPDATE", serverId, Optional.of(payload));
    }

    /** Capture an immutable target/payload/version triple for debounced autosave. */
    void scheduleCoordinateUpdate(Corner corner) {
        if (this.schematicId == null || this.schematicId.isEmpty()) return;
        Box box = targetBox();
        if (box == null || box.getPos1() == null || box.getPos2() == null) return;
        Integer serverId = this.selection.getServerId(box.getName());
        if (serverId == null) return;

        long version = this.saveTracker.edit();
        ProjectViewScope scope = ProjectViewScope.project(this.schematicId);
        ProjectViewEditorSupport.EditFence fence = ProjectViewEditorSupport.captureFence(scope);
        AreaData payload = toAreaData(box.getName(), box.getPos1(), box.getPos2());
        int targetId = serverId;
        String projectId = this.schematicId;
        setPendingTarget(targetId);
        this.debouncer.schedule(() -> writePrepared(scope, targetId, "UPDATE", payload,
                        projectId, version),
                ProjectViewEditorSupport.intentValidity(fence, version, this.saveTracker),
                this::clearPendingTarget);
    }

    /** Shared immediate writer for coordinate and other area actions. */
    long write(String action, int areaId, Optional<AreaData> data) {
        ProjectViewScope scope = ProjectViewScope.project(this.schematicId);
        return ProjectViewEditorSupport.write(scope, areaId, action, data,
                new StagingAreaConfigC2SPacket(this.schematicId, action, legacyAreaId(areaId), data),
                this.saveTracker);
    }

    private void writePrepared(ProjectViewScope scope, int areaId, String action,
            AreaData payload, String projectId, long version) {
        Optional<AreaData> data = Optional.of(payload);
        ProjectViewEditorSupport.writePrepared(scope, areaId, action, data,
                new StagingAreaConfigC2SPacket(projectId, action, legacyAreaId(areaId), data),
                this.saveTracker, version);
    }

    void tick() {
        this.debouncer.tick();
        clearProtectionIfSettled();
    }

    void flush() {
        this.debouncer.flushNow();
    }

    void discard() {
        this.debouncer.discard();
        // Also clears when there was no queued callback (for example, an immediate write).
        clearPendingTarget();
    }

    void clearProtectionIfSettled() {
        EditorSaveTracker.State state = this.saveTracker.state();
        if (state == EditorSaveTracker.State.IDLE || state == EditorSaveTracker.State.SAVED) {
            clearPendingTarget();
        }
    }

    @Nullable Integer pendingCoordinateServerId() {
        return this.pendingCoordinateServerId;
    }

    private void setPendingTarget(@Nullable Integer serverId) {
        this.pendingCoordinateServerId = serverId;
        this.pendingTargetListener.onChange(serverId);
    }

    private void clearPendingTarget() {
        setPendingTarget(null);
    }

    @Nullable
    private Box targetBox() {
        Box box = this.boxSupplier.get();
        if (box == null && this.targetMode == TargetMode.SELECTED_WITH_ORIGIN) {
            box = this.selection.getSelectedSubRegionBox();
        }
        return box;
    }
}
