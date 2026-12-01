package net.syncmaterial.syncmaterial.client.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import java.lang.reflect.Field;
import net.syncmaterial.syncmaterial.client.gui.widgets.WidgetListMaterialList;
import net.syncmaterial.syncmaterial.network.RescanStagingAreaC2SPacket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class GuiMaterialListPreviewTest {
    private MockedStatic<fi.dy.masa.malilib.util.InfoUtils> info;

    @BeforeEach
    void setUp() {
        this.info = org.mockito.Mockito.mockStatic(fi.dy.masa.malilib.util.InfoUtils.class);
    }

    @AfterEach
    void tearDown() {
        this.info.close();
    }

    @Test
    void previewBlocksDirectWriteMethodsAndOwnerPrivileges() {
        GuiMaterialList gui = gui(true);
        SyncMaterialList model = gui.getMaterialList();

        assertTrue(gui.isPreviewMode());
        assertFalse(gui.isOwner());
        assertFalse(gui.isMainOwner());
        assertFalse(gui.refreshStagingAreas());
        gui.toggleSelfClaim();
        gui.openAssignDialog();
        gui.openKickDialog();
        gui.openTransfer();

        verify(model, never()).sendPacket(any());
    }

    @Test
    void catalogUpdateKeepsPreviewTitleMarker() {
        GuiMaterialList gui = gui(true);
        SyncMaterialList model = gui.getMaterialList();
        when(model.getTitle()).thenReturn("Project B");
        when(model.getMaterialsAll()).thenReturn(ImmutableList.of());
        when(model.getAreaFreshness()).thenReturn(ImmutableList.of());
        WidgetListMaterialList list = mock(WidgetListMaterialList.class);
        setField(gui, "widget", list);
        setField(gui, "selectedMaterials", new MaterialSelection());
        setField(gui, "freshnessWarnings", ImmutableList.of());

        gui.onMaterialCatalogUpdated();

        String expected = "[" + fi.dy.masa.malilib.util.StringUtils.translate(
                "syncmaterial.gui.label.preview") + "] Project B";
        assertEquals(expected, getField(gui, "title"));
    }

    @Test
    void activeMaterialListKeepsItsRefreshOperation() {
        GuiMaterialList gui = gui(false);

        assertTrue(gui.refreshStagingAreas());

        verify(gui.getMaterialList()).sendPacket(any(RescanStagingAreaC2SPacket.class));
    }

    private static GuiMaterialList gui(boolean preview) {
        GuiMaterialList gui = mock(GuiMaterialList.class, CALLS_REAL_METHODS);
        SyncMaterialList model = mock(SyncMaterialList.class);
        when(model.getSchematicId()).thenReturn("project-b");
        setField(gui, "materialList", model);
        setField(gui, "previewMode", preview);
        setField(gui, "isOwner", true);
        setField(gui, "isMainOwner", true);
        return gui;
    }

    private static void setField(Object target, String name, Object value) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (IllegalAccessException failure) {
                throw new AssertionError(failure);
            }
        }
        throw new AssertionError("missing field " + name);
    }

    private static Object getField(Object target, String name) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (IllegalAccessException failure) {
                throw new AssertionError(failure);
            }
        }
        throw new AssertionError("missing field " + name);
    }
}
