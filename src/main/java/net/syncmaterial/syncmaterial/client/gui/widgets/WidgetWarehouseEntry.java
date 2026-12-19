
package net.syncmaterial.syncmaterial.client.gui.widgets;

//? if >=26.2 {
import net.minecraft.client.input.MouseButtonEvent;
//?}


import java.util.List;

//? if >=26.2 {
import fi.dy.masa.malilib.render.GuiContext;
//?} else {
/*import net.minecraft.client.gui.GuiGraphics;
*///?}

import net.syncmaterial.syncmaterial.client.gui.GuiWarehouseManager;
import net.syncmaterial.syncmaterial.client.gui.WarehouseEntry;
import net.syncmaterial.syncmaterial.client.gui.AreaStatusTags;
import net.syncmaterial.syncmaterial.client.gui.MaterialListLayout;
import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.gui.button.ButtonGeneric;
import fi.dy.masa.malilib.gui.button.IButtonActionListener;
import fi.dy.masa.malilib.gui.button.ButtonBase;
import fi.dy.masa.malilib.gui.widgets.WidgetListEntryBase;
import fi.dy.masa.malilib.render.RenderUtils;

/**
 * 仓库列表条目 widget（类似 WidgetStagingAreaEntry）
 */
public class WidgetWarehouseEntry extends WidgetListEntryBase<WarehouseEntry>
{
    private final WidgetListWarehouses parent;
    private final WarehouseEntry entryData;
    private final boolean isOdd;
    private final int buttonsStartX;
    private final List<AreaStatusTags.Hit> tagHits = new java.util.ArrayList<>();
    private final net.syncmaterial.syncmaterial.client.gui.EditorSaveTracker saveTracker =
            new net.syncmaterial.syncmaterial.client.gui.EditorSaveTracker();

    public WidgetWarehouseEntry(int x, int y, int width, int height, boolean isOdd,
            WarehouseEntry entry, int listIndex, WidgetListWarehouses parent)
    {
        super(x, y, width, height, entry, listIndex);

        this.entryData = entry;
        this.isOdd = isOdd;
        this.parent = parent;

        int posX = x + width - 2;
        int posY = y + 1;

        // 按钮从右往左创建（ButtonGeneric 右对齐），所以创建顺序与屏幕顺序相反。
        // 屏幕上从左到右为：[显示框线][编辑][删除]，与备货区列表保持一致（删除在最右）
        posX = this.createButton(posX, posY, ButtonListener.ButtonType.DELETE) - 1;
        posX = this.createButton(posX, posY, ButtonListener.ButtonType.EDIT) - 1;
        posX = this.createButton(posX, posY, ButtonListener.ButtonType.TOGGLE_RENDER);

        this.buttonsStartX = posX;
    }

    private int createButton(int x, int y, ButtonListener.ButtonType type)
    {
        String label = type == ButtonListener.ButtonType.TOGGLE_RENDER
                ? renderToggleLabel(this.entryData.warehouseId())
                : type.getDisplayName();
        ButtonGeneric button = new ButtonGeneric(x, y, -1, true, label);
        if (type == ButtonListener.ButtonType.TOGGLE_RENDER
                && !net.syncmaterial.syncmaterial.client.config.Configs.Generic.WAREHOUSE_RENDER_ENABLED.getBooleanValue()) {
            button.setEnabled(false);
            button.setHoverStrings(fi.dy.masa.malilib.util.StringUtils.translate(
                    "syncmaterial.gui.hint.global_switch_off"));
        }
        return this.addButton(button, new ButtonListener(type, this)).getX() - 1;
    }

    /**
     * 框线按钮文字随当前状态变化（显示/隐藏）
     */
    private static String renderToggleLabel(int warehouseId)
    {
        if (!net.syncmaterial.syncmaterial.client.config.Configs.Generic.WAREHOUSE_RENDER_ENABLED.getBooleanValue()) {
            return fi.dy.masa.malilib.util.StringUtils.translate(
                    "syncmaterial.gui.button.warehouse_wireframe",
                    fi.dy.masa.malilib.util.StringUtils.translate(
                            "syncmaterial.gui.label.global_switch_off"));
        }
        boolean hidden = net.syncmaterial.syncmaterial.client.config.Configs.isWarehouseHidden(
                net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer.getServerKey(), warehouseId);
        return fi.dy.masa.malilib.util.StringUtils.translate(
                "syncmaterial.gui.button.warehouse_wireframe",
                fi.dy.masa.malilib.util.StringUtils.translate(
                        hidden ? "syncmaterial.gui.label.hide" : "syncmaterial.gui.label.show"));
    }

