package net.syncmaterial.syncmaterial.client.gui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
//? if >=26.2 {
import fi.dy.masa.malilib.render.GuiContext;
//?} else {
/*import net.minecraft.client.gui.GuiGraphics;
*///?}

import fi.dy.masa.malilib.config.HudAlignment;
import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.util.GuiUtils;
import fi.dy.masa.malilib.util.StringUtils;
import net.syncmaterial.syncmaterial.client.InventoryScanner;
import net.syncmaterial.syncmaterial.client.infohud.IInfoHudRenderer;
import net.syncmaterial.syncmaterial.client.infohud.RenderPhase;
import net.syncmaterial.syncmaterial.client.session.ClientSessionManager;
import net.syncmaterial.syncmaterial.core.ProjectProgressMaterialView;

public class MaterialListHudRenderer implements IInfoHudRenderer {
    protected final MaterialListBase materialList;
    protected final MaterialListSorter sorter;
    // 分闸：独立于 Configs.Generic.HUD_ENABLED 总闸，默认开启
    protected boolean shouldRender = true;

    public MaterialListHudRenderer(MaterialListBase materialList) {
        this.materialList = materialList;
        this.sorter = new MaterialListSorter(materialList);
    }

    @Override
    public boolean getShouldRenderText(RenderPhase phase) {
        return false;
    }

    @Override
    public boolean getShouldRenderCustom() {
        return this.shouldRender;
    }

    @Override
    public boolean shouldRenderInGuis() {
        return true;
    }

    public void toggleShouldRender() {
        this.shouldRender = !this.shouldRender;
    }

    public boolean getShouldRender() {
        return this.shouldRender;
    }

    public void setShouldRender(boolean value) {
        this.shouldRender = value;
    }

    /**
     * 26.2 的 malilib 移除了 GuiUtils/getHudOffsetForPotions，此处内联其实现
     * （照搬 malilib 0.25.x 的逻辑：TOP_RIGHT 对齐时为药水效果图标让位，其余对齐不偏移）。
     */
    private static int getHudOffsetForPotions(fi.dy.masa.malilib.config.HudAlignment alignment, double scale, net.minecraft.world.entity.player.Player player)
    {
        if (alignment == fi.dy.masa.malilib.config.HudAlignment.TOP_RIGHT)
        {
            if (scale == 0d)
            {
                return 0;
            }

            java.util.Collection<net.minecraft.world.effect.MobEffectInstance> effects = player.getActiveEffects();
            int y1 = 0;
            int y2 = 0;

            for (net.minecraft.world.effect.MobEffectInstance effectInstance : effects)
            {
                net.minecraft.world.effect.MobEffect effect = effectInstance.getEffect().value();
                if (effectInstance.isVisible() && effectInstance.showIcon())
                {
                    if (effect.getCategory() == net.minecraft.world.effect.MobEffectCategory.BENEFICIAL)
                    {
                        y1 = 26;
                    }
                    else
                    {
                        y2 = 52;
                        break;
                    }
                }
            }

            return (int) (Math.max(y1, y2) / scale);
        }

        return 0;
    }

    @Override
    public List<String> getText(RenderPhase phase) {
        return Collections.emptyList();
    }

