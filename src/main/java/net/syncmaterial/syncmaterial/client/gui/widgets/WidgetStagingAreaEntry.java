
/*
 * This file is part of SyncMaterial, licensed under GNU Lesser General Public License v3 (LGPL-3.0).
 * Original code from Litematica by masa (https://github.com/sakura-kyoko/litematica)
 * Licensed under LGPL-3.0: https://www.gnu.org/licenses/lgpl-3.0.html
 * Modified for SyncMaterial: replaced SelectionManager with StagingAreaManager, added network sync.
 */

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

import net.syncmaterial.syncmaterial.client.gui.GuiStagingAreaEditorSubRegion;
import net.syncmaterial.syncmaterial.client.gui.GuiStagingAreaEditorNormal;
import net.syncmaterial.syncmaterial.client.gui.StagingAreaEditorGui;
import net.syncmaterial.syncmaterial.client.gui.StagingAreaEntry;
import net.syncmaterial.syncmaterial.client.gui.AreaStatusTags;
import net.syncmaterial.syncmaterial.client.gui.MaterialListLayout;
import net.syncmaterial.syncmaterial.network.StagingAreaConfigC2SPacket.AreaData;
import net.syncmaterial.syncmaterial.selection.AreaSelection;
import net.syncmaterial.syncmaterial.selection.Box;
import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.gui.GuiTextInputFeedback;
import fi.dy.masa.malilib.gui.button.ButtonBase;
import fi.dy.masa.malilib.gui.button.ButtonGeneric;
import fi.dy.masa.malilib.gui.button.IButtonActionListener;
import fi.dy.masa.malilib.gui.widgets.WidgetListEntryBase;
import fi.dy.masa.malilib.interfaces.IStringConsumerFeedback;
import fi.dy.masa.malilib.render.RenderUtils;

public class WidgetStagingAreaEntry extends WidgetListEntryBase<StagingAreaEntry>
{
    private final WidgetListStagingAreas parent;
    private final StagingAreaEntry entryData;
    private final boolean isOdd;
    private final int buttonsStartX;
    private final List<AreaStatusTags.Hit> tagHits = new java.util.ArrayList<>();
    public WidgetStagingAreaEntry(int x, int y, int width, int height, boolean isOdd,
            StagingAreaEntry entry, int listIndex, AreaSelection selection, WidgetListStagingAreas parent)
    {
        super(x, y, width, height, entry, listIndex);

        this.entryData = entry;
        this.isOdd = isOdd;
        this.parent = parent;

        int posX = x + width - 2;
        int posY = y + 1;

        posX = this.createButton(posX, posY, ButtonListener.ButtonType.REMOVE);
        posX = this.createButton(posX, posY, ButtonListener.ButtonType.CONFIGURE);
        posX = this.createButton(posX, posY, ButtonListener.ButtonType.RENAME);

        this.buttonsStartX = posX;
    }

    private int createButton(int x, int y, ButtonListener.ButtonType type)
    {
        return this.addButton(new ButtonGeneric(x, y, -1, true, type.getDisplayName()), new ButtonListener(type, this)).getX() - 1;
    }

    /** 维度 ID 去掉命名空间前缀，界面上更紧凑 */
    public static String shortWorldName(String worldId)
    {
        int idx = worldId.indexOf(':');
        return idx >= 0 && idx < worldId.length() - 1 ? worldId.substring(idx + 1) : worldId;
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
        // Draw a lighter background for the hovered and the selected entry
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

        // 来源标签、名称坐标与右侧彩色维度/新鲜度标签，窄行时优先保留标签
        this.tagHits.clear();
        int right = this.buttonsStartX - 6;
        int tagY = this.y + (this.height - AreaStatusTags.tagHeight()) / 2;
        String world = this.entryData.world();
        Integer serverId = this.parent.getEditorGui().getAreaServerId(this.entryData.name());
        String status = serverId == null ? null
                : AreaStatusTags.warningStatusForArea(serverId, this.parent.getEditorGui().getSchematicId());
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

        String sourceTag = AreaStatusTags.sourceLabel(false);
        AreaStatusTags.drawTag(drawContext, this.x + 2, tagY, sourceTag,
                AreaStatusTags.sourceColor(false), null);
        int cursorX = this.x + 2 + AreaStatusTags.tagWidth(sourceTag) + 4;
        String display = fi.dy.masa.malilib.util.StringUtils.translate(
                "syncmaterial.gui.label.area_entry_display",
                this.entryData.name(),
                this.entryData.x1(), this.entryData.y1(), this.entryData.z1(),
                this.entryData.x2(), this.entryData.y2(), this.entryData.z2());
        String clipped = MaterialListLayout.clipText(display, Math.max(0, tagX - cursorX - 4),
                fi.dy.masa.malilib.util.StringUtils::getStringWidth).text();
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
        text.add(fi.dy.masa.malilib.util.StringUtils.translate(
                "syncmaterial.gui.label.area_coords",
                this.entryData.x1(), this.entryData.y1(), this.entryData.z1(),
                this.entryData.x2(), this.entryData.y2(), this.entryData.z2()));

        int sizeX = Math.abs(this.entryData.x2() - this.entryData.x1()) + 1;
        int sizeY = Math.abs(this.entryData.y2() - this.entryData.y1()) + 1;
        int sizeZ = Math.abs(this.entryData.z2() - this.entryData.z1()) + 1;
        text.add("§7" + fi.dy.masa.malilib.util.StringUtils.translate(
                "syncmaterial.gui.label.size", sizeX, sizeY, sizeZ));

        String world = this.entryData.world();
        if (world != null && !world.isEmpty())
        {
            text.add("§7" + fi.dy.masa.malilib.util.StringUtils.translate(
                    "syncmaterial.gui.label.area_world", shortWorldName(world)));
        }

        int offset = 12;
        if (GuiBase.isMouseOver(mouseX, mouseY, this.x, this.y, this.buttonsStartX - offset, this.height))
        {
            RenderUtils.drawHoverText(drawContext, mouseX, mouseY, text);
        }
    }

