package net.syncmaterial.syncmaterial.network;

/**
 * Foundation 的线上 payload 类型表。
 *
 * <p>必须在 common 初始化最前执行：客户端 receiver 注册依赖这些类型已经存在。
 * 这里只搬运既有注册项，不改变任何包 ID、字段或 codec。</p>
 */
public final class NetworkPayloadTypes {
    private NetworkPayloadTypes() {
    }

    public static void register() {
        // C2S (客户端到服务端)
        PayloadRegistrar.c2s(HelloC2SPacket.ID, HelloC2SPacket.CODEC);
        PayloadRegistrar.c2s(MaterialStatsRequestC2SPacket.ID, MaterialStatsRequestC2SPacket.CODEC);
        PayloadRegistrar.c2s(JoinCollaborationC2SPacket.ID, JoinCollaborationC2SPacket.CODEC);
        PayloadRegistrar.c2s(LeaveCollaborationC2SPacket.ID, LeaveCollaborationC2SPacket.CODEC);
        PayloadRegistrar.c2s(InventoryUpdateC2SPacket.ID, InventoryUpdateC2SPacket.CODEC);
        PayloadRegistrar.c2s(QueryMaterialStatusC2SPacket.ID, QueryMaterialStatusC2SPacket.CODEC);
        PayloadRegistrar.c2s(StagingAreaConfigC2SPacket.ID, StagingAreaConfigC2SPacket.CODEC);
        PayloadRegistrar.c2s(RescanStagingAreaC2SPacket.ID, RescanStagingAreaC2SPacket.CODEC);
        // Phase 4
        PayloadRegistrar.c2s(OwnerActionC2SPacket.ID, OwnerActionC2SPacket.CODEC);
        PayloadRegistrar.c2s(BatchAssignC2SPacket.ID, BatchAssignC2SPacket.CODEC);
        PayloadRegistrar.c2s(KickFromMaterialC2SPacket.ID, KickFromMaterialC2SPacket.CODEC);
        PayloadRegistrar.c2s(PlayerListRequestC2SPacket.ID, PlayerListRequestC2SPacket.CODEC);
        PayloadRegistrar.c2s(TeamCommandC2SPacket.ID, TeamCommandC2SPacket.CODEC);
        PayloadRegistrar.c2s(ProjectViewCommandC2SPacket.ID, ProjectViewCommandC2SPacket.CODEC);
        PayloadRegistrar.c2s(MaterialListCloseC2SPacket.ID, MaterialListCloseC2SPacket.CODEC);
        // Phase 5
        PayloadRegistrar.c2s(WarehouseContainerRequestC2SPacket.ID, WarehouseContainerRequestC2SPacket.CODEC);

        // S2C (服务端到客户端)
        PayloadRegistrar.s2c(HelloS2CPacket.ID, HelloS2CPacket.CODEC);
        PayloadRegistrar.s2c(MaterialStatsResponseS2CPacket.ID, MaterialStatsResponseS2CPacket.CODEC);
        PayloadRegistrar.s2c(MaterialCatalogUpdateS2CPacket.ID, MaterialCatalogUpdateS2CPacket.CODEC);
        PayloadRegistrar.s2c(AreaInventorySnapshotS2CPacket.ID, AreaInventorySnapshotS2CPacket.CODEC);
        PayloadRegistrar.s2c(CollaborationStatusS2CPacket.ID, CollaborationStatusS2CPacket.CODEC);
        PayloadRegistrar.s2c(StagingAreaConfigResponseS2CPacket.ID, StagingAreaConfigResponseS2CPacket.CODEC);
        PayloadRegistrar.s2c(RescanStagingAreaResponseS2CPacket.ID, RescanStagingAreaResponseS2CPacket.CODEC);
        // Phase 4
        PayloadRegistrar.s2c(OwnerActionResponseS2CPacket.ID, OwnerActionResponseS2CPacket.CODEC);
        PayloadRegistrar.s2c(BatchAssignResponseS2CPacket.ID, BatchAssignResponseS2CPacket.CODEC);
        PayloadRegistrar.s2c(KickFromMaterialResponseS2CPacket.ID, KickFromMaterialResponseS2CPacket.CODEC);
        PayloadRegistrar.s2c(PlayerListResponseS2CPacket.ID, PlayerListResponseS2CPacket.CODEC);
        PayloadRegistrar.s2c(TeamResponseS2CPacket.ID, TeamResponseS2CPacket.CODEC);
        PayloadRegistrar.s2c(ProjectViewS2CPacket.ID, ProjectViewS2CPacket.CODEC);
        // Phase 5
        PayloadRegistrar.s2c(WarehouseContainerResponseS2CPacket.ID, WarehouseContainerResponseS2CPacket.CODEC);
        PayloadRegistrar.s2c(WarehouseAreaResponseS2CPacket.ID, WarehouseAreaResponseS2CPacket.CODEC);
    }
}
