package net.syncmaterial.syncmaterial.server;

import net.syncmaterial.syncmaterial.api.MaterialEntry;
import net.syncmaterial.syncmaterial.SyncMaterial;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 数据库查询服务
 * 提供高效的材料统计数据查询功能
 */
public class DatabaseQueryService {
    private final SchematicDatabase database;

    public DatabaseQueryService(SchematicDatabase database) {
        this.database = database;
    }

    /**
     * 查询指定原理图的材料统计
     */
    public List<MaterialEntry> getMaterials(String schematicId) {
        List<MaterialEntry> materials = new ArrayList<>();

        try (var qr = database.executeQuery(
                "SELECT id, item_id, count FROM material_entries WHERE schematic_id = ?",
                schematicId
        )) {
            while (qr.next()) {
                int dbId = qr.getInt("id");
                String itemId = qr.getString("item_id");
                long count = qr.getLong("count");
                if (count < 0) {
                    SyncMaterial.LOGGER.error("材料 {} 的数量为负数: {}", dbId, count);
                    continue;
                }

                if (itemId == null || itemId.isEmpty()) {
                    continue;
                }

                var itemRegistry = net.minecraft.core.registries.BuiltInRegistries.ITEM;
                var identifier = net.syncmaterial.syncmaterial.compat.McCompat.parseId(itemId);
                // Mojmap 的 Registry.get 返回 Optional<Holder.Reference>（1.21.7/8 与 26.2 相同）
                var itemRef = itemRegistry.get(identifier);

                if (itemRef.isPresent() && itemRef.get().value() != net.minecraft.world.item.Items.AIR) {
                    // ItemStack's slot count is an int; the authoritative material total is
                    // carried as a checked long by MaterialEntry and its long codec.
                    var stack = new net.minecraft.world.item.ItemStack(itemRef.get(), 1);
                    materials.add(new MaterialEntry(dbId, stack, count));
                } else {
                    SyncMaterial.LOGGER.warn("未找到物品: {}", itemId);
                }
            }
        } catch (SQLException e) {
            SyncMaterial.LOGGER.error("查询材料统计失败: {}", schematicId, e);
            return List.of();
        }

        return materials;
    }

    /**
     * 检查原理图是否存在于数据库中
     */
    public boolean schematicExists(String schematicId) {
        return schematicPresence(schematicId).orElse(false);
    }

    /** Empty means the existence check failed and must not create a missing-project wait. */
    public Optional<Boolean> schematicPresence(String schematicId) {
        try (var qr = database.executeQuery(
                "SELECT COUNT(*) as count FROM schematics WHERE id = ?",
                schematicId
        )) {
            return Optional.of(qr.next() && qr.getInt("count") > 0);
        } catch (SQLException e) {
            SyncMaterial.LOGGER.error("检查原理图存在性失败: {}", schematicId, e);
            return Optional.empty();
        }
    }

}