    private static class ButtonListener implements IButtonActionListener
    {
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

        private final WidgetStagingAreaEntry widget;
        private final ButtonType type;

        public ButtonListener(ButtonType type, WidgetStagingAreaEntry widget)
        {
            this.type = type;
            this.widget = widget;
        }

        @Override
        public void actionPerformedWithButton(ButtonBase button, int mouseButton)
        {
            if (this.type == ButtonType.RENAME)
            {
                String title = fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.title.rename_area");
                String name = this.widget.entryData.name();
                AreaRenamer renamer = new AreaRenamer(this.widget.entryData, this.widget.parent.getEditorGui());
                GuiBase.openGui(new GuiTextInputFeedback(160, title, name, (net.minecraft.client.gui.screens.Screen) this.widget.parent.getEditorGui(), renamer));
            }
            else if (this.type == ButtonType.CONFIGURE)
            {
                AreaSelection selection = this.widget.parent.getSelection();
                Box box = selection.getSubRegionBox(this.widget.entryData.name());
                if (box != null)
                {
                    selection.setSelectedSubRegionBox(box.getName());
                    GuiStagingAreaEditorSubRegion sub = new GuiStagingAreaEditorSubRegion(
                            selection, box, null, this.widget.parent.getEditorGui().getSchematicId());
                    sub.setParent(net.syncmaterial.syncmaterial.client.ClientScreenAccess.currentScreen(
                            net.minecraft.client.Minecraft.getInstance()));
                    GuiBase.openGui(sub);
                }
            }
            else if (this.type == ButtonType.REMOVE)
            {
                if (hasShiftDown()) {
                    this.widget.parent.getEditorGui().deleteArea(this.widget.entryData.areaId());
                } else {
                    // 显示提示：需要按住 Shift
                    fi.dy.masa.malilib.util.InfoUtils.showGuiOrActionBarMessage(
                        fi.dy.masa.malilib.gui.Message.MessageType.WARNING,
                        fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.hint.hold_shift_delete"));
                }
            }
        }

        public enum ButtonType
        {
            RENAME          (fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.button.rename")),
            CONFIGURE       (fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.button.configure")),
            REMOVE          (GuiBase.TXT_RED + fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.button.shift_delete"));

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

    private static class AreaRenamer implements IStringConsumerFeedback
    {
        private final StagingAreaEntry entry;
        private final StagingAreaEditorGui gui;

        public AreaRenamer(StagingAreaEntry entry, StagingAreaEditorGui gui)
        {
            this.entry = entry;
            this.gui = gui;
        }

        @Override
        public boolean setString(String newName)
        {
            if (newName == null || newName.trim().isEmpty())
            {
                return false;
            }

            // 用服务端真实主键，而非列表序号（entry.areaId() 是列表内的序号，
            // 发给服务端会改到 id 相同的另一区域，或匹配不到而静默失败）。
            Integer serverId = this.gui.getAreaServerId(this.entry.name());
            if (serverId == null)
            {
                return false;
            }

            var data = new AreaData(newName.trim(),
                    this.entry.x1(), this.entry.y1(), this.entry.z1(),
                    this.entry.x2(), this.entry.y2(), this.entry.z2(),
                    Optional.ofNullable(this.entry.world()));
            ((GuiStagingAreaEditorNormal) this.gui).renameArea(serverId, data);
            return true;
        }
    }
}
