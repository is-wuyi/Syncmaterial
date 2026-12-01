package net.syncmaterial.syncmaterial.client.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class MaterialListHudTitleTest {
    @Test
    void collectionTitleContainsActiveProjectName() {
        assertEquals("Project A · " + fi.dy.masa.malilib.util.StringUtils.translate(
                "syncmaterial.gui.title.material_list"),
                MaterialListHudRenderer.titleText("Project A", false));
    }

    @Test
    void pickupTitleContainsActiveProjectName() {
        assertEquals("Project A · " + fi.dy.masa.malilib.util.StringUtils.translate(
                "syncmaterial.gui.title.material_list_pickup"),
                MaterialListHudRenderer.titleText("Project A", true));
    }

    @Test
    void missingProjectNameKeepsOriginalTitle() {
        assertEquals(fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.title.material_list"),
                MaterialListHudRenderer.titleText("", false));
        assertEquals(fi.dy.masa.malilib.util.StringUtils.translate("syncmaterial.gui.title.material_list_pickup"),
                MaterialListHudRenderer.titleText(null, true));
    }
}
