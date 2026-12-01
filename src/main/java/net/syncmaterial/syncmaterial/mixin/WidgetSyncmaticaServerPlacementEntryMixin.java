package net.syncmaterial.syncmaterial.mixin;

import fi.dy.masa.malilib.gui.button.ButtonBase;
import fi.dy.masa.malilib.gui.button.ButtonGeneric;
import fi.dy.masa.malilib.gui.button.IButtonActionListener;
import fi.dy.masa.malilib.gui.widgets.WidgetBase;
import fi.dy.masa.malilib.util.StringUtils;
import java.util.List;
import net.syncmaterial.syncmaterial.SyncMaterial;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adds SyncMaterial's read-only material view and explicit current-project action. */
@Mixin(targets = "ch.endte.syncmatica.litematica.gui.WidgetSyncmaticaServerPlacementEntry", remap = false)
public abstract class WidgetSyncmaticaServerPlacementEntryMixin {
    @Shadow protected int x;
    @Shadow protected int y;
    @Shadow protected int width;
    @Shadow @Final protected List<WidgetBase> subWidgets;

    @Shadow
    protected abstract <T extends ButtonBase> T addButton(T button, IButtonActionListener listener);

    /** Force-enable SyncMaterial's material button, which Syncmatica itself leaves disabled. */
    @ModifyArg(
        method = "<init>",
        at = @At(
            value = "INVOKE",
            target = "Lfi/dy/masa/malilib/gui/button/ButtonGeneric;setEnabled(Z)V",
            ordinal = 0
        ),
        index = 0,
        remap = false
    )
    private boolean forceEnableButton(boolean originalEnabled) {
        return true;
    }

    @Inject(method = "<init>", at = @At("TAIL"), remap = false)
    private void addCurrentProjectButton(CallbackInfo ci) {
        String projectId = null;
        try {
            projectId = placementId();
        } catch (Exception failure) {
            SyncMaterial.LOGGER.error("Failed to read schematic ID from Syncmatica", failure);
        }
        boolean current = net.syncmaterial.syncmaterial.client.SyncmaticaProjectState
                .isCurrentProject(projectId);
        String text = StringUtils.translate(current
                ? "syncmaterial.gui.label.current_project_badge" : "syncmaterial.gui.button.set_as_current");
        int buttonWidth = StringUtils.getStringWidth(text) + 10;
        for (WidgetBase widget : this.subWidgets) {
            widget.setPosition(widget.getX() - buttonWidth - 2, widget.getY());
        }
        ButtonGeneric button = new ButtonGeneric(this.x + this.width - buttonWidth,
                this.y + 1, buttonWidth, 20, text);
        if (current) {
            button.setEnabled(false);
            this.addButton(button, null);
            return;
        }
        this.addButton(button, (pressed, mouseButton) -> {
            try {
                net.syncmaterial.syncmaterial.client.SyncMaterialClient
                        .promoteToCurrentProject(placementId());
            } catch (Exception failure) {
                SyncMaterial.LOGGER.error("Failed to set current schematic from Syncmatica", failure);
            }
        });
    }

    private String placementId() throws Exception {
        Object serverPlacement = this.getClass().getMethod("getEntry").invoke(this);
        return serverPlacement.getClass().getMethod("getId").invoke(serverPlacement).toString();
    }
}
