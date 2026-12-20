package net.syncmaterial.syncmaterial.mixin;

import fi.dy.masa.malilib.gui.button.ButtonBase;
import fi.dy.masa.malilib.gui.button.ButtonGeneric;
import fi.dy.masa.malilib.gui.button.IButtonActionListener;
import fi.dy.masa.malilib.gui.widgets.WidgetBase;
import fi.dy.masa.malilib.util.StringUtils;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import net.syncmaterial.syncmaterial.SyncMaterial;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adds SyncMaterial's read-only material view and explicit current-project action. */
@Mixin(targets = "ch.endte.syncmatica.litematica.gui.WidgetSyncmaticaServerPlacementEntry", remap = false)
public abstract class WidgetSyncmaticaServerPlacementEntryMixin {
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
        WidgetBase self = (WidgetBase) (Object) this;
        for (WidgetBase widget : subWidgets(this)) {
            widget.setPosition(widget.getX() - buttonWidth - 2, widget.getY());
        }
        ButtonGeneric button = new ButtonGeneric(self.getX() + self.getWidth() - buttonWidth,
                self.getY() + 1, buttonWidth, 20, text);
        if (current) {
            button.setEnabled(false);
            addButton(this, button, null);
            return;
        }
        addButton(this, button, (pressed, mouseButton) -> {
            try {
                net.syncmaterial.syncmaterial.client.SyncMaterialClient
                        .promoteToCurrentProject(placementId());
            } catch (Exception failure) {
                SyncMaterial.LOGGER.error("Failed to set current schematic from Syncmatica", failure);
            }
        });
    }

    /** WidgetContainer#addButton is inherited by the target class; resolve it on the parent. */
    private static void addButton(Object target, ButtonBase button, IButtonActionListener listener) {
        try {
            Method method = fi.dy.masa.malilib.gui.widgets.WidgetContainer.class.getDeclaredMethod(
                    "addButton", ButtonBase.class, IButtonActionListener.class);
            method.setAccessible(true);
            method.invoke(target, button, listener);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("无法向 Syncmatica 条目添加按钮", failure);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<WidgetBase> subWidgets(Object target) {
        try {
            Field field = fi.dy.masa.malilib.gui.widgets.WidgetContainer.class
                    .getDeclaredField("subWidgets");
            field.setAccessible(true);
            return (List<WidgetBase>) field.get(target);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("无法读取 Syncmatica 条目子控件", failure);
        }
    }

    private String placementId() throws Exception {
        Object serverPlacement = this.getClass().getMethod("getEntry").invoke(this);
        return serverPlacement.getClass().getMethod("getId").invoke(serverPlacement).toString();
    }
}
