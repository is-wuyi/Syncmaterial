package net.syncmaterial.syncmaterial.network;

import net.minecraft.server.level.ServerPlayer;
import net.syncmaterial.syncmaterial.SyncMaterial;
import net.syncmaterial.syncmaterial.compat.McCompat;

/** Foundation 的 C2S 输入校验，线上协议及既有白名单保持不变。 */
final class NetworkValidation {
    private static final int COORD_LIMIT = 30_000_000;
    private static final int MAX_AREA_CHUNKS = 1024;

    private NetworkValidation() {
    }

    static boolean validateSchematicId(String schematicId) {
        if (schematicId == null || schematicId.isBlank()) {
            SyncMaterial.LOGGER.warn("收到无效的 schematicId (null/blank)");
            return false;
        }
        if (schematicId.length() > 100) {
            SyncMaterial.LOGGER.warn("收到过长的 schematicId: {} 字符", schematicId.length());
            return false;
        }
        return true;
    }

    static boolean validateMaterialId(int materialId) {
        if (materialId <= 0) {
            SyncMaterial.LOGGER.warn("收到无效的 materialId: {}", materialId);
            return false;
        }
        return true;
    }

    static boolean validateCount(int count) {
        if (count < 0) {
            SyncMaterial.LOGGER.warn("收到无效的 count: {}", count);
            return false;
        }
        return true;
    }

    static boolean validatePlayer(ServerPlayer player) {
        if (player == null) {
            SyncMaterial.LOGGER.warn("收到来自 null player 的网络包");
            return false;
        }
        return true;
    }

    static boolean validateHandshakedPlayer(ServerPlayer player) {
        if (!validatePlayer(player)) {
            return false;
        }
        if (!ProtocolHandshake.hasHandshaked(player)) {
            SyncMaterial.LOGGER.warn("拒绝处理来自未完成版本握手的玩家 {} 的业务包", player.getName().getString());
            return false;
        }
        return true;
    }

    static boolean validateStagingAction(String action) {
        return action != null && (action.equals("LIST") || action.equals("ADD") || action.equals("RENAME")
            || action.equals("DELETE") || action.equals("UPDATE") || action.equals("CLEAR")
            || action.equals("LIST_WAREHOUSES") || action.equals("ADD_WAREHOUSE")
            || action.equals("UPDATE_WAREHOUSE") || action.equals("DELETE_WAREHOUSE")
            || action.equals("ADD_WAREHOUSE_REF") || action.equals("REMOVE_WAREHOUSE_REF")
            || action.equals("LIST_WAREHOUSE_REFS"));
    }

    static boolean isGlobalWarehouseAction(String action) {
        return "LIST_WAREHOUSES".equals(action)
            || "ADD_WAREHOUSE".equals(action)
            || "UPDATE_WAREHOUSE".equals(action)
            || "DELETE_WAREHOUSE".equals(action);
    }

    static boolean isAreaGeometryValid(int x1, int y1, int z1, int x2, int y2, int z2) {
        if (x1 < -COORD_LIMIT || x1 > COORD_LIMIT || z1 < -COORD_LIMIT || z1 > COORD_LIMIT
                || x2 < -COORD_LIMIT || x2 > COORD_LIMIT || z2 < -COORD_LIMIT || z2 > COORD_LIMIT) {
            return false;
        }
        if (y1 < -4096 || y1 > 4096 || y2 < -4096 || y2 > 4096) {
            return false;
        }
        long spanX = (long) (Math.max(x1, x2) >> 4) - (Math.min(x1, x2) >> 4) + 1;
        long spanZ = (long) (Math.max(z1, z2) >> 4) - (Math.min(z1, z2) >> 4) + 1;
        return spanX * spanZ <= MAX_AREA_CHUNKS;
    }

    static String validateAreaData(StagingAreaConfigC2SPacket.AreaData data) {
        if (!isAreaGeometryValid(data.x1(), data.y1(), data.z1(), data.x2(), data.y2(), data.z2())) {
            return "区域坐标超出范围或区域过大";
        }
        if (data.world().isPresent() && McCompat.tryParseId(data.world().get()) == null) {
            return "维度 ID 格式非法";
        }
        return null;
    }
}