    @Override
    //? if >=26.2 {
    public int render(GuiContext drawContext, int xOffset, int yOffset, HudAlignment alignment) {
    //?} else {
    /*public int render(GuiGraphics drawContext, int xOffset, int yOffset, HudAlignment alignment) {
    *///?}
        Minecraft mc = Minecraft.getInstance();
        boolean isPickupMode = sessionPickupMode();

        // 每次渲染都从当前材料列表重新投影：没有 2 秒缓存，也没有"上次渲染的列表"。
        // 模式切换、目录/进度推送和背包变化都必须在同一帧反映出来。
        List<MaterialListEntry> entries = this.materialList.getMaterialsAll();
        List<ProjectProgressMaterialView> views = new ArrayList<>(entries.size());
        for (MaterialListEntry entry : entries) {
            // progressView 已经应用列表级的新鲜度闸门；HUD 与 GUI 行状态使用同一份结果。
            views.add(entry.progressView(this.materialList));
        }

        // 取货模式使用本机含光标的即时样本；没有玩家可采样时才传 null 回退到视图观测。
        Map<String, Long> liveCounts = null;
        if (isPickupMode && mc.player != null) {
            liveCounts = InventoryScanner.liveCountsByItemId(mc.player);
        }

        MaterialHudProjection.Model model = MaterialHudProjection.compute(
                views, isPickupMode, liveCounts, this.materialList.isPreparationKnown(),
                this.materialList.hasStagingAreas());

        String warning = this.warningText(model);
        Font font = mc.font;
        int scaledWidth = GuiUtils.getScaledWindowWidth();
        int scaledHeight = GuiUtils.getScaledWindowHeight();
        double scale = net.syncmaterial.syncmaterial.client.config.Configs.Hud.HUD_SCALE.getDoubleValue();
        boolean scaled = scale != 1.0;
        int titleWidth = Math.min(240, Math.max(80, scaledWidth / 3));

        if (model.rows().isEmpty()) {
            this.renderEmpty(drawContext, xOffset, yOffset, alignment,
                    isPickupMode, titleWidth,
                    StringUtils.translate(model.emptyState() == MaterialHudProjection.EmptyState.NONE
                            ? "syncmaterial.gui.hint.no_materials"
                            : model.emptyState().translationKey()),
                    warning);
            return 34 + (warning.isEmpty() ? 0 : 11);
        }

        List<MaterialHudProjection.Row> rows = model.rows();
        if (rows.size() > 1) {
            List<MaterialHudProjection.Row> sorted = new ArrayList<>(rows);
            sorted.sort((left, right) -> this.sorter.compare(
                    entries.get(left.index()), entries.get(right.index())));
            rows = sorted;
        }

        String shulkerBoxAbbr = StringUtils.translate("litematica.gui.label.material_list.abbr.shulker_box");
        int lineHeight = 16;
        int warehouseLineHeight = 12; // 仓库小字行高
        int warningLineHeight = 11;
        int warningHeight = warning.isEmpty() ? 0 : warningLineHeight;
        int maxLines = net.syncmaterial.syncmaterial.client.config.Configs.Hud.HUD_MAX_LINES.getIntegerValue();
        int size = Math.min(rows.size(), Math.max(0, maxLines));
        int contentHeight = (size * lineHeight) + 14 + warningHeight;
        int maxTextLength = 0;
        int maxCountLength = 0;
        int maxWarehouseTextLength = 0;
        int bgColor = net.syncmaterial.syncmaterial.client.config.Configs.Hud.HUD_BG_COLOR.getIntegerValue();
        int textColor = net.syncmaterial.syncmaterial.client.config.Configs.Hud.HUD_TEXT_COLOR.getIntegerValue();

        for (int i = 0; i < size; ++i) {
            MaterialHudProjection.Row row = rows.get(i);
            MaterialListEntry entry = entries.get(row.index());
            maxTextLength = Math.max(maxTextLength, font.width(entry.getStack().getHoverName().getString()));
            String strCount = GuiBase.TXT_RED
                    + MaterialListBase.getFormattedCountStringHud(row.count(), entry.getStack().getMaxStackSize(), shulkerBoxAbbr)
                    + GuiBase.TXT_RST;
            maxCountLength = Math.max(maxCountLength, font.width(strCount));
            if (isPickupMode && row.view().warehouse() > 0) {
                String whText = StringUtils.translate("syncmaterial.gui.label.warehouse_has", row.view().warehouse());
                maxWarehouseTextLength = Math.max(maxWarehouseTextLength, font.width(whText));
                contentHeight += warehouseLineHeight;
            }
        }

        long desiredLineLength = Math.max(
                (long) maxTextLength + maxCountLength + 30L,
                (long) maxWarehouseTextLength + 20L);
        String title = this.title(isPickupMode, font, titleWidth);
        desiredLineLength = Math.max(desiredLineLength, (long) font.width(title) + 10L);
        desiredLineLength = Math.max(desiredLineLength, (long) font.width(warning) + 10L);
        // 窄窗口/大 scale：行宽先按可用宽度收口，右对齐才不会算出负 X；
        // 放得下的正常文本保持原行宽与位置。
        int maxLineLength = clampLineLength(
                (int) Math.min(desiredLineLength, Integer.MAX_VALUE), scaledWidth, scale, xOffset);
        String displayTitle = this.title(isPickupMode, font,
                Math.min(titleWidth, textWidthBudget(maxLineLength)));

        // 参照 MaLiLib renderText：缩放后用 scaledWidth/scale 和 scaledHeight/scale 定位
        int posX, posY;
        switch (alignment) {
            case TOP_LEFT:
                posX = xOffset;
                posY = yOffset;
                break;
            case TOP_RIGHT:
                posX = rightAlignedX(scaledWidth, scale, maxLineLength, xOffset);
                posY = yOffset;
                break;
            case BOTTOM_LEFT:
                posX = xOffset;
                posY = toLogical(scaledHeight, scale) - contentHeight - yOffset;
                break;
            case BOTTOM_RIGHT:
            default:
                posX = rightAlignedX(scaledWidth, scale, maxLineLength, xOffset);
                posY = toLogical(scaledHeight, scale) - contentHeight - yOffset;
                break;
        }
        posY += getHudOffsetForPotions(alignment, scale, mc.player);

        if (scaled) {
            drawContext.pose().pushMatrix();
            drawContext.pose().scale((float) scale, (float) scale);
        }

        int x1 = posX - 2;
        int y1 = posY - 2;
        int x2 = x1 + maxLineLength + 4;
        int y2 = y1 + contentHeight + 2;
        drawContext.fill(x1, y1, x2, y2, bgColor);

        int x = posX;
        int itemY = posY + 12 + warningHeight;

        for (int i = 0; i < size; ++i) {
            MaterialHudProjection.Row row = rows.get(i);
            drawContext.renderItem(entries.get(row.index()).getStack(), x, itemY);
            itemY += lineHeight;
            // 取货模式下仓库小字占位
            if (isPickupMode && row.view().warehouse() > 0) {
                itemY += warehouseLineHeight;
            }
        }

        // 标题：取货模式时显示"材料清单 · 取货模式"
        drawContext.drawString(font, displayTitle, posX + 2, posY + 2, textColor, false);

        // 未知/过期即使有正数行也要显示警告；这里不显示任何"已备齐"结论。
        if (!warning.isEmpty()) {
            drawContext.drawString(font, clampTextToWidth(warning,
                            textWidthBudget(maxLineLength), font::width),
                    posX + 2, posY + 13, 0xFFAAAAAA, false);
        }

        int textX = posX + 18;
        int textY = posY + 16 + warningHeight;

        for (int i = 0; i < size; ++i) {
            MaterialHudProjection.Row row = rows.get(i);
            MaterialListEntry entry = entries.get(row.index());
            String text = entry.getStack().getHoverName().getString();
            String strCount = MaterialListBase.getFormattedCountStringHud(
                    row.count(), entry.getStack().getMaxStackSize(), shulkerBoxAbbr);
            int cntLen = font.width(strCount);
            // 计数保持原样，但位置不得落到背景左侧之外
            int cntPosX = countX(posX, maxLineLength, cntLen);
            text = clampTextToWidth(text, labelWidthBudget(maxLineLength, cntLen), font::width);

            drawContext.drawString(font, text, textX, textY, textColor, false);
            drawContext.drawString(font, strCount, cntPosX, textY, textColor, false);
            textY += lineHeight;

            // 取货模式下显示仓库小字
            if (isPickupMode && row.view().warehouse() > 0) {
                String whText = clampTextToWidth(StringUtils.translate(
                                "syncmaterial.gui.label.warehouse_has", row.view().warehouse()),
                        warehouseWidthBudget(maxLineLength), font::width);
                drawContext.drawString(font, whText, textX + 4, textY, 0xFFAAAAAA, false);
                textY += warehouseLineHeight;
            }
        }

        if (scaled) {
            drawContext.pose().popMatrix();
        }

        return contentHeight;
    }

