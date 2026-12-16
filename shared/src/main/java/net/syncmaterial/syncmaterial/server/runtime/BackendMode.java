package net.syncmaterial.syncmaterial.server.runtime;

public final class BackendMode {
    private BackendMode() {}

    public static boolean isFoundationEnabled() {
        // WP10：legacy 后端生产实现已删除，默认（且唯一可用的生产路径）为 Foundation。
        return "foundation".equals(System.getProperty("syncmaterial.backend", "foundation"));
    }
}
