package net.syncmaterial.syncmaterial.client.gui;

import java.util.List;

//? if >=26.2 {
import fi.dy.masa.malilib.render.GuiContext;
//?} else {
/*import net.minecraft.client.gui.GuiGraphics;
*///?}
import fi.dy.masa.malilib.render.RenderUtils;
import fi.dy.masa.malilib.util.StringUtils;
import net.minecraft.client.Minecraft;
import net.syncmaterial.syncmaterial.client.SyncMaterialClient;
import net.syncmaterial.syncmaterial.client.gui.widgets.WidgetStagingAreaEntry;

/** Colored pill tags for area dimension/freshness and their hover explanations. */
public final class AreaStatusTags {
    private static final int TAG_HEIGHT = 12;
    private static final int TAG_PAD = 4;
    private static final int TAG_GAP = 4;

    private AreaStatusTags() {}

    public record Hit(int x, int y, int width, int height, String tooltipKey) {
        public boolean contains(int mouseX, int mouseY) {
            return mouseX >= this.x && mouseX <= this.x + this.width
                    && mouseY >= this.y && mouseY <= this.y + this.height;
        }
    }

    public static int tagWidth(String label) {
        return Minecraft.getInstance().font.width(label) + TAG_PAD * 2;
    }

    public static int tagHeight() {
        return TAG_HEIGHT;
    }

    public static int tagGap() {
        return TAG_GAP;
    }

    public static String dimensionLabel(String worldId) {
        if (worldId == null || worldId.isEmpty()) return "";
        String key = switch (worldId) {
            case "minecraft:overworld" -> "syncmaterial.gui.tag.dimension.overworld";
            case "minecraft:the_nether" -> "syncmaterial.gui.tag.dimension.the_nether";
            case "minecraft:the_end" -> "syncmaterial.gui.tag.dimension.the_end";
            default -> null;
        };
        return key != null ? StringUtils.translate(key) : WidgetStagingAreaEntry.shortWorldName(worldId);
    }

    public static String currentDimension() {
        var player = Minecraft.getInstance().player;
        return player != null
                ? net.syncmaterial.syncmaterial.compat.McCompat.dimensionId(player.level())
                : null;
    }

    public static boolean isCurrentDimension(String worldId, String currentWorld) {
        return worldId != null && currentWorld != null && worldId.equals(currentWorld);
    }

    public static int dimensionColor(String worldId, String currentWorld) {
        return isCurrentDimension(worldId, currentWorld) ? 0xE01E5F8A : 0xE05A3F8A;
    }

    public static String dimensionTooltipKey(String worldId, String currentWorld) {
        return isCurrentDimension(worldId, currentWorld)
                ? "syncmaterial.gui.tooltip.dimension.current"
                : "syncmaterial.gui.tooltip.dimension.other";
    }

    /** Warning status for an area from the active project's authoritative freshness, or null. */
    public static String warningStatusForArea(int areaId, String projectId) {
        var list = SyncMaterialClient.getActiveMaterialList();
        if (list == null) return null;
        if (projectId != null && !projectId.equals(list.getSchematicId())) return null;
        for (var warning : list.getAreaFreshness()) {
            if (warning.areaId() == areaId && warning.status() != null && !warning.status().isBlank()) {
                return warning.status();
            }
        }
        return null;
    }

    public static String statusLabel(String status) {
        if (status == null) return null;
        return switch (status) {
            case "stale" -> StringUtils.translate("syncmaterial.gui.tag.stale");
            case "unknown" -> StringUtils.translate("syncmaterial.gui.tag.pending");
            case "opaque" -> StringUtils.translate("syncmaterial.gui.tag.unverified");
            default -> null;
        };
    }

    public static int statusColor(String status) {
        if (status == null) return 0xE0454F5A;
        return switch (status) {
            case "stale" -> 0xE08A5A12;
            case "unknown" -> 0xE0454F5A;
            case "opaque" -> 0xE08A2222;
            default -> 0xE0454F5A;
        };
    }

    public static String statusTooltipKey(String status) {
        if (status == null) return "syncmaterial.gui.tooltip.tag.pending";
        return switch (status) {
            case "stale" -> "syncmaterial.gui.tooltip.tag.stale";
            case "unknown" -> "syncmaterial.gui.tooltip.tag.pending";
            case "opaque" -> "syncmaterial.gui.tooltip.tag.unverified";
            default -> "syncmaterial.gui.tooltip.tag.pending";
        };
    }

    //? if >=26.2 {
    public static Hit drawTag(GuiContext drawContext, int x, int y, String text,
                              int backgroundColor, String tooltipKey) {
    //?} else {
    /*public static Hit drawTag(GuiGraphics drawContext, int x, int y, String text,
                              int backgroundColor, String tooltipKey) {
    *///?}
        Minecraft mc = Minecraft.getInstance();
        int width = mc.font.width(text) + TAG_PAD * 2;
        drawContext.fill(x, y, x + width, y + TAG_HEIGHT, backgroundColor);
        drawContext.drawString(mc.font, text, x + TAG_PAD, y + 2, 0xFFFFFFFF, false);
        return new Hit(x, y, width, TAG_HEIGHT, tooltipKey);
    }

    public static String sourceLabel(boolean warehouse) {
        return StringUtils.translate(warehouse
                ? "syncmaterial.gui.label.material_list.title.warehouse"
                : "syncmaterial.gui.label.material_list.title.staging");
    }

    public static int sourceColor(boolean warehouse) {
        return warehouse ? 0xE02E4E6B : 0xE02E6B2E;
    }

    //? if >=26.2 {
    public static boolean drawHitTooltip(GuiContext drawContext, int mouseX, int mouseY, List<Hit> hits) {
    //?} else {
    /*public static boolean drawHitTooltip(GuiGraphics drawContext, int mouseX, int mouseY, List<Hit> hits) {
    *///?}
        for (Hit hit : hits) {
            if (hit.contains(mouseX, mouseY)) {
                RenderUtils.drawHoverText(drawContext, mouseX, mouseY,
                        List.of(StringUtils.translate(hit.tooltipKey())));
                return true;
            }
        }
        return false;
    }
}