    private String title(boolean pickupMode, Font font, int maxWidth) {
        return GuiBase.TXT_BOLD + font.plainSubstrByWidth(titleText(this.materialList.getTitle(), pickupMode), maxWidth)
                + GuiBase.TXT_RST;
    }

    /**
     * 取货模式只读当前连接会话的 {@code PickupModeState}：重连后新会话不继承旧状态，
     * 无会话按非取货模式渲染（fail-closed）。写入入口仍然只有材料清单 GUI 的取货开关。
     */
    static boolean sessionPickupMode() {
        return ClientSessionManager.current()
                .map(session -> session.pickup().isActive())
                .orElse(false);
    }

    /** 缩放后的逻辑像素尺寸；非法 scale 退回未缩放值，避免除零。 */
    static int toLogical(int scaledPixels, double scale) {
        if (scale <= 0d) return Math.max(1, scaledPixels);
        return Math.max(1, (int) (scaledPixels / scale));
    }

    /** 行宽上限：逻辑宽度减 xOffset，再留 2px 背景边距，保证右对齐 X 不为负。 */
    static int availableLineLength(int scaledWidth, double scale, int xOffset) {
        return Math.max(1, toLogical(scaledWidth, scale) - xOffset - 2);
    }

    /** 需求行宽按可用宽度收口；放得下时保持原值，正常文本布局不变。 */
    static int clampLineLength(int desiredLength, int scaledWidth, double scale, int xOffset) {
        return Math.min(Math.max(1, desiredLength), availableLineLength(scaledWidth, scale, xOffset));
    }