    @Override
    //? if >=26.2 {
    public boolean canSelectAt(MouseButtonEvent event)
    //?} else {
    /*public boolean canSelectAt(int mouseX, int mouseY, int mouseButton)
    *///?}
    {
        //? if >=26.2 {
        return event.x() < this.buttonsStartX && super.canSelectAt(event);
        //?} else {
        /*return mouseX < this.buttonsStartX && super.canSelectAt(mouseX, mouseY, mouseButton);
        *///?}
    }

    @Override
    //? if >=26.2 {
    public void render(GuiContext drawContext, int mouseX, int mouseY, boolean selected)
    //?} else {
    /*public void render(GuiGraphics drawContext, int mouseX, int mouseY, boolean selected)
    *///?}
    {
        if (selected || this.isMouseOver(mouseX, mouseY))
        {
            RenderUtils.drawRect(drawContext, this.x, this.y, this.width, this.height, 0xA0707070);
        }
        else if (this.isOdd)
        {
            RenderUtils.drawRect(drawContext, this.x, this.y, this.width, this.height, 0xA0101010);
        }
        else
        {
            RenderUtils.drawRect(drawContext, this.x, this.y, this.width, this.height, 0xA0303030);
        }

        if (selected)
        {
            RenderUtils.drawOutline(drawContext, this.x, this.y, this.width, this.height, 0xFFE0E0E0);
        }

        // 显示仓库名称 + 坐标，右侧保留彩色维度/新鲜度标签
        this.tagHits.clear();
        int right = this.buttonsStartX - 6;
        int tagY = this.y + (this.height - AreaStatusTags.tagHeight()) / 2;
        String world = this.entryData.world();
        String status = AreaStatusTags.warningStatusForArea(this.entryData.warehouseId(), null);
        String statusLabel = AreaStatusTags.statusLabel(status);
        String dimensionLabel = world != null && !world.isEmpty()
                ? AreaStatusTags.dimensionLabel(world) : null;
        int tagsWidth = 0;
        if (dimensionLabel != null) tagsWidth += AreaStatusTags.tagWidth(dimensionLabel);
        if (statusLabel != null) {
            if (tagsWidth > 0) tagsWidth += AreaStatusTags.tagGap();
            tagsWidth += AreaStatusTags.tagWidth(statusLabel);
        }
        int tagX = Math.max(this.x + 2, right - tagsWidth);

        String display = String.format("%s  [%d,%d,%d]~[%d,%d,%d]",
                this.entryData.name(),
                this.entryData.x1(), this.entryData.y1(), this.entryData.z1(),
                this.entryData.x2(), this.entryData.y2(), this.entryData.z2());
        String clipped = MaterialListLayout.clipText(display, Math.max(0, tagX - this.x - 6),
                fi.dy.masa.malilib.util.StringUtils::getStringWidth).text();
        this.drawString(drawContext, this.x + 2, this.y + 7, 0xFFFFFFFF, clipped);

        String currentWorld = AreaStatusTags.currentDimension();
        if (dimensionLabel != null) {
            int width = AreaStatusTags.tagWidth(dimensionLabel);
            this.tagHits.add(AreaStatusTags.drawTag(drawContext, tagX, tagY, dimensionLabel,
                    AreaStatusTags.dimensionColor(world, currentWorld),
                    AreaStatusTags.dimensionTooltipKey(world, currentWorld)));
            tagX += width + AreaStatusTags.tagGap();
        }
        if (statusLabel != null) {
            this.tagHits.add(AreaStatusTags.drawTag(drawContext, tagX, tagY, statusLabel,
                    AreaStatusTags.statusColor(status), AreaStatusTags.statusTooltipKey(status)));
        }

        super.render(drawContext, mouseX, mouseY, selected);
    }

