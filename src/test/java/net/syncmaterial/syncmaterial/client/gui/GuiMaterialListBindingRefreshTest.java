package net.syncmaterial.syncmaterial.client.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import java.lang.reflect.Field;
import java.util.List;
import net.syncmaterial.syncmaterial.client.gui.widgets.WidgetListMaterialList;
import org.junit.jupiter.api.Test;

/**
 * 绑定恢复的刷新频率回归：首次可见同步一次、后续点击 tick 幂等，子界面返回后也只同步一次。
 * 目录回调只重建一次列表，且空选择不构造全材料 ID 集合。
 */
class GuiMaterialListBindingRefreshTest {

    @Test
    void firstResumeSyncsAndLaterResumeIsIdempotent() {
        Fixture fixture = fixture();
        fixture.gui().resumeBinding();

        assertEquals("Project", field(fixture.gui(), "title"));
        verify(fixture.widget(), times(1)).refreshEntries();

        fixture.gui().resumeBinding();
        verify(fixture.widget(), times(1)).refreshEntries();
    }

    @Test
    void constructorBoundScreenStillGetsOneInitialSync() {
        Fixture fixture = fixture();
        setField(fixture.gui(), "materialBinding", mock(SyncMaterialList.Binding.class));

        fixture.gui().resumeBinding();
        verify(fixture.widget(), times(1)).refreshEntries();
        fixture.gui().resumeBinding();
        verify(fixture.widget(), times(1)).refreshEntries();
    }

    @Test
    void suspendAndReopenRebindsAndRefreshesExactlyOnce() {
        Fixture fixture = fixture();
        fixture.gui().resumeBinding();
        verify(fixture.widget(), times(1)).refreshEntries();

        fixture.gui().suspendBinding();
        fixture.gui().resumeBinding();

        verify(fixture.model(), times(2)).bind(any(), any());
        verify(fixture.widget(), times(2)).refreshEntries();
        fixture.gui().resumeBinding();
        verify(fixture.widget(), times(2)).refreshEntries();
    }

    @Test
    void catalogUpdateRefreshesOnceAndDropsStaleSelection() {
        Fixture fixture = fixture();
        MaterialListEntry present = mock(MaterialListEntry.class);
        when(present.getDatabaseId()).thenReturn(1);
        when(fixture.model().getMaterialsAll()).thenReturn(ImmutableList.of(present));
        fixture.gui().getSelectedMaterialIds().add(1);
        fixture.gui().getSelectedMaterialIds().add(2);

        fixture.gui().onMaterialCatalogUpdated();

        assertEquals(List.of(1), fixture.gui().getSelectedMaterialIds());
        verify(fixture.widget(), times(1)).refreshEntries();
    }

    @Test
    void emptySelectionDoesNotEnumerateCatalogIds() {
        Fixture fixture = fixture();
        when(fixture.model().getMaterialsAll())
                .thenThrow(new AssertionError("空选择不应构造全材料 ID 集合"));
        when(fixture.model().getAreaFreshness()).thenReturn(ImmutableList.of());
        when(fixture.model().hasAreaOverlap()).thenReturn(false);

        fixture.gui().onMaterialCatalogUpdated();

        verify(fixture.widget(), times(1)).refreshEntries();
    }

    private static Fixture fixture() {
        GuiMaterialList gui = mock(GuiMaterialList.class, CALLS_REAL_METHODS);
        SyncMaterialList model = mock(SyncMaterialList.class);
        when(model.getSchematicId()).thenReturn("project-a");
        when(model.getTitle()).thenReturn("Project");
        when(model.getMaterialsAll()).thenReturn(ImmutableList.of());
        when(model.getAreaFreshness()).thenReturn(ImmutableList.of());
        when(model.hasAreaOverlap()).thenReturn(false);
        when(model.bind(any(), any())).thenAnswer(ignored -> (SyncMaterialList.Binding) () -> {});
        WidgetListMaterialList widget = mock(WidgetListMaterialList.class);

        setField(gui, "materialList", model);
        setField(gui, "widget", widget);
        setField(gui, "previewMode", false);
        setField(gui, "isOwner", true);
        setField(gui, "isMainOwner", true);
        setField(gui, "selectedMaterials", new MaterialSelection());
        setField(gui, "freshnessWarnings", ImmutableList.of());
        setField(gui, "bindingSyncPending", true);
        return new Fixture(gui, model, widget);
    }

    private static void setField(Object target, String name, Object value) {
        Field field = findField(target.getClass(), name);
        try {
            field.setAccessible(true);
            field.set(target, value);
        } catch (IllegalAccessException failure) {
            throw new AssertionError(failure);
        }
    }

    private static Object field(Object target, String name) {
        try {
            return findField(target.getClass(), name).get(target);
        } catch (IllegalAccessException failure) {
            throw new AssertionError(failure);
        }
    }

    private static Field findField(Class<?> type, String name) {
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        throw new AssertionError("missing field " + name);
    }

    private record Fixture(GuiMaterialList gui, SyncMaterialList model, WidgetListMaterialList widget) {}
}
