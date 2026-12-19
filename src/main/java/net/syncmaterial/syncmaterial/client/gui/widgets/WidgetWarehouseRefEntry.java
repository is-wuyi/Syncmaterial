
package net.syncmaterial.syncmaterial.client.gui.widgets;

//? if >=26.2 {
import net.minecraft.client.input.MouseButtonEvent;
//?}


import java.util.List;
import java.util.Optional;

//? if >=26.2 {
import fi.dy.masa.malilib.render.GuiContext;
//?} else {
/*import net.minecraft.client.gui.GuiGraphics;
*///?}

import net.syncmaterial.syncmaterial.network.StagingAreaConfigC2SPacket;
import net.syncmaterial.syncmaterial.network.StagingAreaConfigResponseS2CPacket;
import net.syncmaterial.syncmaterial.client.gui.AreaStatusTags;
import net.syncmaterial.syncmaterial.client.gui.MaterialListLayout;
import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.gui.button.ButtonBase;
import fi.dy.masa.malilib.gui.button.ButtonGeneric;
import fi.dy.masa.malilib.gui.button.IButtonActionListener;
import fi.dy.masa.malilib.gui.widgets.WidgetListEntryBase;
import fi.dy.masa.malilib.render.RenderUtils;
import fi.dy.masa.malilib.util.StringUtils;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

public class WidgetWarehouseRefEntry extends WidgetListEntryBase<StagingAreaConfigResponseS2CPacket.AreaInfo>
{
    private final WidgetListWarehouseRefs parent;
    private final StagingAreaConfigResponseS2CPacket.AreaInfo entryData;
    private final boolean isOdd;
    private final int buttonsStartX;
    private final List<AreaStatusTags.Hit> tagHits = new java.util.ArrayList<>();
    private final net.syncmaterial.syncmaterial.client.gui.EditorSaveTracker saveTracker =
            new net.syncmaterial.syncmaterial.client.gui.EditorSaveTracker();

    public WidgetWarehouseRefEntry(int x, int y, int width, int height, boolean isOdd,
            StagingAreaConfigResponseS2CPacket.AreaInfo entry, int listIndex, WidgetListWarehouseRefs parent)
    {
        super(x, y, width, height, entry, listIndex);

        this.entryData = entry;
        this.isOdd = isOdd;
        this.parent = parent;

        int posX = x + width - 2;
        int posY = y + 1;

        posX = this.createButton(posX, posY, ButtonType.REMOVE);

        this.buttonsStartX = posX;
    }

    private int createButton(int x, int y, ButtonType type)
    {
        return this.addButton(new ButtonGeneric(x, y, -1, true, type.getDisplayName()), new ButtonListener(type, this)).getX() - 1;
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

        this.tagHits.clear();
        int right = this.buttonsStartX - 6;
        int tagY = this.y + (this.height - AreaStatusTags.tagHeight()) / 2;
        String world = this.entryData.world();
        String projectId = this.parent.getSchematicId();
        String status = AreaStatusTags.warningStatusForArea(this.entryData.areaId(), projectId);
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

        String sourceTag = AreaStatusTags.sourceLabel(true);
        AreaStatusTags.drawTag(drawContext, this.x + 2, tagY, sourceTag,
                AreaStatusTags.sourceColor(true), null);
        int cursorX = this.x + 2 + AreaStatusTags.tagWidth(sourceTag) + 4;

        // 名称 + 坐标
        String display = StringUtils.translate("syncmaterial.gui.label.area_entry_display",
                this.entryData.name(),
                this.entryData.x1(), this.entryData.y1(), this.entryData.z1(),
                this.entryData.x2(), this.entryData.y2(), this.entryData.z2());
        String clipped = MaterialListLayout.clipText(display, Math.max(0, tagX - cursorX - 4),
                StringUtils::getStringWidth).text();
        this.drawString(drawContext, cursorX, this.y + 7, 0xFFFFFFFF, clipped);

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
        text.add(StringUtils.translate("syncmaterial.gui.label.area_coords",
                this.entryData.x1(), this.entryData.y1(), this.entryData.z1(),
                this.entryData.x2(), this.entryData.y2(), this.entryData.z2()));

        int sizeX = Math.abs(this.entryData.x2() - this.entryData.x1()) + 1;
        int sizeY = Math.abs(this.entryData.y2() - this.entryData.y1()) + 1;
        int sizeZ = Math.abs(this.entryData.z2() - this.entryData.z1()) + 1;
        text.add("§7" + StringUtils.translate("syncmaterial.gui.label.size", sizeX, sizeY, sizeZ));

        int offset = 12;
        if (GuiBase.isMouseOver(mouseX, mouseY, this.x, this.y, this.buttonsStartX - offset, this.height))
        {
            RenderUtils.drawHoverText(drawContext, mouseX, mouseY, text);
        }
    }

    private enum ButtonType
    {
        REMOVE(GuiBase.TXT_RED + StringUtils.translate("syncmaterial.gui.button.remove_warehouse_ref"));

        private final String label;

        ButtonType(String label) { this.label = label; }
        public String getDisplayName() { return this.label; }
    }

    private static class ButtonListener implements IButtonActionListener
    {
        private final WidgetWarehouseRefEntry widget;
        private final ButtonType type;

        public ButtonListener(ButtonType type, WidgetWarehouseRefEntry widget)
        {
            this.type = type;
            this.widget = widget;
        }

        @Override
        public void actionPerformedWithButton(ButtonBase button, int mouseButton)
        {
            if (this.type == ButtonType.REMOVE)
            {
                String schematicId = this.widget.parent.getSchematicId();
                int warehouseId = this.widget.entryData.areaId();
                net.syncmaterial.syncmaterial.client.gui.ProjectViewEditorSupport.write(
                        net.syncmaterial.syncmaterial.core.ProjectViewScope.project(schematicId), warehouseId,
                        "REMOVE_WAREHOUSE_REF", Optional.empty(),
                        new StagingAreaConfigC2SPacket(schematicId, "REMOVE_WAREHOUSE_REF", warehouseId, Optional.empty()),
                        this.widget.saveTracker);
            }
        }
    }
}
