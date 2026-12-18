package net.syncmaterial.syncmaterial.client.gui;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 玩家选择弹窗的输入、提交条件、空态与禁用原因合同。 */
class PlayerSelectDialogStateTest {
    private static final String NO_MATERIALS = "syncmaterial.gui.hint.no_materials";
    private static final String SELECT_MATERIALS = "syncmaterial.gui.hint.select_materials_first";
    private static final String SELECT_PLAYER = "syncmaterial.gui.label.please_select_player";
    private static final String NO_PLAYERS = "syncmaterial.gui.hint.select_player";
    private static final String NO_DEPUTY = "syncmaterial.gui.label.deputy_owner_none";
    private static final String REMOVE_DEPUTY_HINT = "syncmaterial.gui.hint.remove_deputy";

    @Test
    void focusedSearchEnterNeverSubmits() {
        assertFalse(GuiPlayerSelectDialog.confirmOnEnter(true, false, true),
                "搜索框聚焦时 Enter 只能交给文本框，不能触发确认");
        assertFalse(GuiPlayerSelectDialog.confirmOnEnter(true, false, false));
        assertFalse(GuiPlayerSelectDialog.confirmOnEnter(false, true, true),
                "已提交等待响应时 Enter 不得重复提交");
        assertFalse(GuiPlayerSelectDialog.confirmOnEnter(false, false, false),
                "不可提交时 Enter 不得提交");
        assertTrue(GuiPlayerSelectDialog.confirmOnEnter(false, false, true));
    }

    @Test
    void assignSupportsMultiplePlayersAndNeedsSelectedMaterials() {
        assertTrue(GuiPlayerSelectDialog.usesMaterials("ASSIGN"));
        assertTrue(GuiPlayerSelectDialog.canSubmit("ASSIGN", false, 2, 2, true));
        assertFalse(GuiPlayerSelectDialog.canSubmit("ASSIGN", false, 0, 2, true));
        assertFalse(GuiPlayerSelectDialog.canSubmit("ASSIGN", false, 2, 0, true));
        assertFalse(GuiPlayerSelectDialog.canSubmit("ASSIGN", false, 2, 2, false));
        assertFalse(GuiPlayerSelectDialog.canSubmit("ASSIGN", true, 2, 2, true));
    }

    @Test
    void kickAllowsMultiplePlayersButNeedsMaterials() {
        assertTrue(GuiPlayerSelectDialog.usesMaterials("KICK"));
        assertTrue(GuiPlayerSelectDialog.canSubmit("KICK", false, 2, 2, true),
                "移除认领按玩家逐目标提交，支持同时勾选多名玩家");
        assertFalse(GuiPlayerSelectDialog.canSubmit("KICK", false, 0, 2, true));
        assertFalse(GuiPlayerSelectDialog.canSubmit("KICK", false, 2, 0, true));
        assertFalse(GuiPlayerSelectDialog.canSubmit("KICK", false, 2, 2, false));
    }

    @Test
    void ownerActionsOnlyNeedPlayers() {
        assertFalse(GuiPlayerSelectDialog.usesMaterials("TRANSFER"));
        assertFalse(GuiPlayerSelectDialog.usesMaterials("ADD_DEPUTY"));
        assertFalse(GuiPlayerSelectDialog.usesMaterials("REMOVE_DEPUTY"));
        assertTrue(GuiPlayerSelectDialog.canSubmit("TRANSFER", false, 1, 0, false));
        assertTrue(GuiPlayerSelectDialog.canSubmit("ADD_DEPUTY", false, 2, 0, false));
        assertTrue(GuiPlayerSelectDialog.canSubmit("REMOVE_DEPUTY", false, 2, 0, false));
        assertFalse(GuiPlayerSelectDialog.canSubmit("TRANSFER", false, 0, 0, false));
    }

