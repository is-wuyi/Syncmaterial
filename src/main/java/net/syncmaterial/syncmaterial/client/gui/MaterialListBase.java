package net.syncmaterial.syncmaterial.client.gui;

import java.util.ArrayList;
import java.util.List;
import com.google.common.collect.ImmutableList;
import net.minecraft.util.Mth;

public abstract class MaterialListBase
{
    protected final MaterialListHudRenderer hudRenderer = new MaterialListHudRenderer(this);
    protected final List<MaterialListEntry> materialListPreFiltered = new ArrayList<>();
    protected final List<MaterialListEntry> materialListFiltered = new ArrayList<>();
    protected ImmutableList<MaterialListEntry> materialListAll = ImmutableList.of();
    protected SortCriteria sortCriteria = SortCriteria.COUNT_TOTAL;
    protected boolean reverse = false;
    protected int multiplier = 1;
    protected long countTotal;
    protected long countMissing;
    protected long countMismatched;
    private java.math.BigInteger exactCountTotal = java.math.BigInteger.ZERO;
    private java.math.BigInteger exactCountMissing = java.math.BigInteger.ZERO;
    private java.math.BigInteger exactCountMismatched = java.math.BigInteger.ZERO;

    public abstract String getTitle();

    public boolean isPreparationKnown()
    {
        return true;
    }

    /** Whether the project has at least one configured staging area; unknown before config arrives counts as configured. */
    public boolean hasStagingAreas()
    {
        return true;
    }

    public MaterialListHudRenderer getHudRenderer()
    {
        return this.hudRenderer;
    }

    public ImmutableList<MaterialListEntry> getMaterialsAll()
    {
        return this.materialListAll;
    }

    public List<MaterialListEntry> getMaterialsFiltered(boolean refresh)
    {
        return this.materialListPreFiltered;
    }

    public List<MaterialListEntry> getMaterialsMissingOnly(boolean refresh)
    {
        if (refresh)
        {
            this.recreateFilteredList();
        }

        return this.materialListFiltered;
    }

    public void recreateFilteredList()
    {
        this.materialListFiltered.clear();

        for (MaterialListEntry entry : this.materialListPreFiltered)
        {
            if (entry.getCountMissing() > 0)
            {
                this.materialListFiltered.add(entry);
            }
        }
    }

    public void setMaterialListEntries(List<MaterialListEntry> list)
    {
        this.materialListAll = ImmutableList.copyOf(list);
        this.refreshPreFilteredList();
        this.updateCounts();
    }

    /**
     * Resets the pre-filtered materials list to the all materials list
     */
    public void refreshPreFilteredList()
    {
        this.materialListPreFiltered.clear();
        this.materialListPreFiltered.addAll(this.materialListAll);
    }

    public SortCriteria getSortCriteria()
    {
        return this.sortCriteria;
    }

    public boolean getSortInReverse()
    {
        return this.reverse;
    }

    public int getMultiplier()
    {
        return this.multiplier;
    }

    public void setSortCriteria(SortCriteria criteria)
    {
        if (this.sortCriteria == criteria)
        {
            this.reverse = ! this.reverse;
        }
        else
        {
            this.sortCriteria = criteria;
            this.reverse = false;
        }
    }

    /**
     * 表头列索引 → 排序标准（与 WidgetMaterialListEntry 的点击处理共用同一映射）。
     * 返回 null 表示该列不是可排序列。
     */
    public static SortCriteria criteriaForColumn(int column)
    {
        switch (column)
        {
            case 0:  return SortCriteria.NAME;
            case 1:  return SortCriteria.COUNT_TOTAL;
            case 2:  return SortCriteria.COUNT_MISSING;
            case 3:  return SortCriteria.COUNT_AVAILABLE;
            case 4:  return SortCriteria.COUNT_OTHER;
            case 5:  return SortCriteria.COUNT_STAGING;
            case 6:  return SortCriteria.COUNT_WAREHOUSE;
            case 7:  return SortCriteria.COUNT_CLAIM;
            default: return null;
        }
    }

    public void setSortInReverse(boolean reverse) {
        this.reverse = reverse;
    }

    public void setMultiplier(int multiplier)
    {
        this.multiplier = net.minecraft.util.Mth.clamp(multiplier, 1, Integer.MAX_VALUE);
    }

    public java.math.BigInteger displayedTotal(MaterialListEntry entry)
    {
        return java.math.BigInteger.valueOf(entry.getCountTotal())
                .multiply(java.math.BigInteger.valueOf(this.multiplier));
    }

    public java.math.BigInteger displayedMissing(MaterialListEntry entry)
    {
        return this.multiplier == 1 ? java.math.BigInteger.valueOf(entry.getCountMissing())
                : this.displayedTotal(entry);
    }