    /** 右侧对齐的左上角 X；窄窗口/大 scale 下也不得回落到负坐标。 */
    static int rightAlignedX(int scaledWidth, double scale, int lineLength, int xOffset) {
        return Math.max(0, toLogical(scaledWidth, scale) - lineLength - xOffset);
    }

    /** 右侧计数 X：随行宽收口，最差也停在背景内 2px，不再推到背景左侧之外。 */
    static int countX(int posX, int lineLength, int countWidth) {
        return posX + Math.max(2, lineLength - Math.max(0, countWidth) - 2);
    }

    /** 物品名预算：左侧图标 18px、右侧计数与 2px 边距之外的全部宽度。 */
    static int labelWidthBudget(int lineLength, int countWidth) {
        return Math.max(0, lineLength - 18 - Math.max(0, countWidth) - 2);
    }

    /** 从 x+2 起绘制的标题/警告预算。 */
    static int textWidthBudget(int lineLength) {
        return Math.max(0, lineLength - 4);
    }

    /** 从 x+5 起绘制的空态提示预算。 */
    static int hintWidthBudget(int lineLength) {
        return Math.max(0, lineLength - 7);
    }

    /** 仓库小字预算：沿用原行宽口径（文本 + 20），放不下才截断。 */
    static int warehouseWidthBudget(int lineLength) {
        return Math.max(0, lineLength - 20);
    }