    @Override
    //? if >=26.2 {
    public void postRenderHovered(GuiContext drawContext, int mouseX, int mouseY, boolean selected)
    //?} else {
    /*public void postRenderHovered(GuiGraphics drawContext, int mouseX, int mouseY, boolean selected)
    *///?}
    {
        if (AreaStatusTags.drawHitTooltip(drawContext, mouseX, mouseY, this.tagHits)) return;
        List<String> text = new java.util.ArrayList<>();

        text.add(String.format("§l%s", this.entryData.name()));
        text.add(String.format("§7[%d,%d,%d] ~ [%d,%d,%d]",
                this.entryData.x1(), this.entryData.y1(), this.entryData.z1(),
                this.entryData.x2(), this.entryData.y2(), this.entryData.z2()));

        int sizeX = Math.abs(this.entryData.x2() - this.entryData.x1()) + 1;
        int sizeY = Math.abs(this.entryData.y2() - this.entryData.y1()) + 1;
        int sizeZ = Math.abs(this.entryData.z2() - this.entryData.z1()) + 1;
        text.add("§7" + sizeX + " x " + sizeY + " x " + sizeZ);

        String hoverWorld = this.entryData.world();
        if (hoverWorld != null && !hoverWorld.isEmpty())
        {
            text.add("§7" + fi.dy.masa.malilib.util.StringUtils.translate(
                    "syncmaterial.gui.label.area_world",
                    WidgetStagingAreaEntry.shortWorldName(hoverWorld)));
        }

        int offset = 12;
        if (GuiBase.isMouseOver(mouseX, mouseY, this.x, this.y, this.buttonsStartX - offset, this.height))
        {
            RenderUtils.drawHoverText(drawContext, mouseX, mouseY, text);
        }
    }

    private static class ButtonListener implements IButtonActionListener
    {
        private final WidgetWarehouseEntry widget;
        private final ButtonType type;

        public ButtonListener(ButtonType type, WidgetWarehouseEntry widget)
        {
            this.type = type;
            this.widget = widget;
        }

        @Override
        public void actionPerformedWithButton(ButtonBase button, int mouseButton)
        {
            if (this.type == ButtonType.DELETE)
            {
                if (hasShiftDown()) {
                    net.syncmaterial.syncmaterial.client.gui.ProjectViewEditorSupport.write(
                            net.syncmaterial.syncmaterial.core.ProjectViewScope.globalWarehouse(),
                            this.widget.entryData.warehouseId(), "DELETE_WAREHOUSE", java.util.Optional.empty(),
                            new net.syncmaterial.syncmaterial.network.StagingAreaConfigC2SPacket(
                                    "", "DELETE_WAREHOUSE", this.widget.entryData.warehouseId(),
                                    java.util.Optional.empty()), this.widget.saveTracker);
                    // 刷新列表
                    this.widget.parent.getWarehouseGui().requestRefresh();
                } else {
                    fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                        fi.dy.masa.malilib.gui.Message.MessageType.WARNING,
                        fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.hint.hold_shift_delete"));
                }
            }
            else if (this.type == ButtonType.EDIT)
            {
                // 进入准星选区编辑仓库
                this.widget.parent.getWarehouseGui().startEditWarehouse(this.widget.entryData);
            }
            else if (this.type == ButtonType.TOGGLE_RENDER)
            {
                if (!net.syncmaterial.syncmaterial.client.config.Configs.Generic.WAREHOUSE_RENDER_ENABLED.getBooleanValue()) {
                    return;
                }
                int warehouseId = this.widget.entryData.warehouseId();
                String serverKey = net.syncmaterial.syncmaterial.client.render.StagingAreaRenderer.getServerKey();
                boolean nowHidden = !net.syncmaterial.syncmaterial.client.config.Configs
                        .isWarehouseHidden(serverKey, warehouseId);
                net.syncmaterial.syncmaterial.client.config.Configs
                        .setWarehouseHidden(serverKey, warehouseId, nowHidden);
                button.setDisplayString(renderToggleLabel(warehouseId));
            }
        }

        private static boolean hasShiftDown() {
            var window = net.minecraft.client.Minecraft.getInstance().getWindow();
            //? if >=26.2 {
            return com.mojang.blaze3d.platform.InputConstants.isKeyDown(window,
                    org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_SHIFT);
            //?} else {
            /*return com.mojang.blaze3d.platform.InputConstants.isKeyDown(window.getWindow(),
                    org.lwjgl.glfw.GLFW.GLFW_KEY_LEFT_SHIFT);
            *///?}
        }

        public enum ButtonType
        {
            // TOGGLE_RENDER 的文字随开关状态变化，实际标签由 renderToggleLabel() 动态生成
            TOGGLE_RENDER (""),
            EDIT    (GuiBase.TXT_AQUA + fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.button.edit")),
            DELETE  (GuiBase.TXT_RED + fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.button.shift_delete"));

            private final String labelKey;

            ButtonType(String labelKey)
            {
                this.labelKey = labelKey;
            }

            public String getDisplayName()
            {
                return this.labelKey;
            }
        }
    }
}