    public void updateCounts()
    {
        java.math.BigInteger total = java.math.BigInteger.ZERO;
        java.math.BigInteger missing = java.math.BigInteger.ZERO;
        java.math.BigInteger mismatched = java.math.BigInteger.ZERO;
        for (MaterialListEntry entry : this.materialListAll)
        {
            total = total.add(java.math.BigInteger.valueOf(entry.getCountTotal()));
            missing = missing.add(java.math.BigInteger.valueOf(entry.getCountMissing()));
            mismatched = mismatched.add(java.math.BigInteger.valueOf(entry.getCountMismatched()));
        }
        this.exactCountTotal = total;
        this.exactCountMissing = missing;
        this.exactCountMismatched = mismatched;
        java.math.BigInteger maximum = java.math.BigInteger.valueOf(Long.MAX_VALUE);
        this.countTotal = total.min(maximum).longValueExact();
        this.countMissing = missing.min(maximum).longValueExact();
        this.countMismatched = mismatched.min(maximum).longValueExact();
    }

    public java.math.BigInteger getExactCountTotal() {
        return this.exactCountTotal;
    }

    public java.math.BigInteger getExactCountMissing() {
        return this.exactCountMissing;
    }

    public java.math.BigInteger getExactCountMismatched() {
        return this.exactCountMismatched;
    }

    public boolean isCountTotalSaturated() {
        return this.exactCountTotal.compareTo(java.math.BigInteger.valueOf(Long.MAX_VALUE)) > 0;
    }

    public boolean isCountMissingSaturated() {
        return this.exactCountMissing.compareTo(java.math.BigInteger.valueOf(Long.MAX_VALUE)) > 0;
    }

    public boolean isCountMismatchedSaturated() {
        return this.exactCountMismatched.compareTo(java.math.BigInteger.valueOf(Long.MAX_VALUE)) > 0;
    }

    public long getCountTotal()
    {
        return this.countTotal;
    }

    public long getCountMissing()
    {
        return this.countMissing;
    }

    public long getCountMismatched()
    {
        return this.countMismatched;
    }

    public void claimEntry(MaterialListEntry entry)
    {
    }

    /**
     * 格式化物品数量字符串，显示堆叠数和潜影盒数量。
     * 例：130 = 2 x 64 + 2 = 0.20 [shulker]
     *
     * @param count         物品总数
     * @param maxStackSize  最大堆叠数（若 <= 0 则按 64 处理）
     * @param shulkerBoxAbbr 潜影盒缩写（由 StringUtils.translate 获取）
     */
    public static String getFormattedCountString(long count, int maxStackSize, String shulkerBoxAbbr)
    {
        return getFormattedCountString(java.math.BigInteger.valueOf(count), maxStackSize, shulkerBoxAbbr);
    }

    public static String getFormattedCountString(java.math.BigInteger count, int maxStackSize, String shulkerBoxAbbr)
    {
        if (maxStackSize <= 0) maxStackSize = 64;

        java.math.BigInteger stackSize = java.math.BigInteger.valueOf(maxStackSize);
        java.math.BigInteger[] parts = count.divideAndRemainder(stackSize);
        java.math.BigInteger stacks = parts[0];
        java.math.BigInteger remainder = parts[1];
        java.math.BigDecimal boxCount = new java.math.BigDecimal(count).divide(
                java.math.BigDecimal.valueOf(27L * maxStackSize), 2, java.math.RoundingMode.HALF_UP);
        String strCount;

        if (count.compareTo(stackSize) > 0)
        {
            if (maxStackSize > 1)
            {
                if (remainder.signum() > 0)
                {
                    strCount = String.format("%d = %d x %d + %d = %.2f %s", count, stacks, maxStackSize, remainder, boxCount, shulkerBoxAbbr);
                }
                else
                {
                    strCount = String.format("%d = %d x %d = %.2f %s", count, stacks, maxStackSize, boxCount, shulkerBoxAbbr);
                }
            }
            else
            {
                strCount = String.format("%d = %.2f %s", count, boxCount, shulkerBoxAbbr);
            }
        }
        else
        {
            strCount = String.format("%d", count);
        }

        return strCount;
    }

    /**
     * HUD 专用格式：简洁的 Litematica 风格
     * 261 (4 x 64 + 5) 或 256 (4 x 64) 或 261 (0.16 潜影盒)
     */
    public static String getFormattedCountStringHud(long count, int maxStackSize, String shulkerBoxAbbr)
    {
        if (maxStackSize <= 0) maxStackSize = 64;

        long stacks = count / maxStackSize;
        long remainder = count % maxStackSize;
        double boxCount = (double) count / (27D * maxStackSize);

        if (count > maxStackSize)
        {
            if (boxCount >= 1.0)
            {
                return String.format("%d (%.2f %s)", count, boxCount, shulkerBoxAbbr);
            }
            else if (remainder > 0)
            {
                return String.format("%d (%d x %d + %d)", count, stacks, maxStackSize, remainder);
            }
            else
            {
                return String.format("%d (%d x %d)", count, stacks, maxStackSize);
            }
        }

        return String.valueOf(count);
    }

    public enum SortCriteria
    {
        NAME,
        COUNT_TOTAL,
        COUNT_MISSING,
        COUNT_AVAILABLE,
        COUNT_OTHER,
        COUNT_STAGING,
        COUNT_WAREHOUSE,
        COUNT_CLAIM;

        public static SortCriteria fromStringStatic(String name)
        {
            for (SortCriteria mode : SortCriteria.values())
            {
                if (mode.name().equalsIgnoreCase(name))
                {
                    return mode;
                }
            }

            return SortCriteria.COUNT_TOTAL;
        }
    }
}