    /**
     * 按像素宽度截断文本；放得下时原样返回（正常文本不被改动）。
     * widthOf 由 Font#width 注入以便脱离客户端单测；按码点边界截断，不拆代理对。
     */
    static String clampTextToWidth(String text, int maxWidth, ToIntFunction<String> widthOf) {
        if (text == null || text.isEmpty()) return text == null ? "" : text;
        if (maxWidth <= 0) return "";
        if (widthOf.applyAsInt(text) <= maxWidth) return text;
        int low = 0;
        int high = text.codePointCount(0, text.length());
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            int end = text.offsetByCodePoints(0, mid);
            if (widthOf.applyAsInt(text.substring(0, end)) <= maxWidth) low = mid;
            else high = mid - 1;
        }
        return text.substring(0, text.offsetByCodePoints(0, low));
    }

    public static String titleText(String projectName, boolean pickupMode) {
        String base = StringUtils.translate(pickupMode
                ? "syncmaterial.gui.title.material_list_pickup" : "syncmaterial.gui.title.material_list");
        return projectName == null || projectName.isBlank() ? base : projectName + " · " + base;
    }

    /**
     * 未知/过期时的短警告。优先使用材料列表已本地化的区域警告（项目视图与旧后端共用
     * {@code AreaWarningLabels}）；列表没有可用的区域信息时退回通用文案。
     */
    private String warningText(MaterialHudProjection.Model model) {
        if (!model.warningVisible()) {
            return "";
        }
        if (this.materialList instanceof SyncMaterialList syncList) {
            String text = syncList.preparationWarning();
            if (text != null && !text.isBlank()) {
                return text;
            }
        }
        return StringUtils.translate("syncmaterial.gui.label.freshness_warning");
    }

    /**
     * 空态：标题 +（可选）新鲜度警告 + 明确的状态说明。
     * 无参与、零需求、本人当前无需再取、仓库无货、团队已凑齐未送达、
     * 备货已齐、待确认分别使用独立文案，不再把所有空列表都当成 pickup_complete。
     */
    //? if >=26.2 {
    private void renderEmpty(GuiContext drawContext, int xOffset, int yOffset, HudAlignment alignment,
                             boolean pickupMode, int titleMaxWidth, String hint, String warning) {
    //?} else {
    /*private void renderEmpty(GuiGraphics drawContext, int xOffset, int yOffset, HudAlignment alignment,
                             boolean pickupMode, int titleMaxWidth, String hint, String warning) {
    *///?}
        Minecraft mc = Minecraft.getInstance();
        Font font = mc.font;
        int warningLineHeight = 11;
        int warningHeight = warning.isEmpty() ? 0 : warningLineHeight;
        String sizedTitle = this.title(pickupMode, font, titleMaxWidth);
        int titleWidth = font.width(sizedTitle);
        int hintWidth = font.width(hint);
        int warningWidth = warning.isEmpty() ? 0 : font.width(warning);
        double scale = net.syncmaterial.syncmaterial.client.config.Configs.Hud.HUD_SCALE.getDoubleValue();
        int scaledWidth = GuiUtils.getScaledWindowWidth();
        int scaledHeight = GuiUtils.getScaledWindowHeight();
        boolean scaled = scale != 1.0;
        // 空态同样按可用宽度收口，右对齐不会因长标题/警告/提示落到负 X
        int maxLineLength = clampLineLength(
                Math.max(Math.max(titleWidth, hintWidth), warningWidth) + 10, scaledWidth, scale, xOffset);
        int contentHeight = 30 + warningHeight; // 标题行 + 提示行 + 上下内边距（有警告时再加一行）
        int bgColor = net.syncmaterial.syncmaterial.client.config.Configs.Hud.HUD_BG_COLOR.getIntegerValue();
        int textColor = net.syncmaterial.syncmaterial.client.config.Configs.Hud.HUD_TEXT_COLOR.getIntegerValue();

        int posX, posY;
        switch (alignment) {
            case TOP_LEFT:
                posX = xOffset;
                posY = yOffset;
                break;
            case TOP_RIGHT:
                posX = rightAlignedX(scaledWidth, scale, maxLineLength, xOffset);
                posY = yOffset;
                break;
            case BOTTOM_LEFT:
                posX = xOffset;
                posY = toLogical(scaledHeight, scale) - contentHeight - yOffset;
                break;
            case BOTTOM_RIGHT:
            default:
                posX = rightAlignedX(scaledWidth, scale, maxLineLength, xOffset);
                posY = toLogical(scaledHeight, scale) - contentHeight - yOffset;
                break;
        }
        posY += getHudOffsetForPotions(alignment, scale, mc.player);

        if (scaled) {
            drawContext.pose().pushMatrix();
            drawContext.pose().scale((float) scale, (float) scale);
        }

        int x1 = posX - 2;
        int y1 = posY - 2;
        int x2 = x1 + maxLineLength + 4;
        int y2 = y1 + contentHeight + 2;
        drawContext.fill(x1, y1, x2, y2, bgColor);
        String title = this.title(pickupMode, font, Math.min(titleMaxWidth, textWidthBudget(maxLineLength)));
        drawContext.drawString(font, title, posX + 2, posY + 2, textColor, false);
        if (!warning.isEmpty()) {
            drawContext.drawString(font, clampTextToWidth(warning,
                            textWidthBudget(maxLineLength), font::width),
                    posX + 2, posY + 13, 0xFFAAAAAA, false);
        }
        drawContext.drawString(font, clampTextToWidth(hint,
                        hintWidthBudget(maxLineLength), font::width),
                posX + 5, posY + 16 + warningHeight, 0xFFAAAAAA, false);

        if (scaled) {
            drawContext.pose().popMatrix();
        }
    }
}