    @Test
    void disabledReasonsExplainEmptyMaterialsAndPlayers() {
        assertEquals(NO_MATERIALS,
                GuiPlayerSelectDialog.disabledReasonKey("ASSIGN", 0, 0, false));
        assertEquals(SELECT_MATERIALS,
                GuiPlayerSelectDialog.disabledReasonKey("ASSIGN", 2, 0, true));
        assertEquals(SELECT_PLAYER,
                GuiPlayerSelectDialog.disabledReasonKey("ASSIGN", 0, 1, true));
        assertNull(GuiPlayerSelectDialog.disabledReasonKey("ASSIGN", 2, 2, true));
        assertEquals(SELECT_MATERIALS,
                GuiPlayerSelectDialog.disabledReasonKey("KICK", 2, 0, true));
        assertEquals(NO_MATERIALS,
                GuiPlayerSelectDialog.disabledReasonKey("KICK", 2, 0, false));
        assertEquals(SELECT_PLAYER,
                GuiPlayerSelectDialog.disabledReasonKey("KICK", 0, 1, true));
        assertNull(GuiPlayerSelectDialog.disabledReasonKey("KICK", 2, 2, true));
        assertEquals(SELECT_PLAYER,
                GuiPlayerSelectDialog.disabledReasonKey("TRANSFER", 0, 0, true));
        assertEquals(REMOVE_DEPUTY_HINT,
                GuiPlayerSelectDialog.disabledReasonKey("REMOVE_DEPUTY", 0, 0, true));
    }

    @Test
    void emptyPlayerListUsesExplicitEmptyState() {
        assertEquals(NO_PLAYERS, GuiPlayerSelectDialog.emptyStateKey("ASSIGN"));
        assertEquals(NO_PLAYERS, GuiPlayerSelectDialog.emptyStateKey("KICK"));
        assertEquals(NO_PLAYERS, GuiPlayerSelectDialog.emptyStateKey("TRANSFER"));
        assertEquals(NO_PLAYERS, GuiPlayerSelectDialog.emptyStateKey("ADD_DEPUTY"));
        assertEquals(NO_DEPUTY, GuiPlayerSelectDialog.emptyStateKey("REMOVE_DEPUTY"));
    }

    @Test
    void modeHintsExplainSingleTargetAndMultiAssignment() {
        assertEquals("syncmaterial.gui.hint.assign_to_player",
                GuiPlayerSelectDialog.hintKeyForMode("ASSIGN"));
        assertEquals("syncmaterial.gui.hint.kick_from_player",
                GuiPlayerSelectDialog.hintKeyForMode("KICK"));
        assertEquals(REMOVE_DEPUTY_HINT,
                GuiPlayerSelectDialog.hintKeyForMode("REMOVE_DEPUTY"));
        assertEquals(SELECT_PLAYER,
                GuiPlayerSelectDialog.hintKeyForMode("TRANSFER"));
    }

    @Test
    void localizedCopyRenamesKickToClaimRemovalAndClarifiesAssignment() throws IOException {
        String zh = localeText("zh_cn");
        String en = localeText("en_us");
        assertTrue(zh.contains("\"syncmaterial.gui.button.kick\": \"移除认领\""), zh);
        assertTrue(zh.contains("\"syncmaterial.gui.title.select_kick_player\": \"移除认领\""), zh);
        assertTrue(zh.contains("不会移出服务器"), zh);
        assertTrue(zh.contains("可多选玩家") && zh.contains("每位选中玩家") && zh.contains("全部所选材料"), zh);
        assertTrue(zh.contains("\"syncmaterial.gui.hint.select_player\": \"暂无可选玩家\""), zh);
        assertFalse(zh.contains("踢出"), "界面文案不再使用“踢出”表述");
        assertTrue(en.contains("\"syncmaterial.gui.button.kick\": \"Remove Claims\""), en);
        assertTrue(en.contains("no server kick"), en);
        assertTrue(en.contains("each gets every selected material"), en);
        assertTrue(en.contains("\"syncmaterial.gui.hint.select_player\": \"No players available\""), en);
    }

    private static String localeText(String locale) throws IOException {
        String resource = "assets/syncmaterial/lang/" + locale + ".json";
        InputStream stream = GuiPlayerSelectDialog.class.getClassLoader().getResourceAsStream(resource);
        if (stream != null) {
            try (stream) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        Path fallback = Path.of("src/main/resources", resource);
        return Files.readString(fallback, StandardCharsets.UTF_8);
    }
}
