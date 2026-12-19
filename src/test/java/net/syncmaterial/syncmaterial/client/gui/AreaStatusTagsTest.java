package net.syncmaterial.syncmaterial.client.gui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AreaStatusTagsTest {
    @Test
    void dimensionTooltipsDistinguishCurrentAndOtherDimension() {
        assertEquals("syncmaterial.gui.tooltip.dimension.current",
                AreaStatusTags.dimensionTooltipKey("minecraft:overworld", "minecraft:overworld"));
        assertEquals("syncmaterial.gui.tooltip.dimension.other",
                AreaStatusTags.dimensionTooltipKey("minecraft:the_nether", "minecraft:overworld"));
        assertEquals("syncmaterial.gui.tooltip.dimension.other",
                AreaStatusTags.dimensionTooltipKey("minecraft:overworld", null));
        assertNotEquals(AreaStatusTags.dimensionColor("minecraft:overworld", "minecraft:overworld"),
                AreaStatusTags.dimensionColor("minecraft:the_nether", "minecraft:overworld"));
    }

    @Test
    void warningTagsMapToDistinctLabelsColorsAndTooltips() {
        assertNull(AreaStatusTags.statusLabel(null));
        for (String status : new String[]{"stale", "unknown", "opaque"}) {
            assertEquals(fi.dy.masa.malilib.util.StringUtils.translate(
                    "syncmaterial.gui.tag." + (status.equals("unknown") ? "pending"
                            : status.equals("opaque") ? "unverified" : "stale")),
                    AreaStatusTags.statusLabel(status));
            assertEquals("syncmaterial.gui.tooltip.tag." + (status.equals("unknown") ? "pending"
                    : status.equals("opaque") ? "unverified" : "stale"),
                    AreaStatusTags.statusTooltipKey(status));
        }
        assertNotEquals(AreaStatusTags.statusColor("stale"), AreaStatusTags.statusColor("unknown"));
        assertNotEquals(AreaStatusTags.statusColor("stale"), AreaStatusTags.statusColor("opaque"));
        assertEquals("syncmaterial.gui.tooltip.tag.pending",
                AreaStatusTags.statusTooltipKey("unexpected"));
    }

    @Test
    void customDimensionFallsBackToShortWorldName() {
        assertEquals("custom_dim", AreaStatusTags.dimensionLabel("mod:custom_dim"));
    }
}
