package net.syncmaterial.syncmaterial.server;

import net.syncmaterial.syncmaterial.SyncMaterial;

import java.io.File;
import java.sql.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * SQLite 数据库管理器。生命周期 NEW -> OPEN -> SEALED -> CLOSED；
 * 非 OPEN 状态拒绝 SQL，初始化失败或关闭后不可重新打开。
 */
public class SchematicDatabase implements AutoCloseable {
    private static final String DB_FILE = "syncmaterial.db";

    private enum State {
        NEW,
        OPEN,
        SEALED,
        CLOSED
    }

    private State state = State.NEW;
    private Connection connection;
    // 已签发但未关闭的查询结果，seal/close 时统一物理关闭
    private final Set<QueryResult> openQueryResults = new HashSet<>();
    // 事务嵌套深度。单 Connection 被多线程共享（watch/parse/主线程/异步上传任务），
    // 若各自裸调 setAutoCommit，内层的 commit 会提前提交外层事务并使其 rollback
    // 抛出 "database in auto-commit mode"。计数保证只有最外层真正开启/提交事务。
    private int transactionDepth = 0;
    // 内层发生回滚时标记，避免外层误以为提交成功
    private boolean transactionRollbackOnly = false;
    // 当前持有事务的线程。其他线程必须等待，否则两个线程的事务会互相吞并
    private Thread transactionOwner = null;

    // 手动注册 SQLite JDBC 驱动
    static {
        try {
            Class.forName("org.sqlite.JDBC");
            SyncMaterial.LOGGER.debug("SQLite JDBC 驱动已注册");
        } catch (ClassNotFoundException e) {
            SyncMaterial.LOGGER.error("无法加载 SQLite JDBC 驱动", e);
        }
    }

    /**
     * 初始化数据库连接和表结构
     */
    public synchronized void initialize() {
        initialize(getDatabasePath());
    }

    /**
     * 初始化数据库和表结构。OPEN 时重复调用幂等；SEALED/CLOSED 或初始化失败后拒绝重开。
     */
    public synchronized void initialize(String dbPath) {
        if (state == State.OPEN) {
            return;
        }
        if (state != State.NEW) {
            throw new IllegalStateException("数据库对象已封存或关闭，不能重新初始化: " + state);
        }

        boolean success = false;
        try {
            // 创建数据库连接
            connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
            // 初始化全程持有 monitor；先标记 OPEN，让建表/迁移复用统一 SQL 入口
            state = State.OPEN;

            // 启用WAL模式提升并发性能
            executePragma("PRAGMA journal_mode=WAL;");
            executePragma("PRAGMA synchronous=NORMAL;");
            executePragma("PRAGMA foreign_keys=ON;");

            // 创建表结构
            createTables();

            success = true;
            SyncMaterial.LOGGER.info("数据库初始化完成: {}", dbPath);

        } catch (SQLException e) {
            SyncMaterial.LOGGER.error("数据库初始化失败", e);
            throw new RuntimeException("Failed to initialize database", e);
        } finally {
            if (!success) {
                // 初始化失败：关闭可能已建立的半成品连接，并保持不可重开
                state = State.CLOSED;
                closeConnectionQuietly("数据库初始化失败");
                notifyAll();
            }
        }
    }

    /**
     * 关闭连接但不抛出受检异常（初始化失败、close 收尾共用）。
     */
    private void closeConnectionQuietly(String reason) {
        Connection conn = connection;
        connection = null;
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException e) {
                SyncMaterial.LOGGER.warn("关闭数据库连接失败（{}）", reason, e);
            }
        }
    }

    /**
     * 获取数据库文件路径
     */
    private String getDatabasePath() {
        File serverDir = new File(".");
        return new File(serverDir, DB_FILE).getAbsolutePath();
    }

    /**
     * 创建数据库表
     */
    private void createTables() throws SQLException {
        // 原理图基础信息表
        executeUpdate("""
            CREATE TABLE IF NOT EXISTS schematics (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                file_path TEXT NOT NULL,
                uploaded_by TEXT,
                allow_self_claim INTEGER DEFAULT 1,
                created_at INTEGER DEFAULT (strftime('%s', 'now') * 1000)
            );
            """);

        // 材料条目表
        executeUpdate("""
            CREATE TABLE IF NOT EXISTS material_entries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                schematic_id TEXT NOT NULL,
                item_id TEXT NOT NULL,
                count INTEGER NOT NULL,
                FOREIGN KEY (schematic_id) REFERENCES schematics(id) ON DELETE CASCADE
            );
            """);

        // 协作认领记录表 (Phase 1: 协作式)
        executeUpdate("""
            CREATE TABLE IF NOT EXISTS claims (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                schematic_id TEXT NOT NULL,
                material_id INTEGER NOT NULL,
                player_name TEXT NOT NULL,
                status TEXT DEFAULT 'active',  -- active / abandoned / completed
                created_at INTEGER DEFAULT (strftime('%s', 'now') * 1000),
                FOREIGN KEY (schematic_id) REFERENCES schematics(id) ON DELETE CASCADE,
                FOREIGN KEY (material_id) REFERENCES material_entries(id) ON DELETE CASCADE
            );
            """);

        // 副负责人表 (Phase 4: 负责人管理)
        executeUpdate("""
            CREATE TABLE IF NOT EXISTS deputy_owners (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                schematic_id TEXT NOT NULL,
                player_name TEXT NOT NULL,
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                FOREIGN KEY (schematic_id) REFERENCES schematics(id) ON DELETE CASCADE,
                UNIQUE(schematic_id, player_name)
            );
            """);

        // 备货区区域定义表 (Phase 2: 备货区集成)
        executeUpdate("""
            CREATE TABLE IF NOT EXISTS staging_areas (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                schematic_id TEXT NOT NULL,
                world TEXT NOT NULL,
                x1 INTEGER, y1 INTEGER, z1 INTEGER,
                x2 INTEGER, y2 INTEGER, z2 INTEGER,
                created_at INTEGER DEFAULT (strftime('%s', 'now') * 1000),
                FOREIGN KEY (schematic_id) REFERENCES schematics(id) ON DELETE CASCADE
            );
            """);

        // 安全迁移：给 staging_areas 表添加 name 列（如果不存在）
        try {
            boolean hasName = false;
            try (var rs = executeQuery("PRAGMA table_info(staging_areas)")) {
                while (rs.next()) {
                    if ("name".equals(rs.getString("name"))) {
                        hasName = true;
                        break;
                    }
                }
            }
            if (!hasName) {
                executeUpdate("ALTER TABLE staging_areas ADD COLUMN name TEXT NOT NULL DEFAULT '未命名'");
                SyncMaterial.LOGGER.info("数据库迁移：staging_areas 表已添加 name 列");
            }
        } catch (SQLException e) {
            SyncMaterial.LOGGER.warn("数据库迁移：检查 staging_areas.name 列时出错", e);
        }

        // 安全迁移：给 schematics 表添加 file_hash 列（用于检测文件更新）
        try {
            boolean hasHash = false;
            try (var rs = executeQuery("PRAGMA table_info(schematics)")) {
                while (rs.next()) {
                    if ("file_hash".equals(rs.getString("name"))) {
                        hasHash = true;
                        break;
                    }
                }
            }
            if (!hasHash) {
                executeUpdate("ALTER TABLE schematics ADD COLUMN file_hash TEXT DEFAULT ''");
                SyncMaterial.LOGGER.info("数据库迁移：schematics 表已添加 file_hash 列");
            }
        } catch (SQLException e) {
            SyncMaterial.LOGGER.warn("数据库迁移：检查 schematics.file_hash 列时出错", e);
        }

        // 备货区内容物实时统计表 (Phase 2: 备货区集成)
        executeUpdate("""
            CREATE TABLE IF NOT EXISTS staging_area_inventory (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                staging_area_id INTEGER NOT NULL,
                item_id TEXT NOT NULL,
                count INTEGER NOT NULL,
                FOREIGN KEY (staging_area_id) REFERENCES staging_areas(id) ON DELETE CASCADE
            );
            """);

        // 玩家背包缓存表 (Phase 2: 背包数据持久化)
        executeUpdate("""
            CREATE TABLE IF NOT EXISTS player_inventories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                schematic_id TEXT NOT NULL,
                player_name TEXT NOT NULL,
                material_id INTEGER NOT NULL,
                count INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER DEFAULT (strftime('%s', 'now') * 1000),
                FOREIGN KEY (schematic_id) REFERENCES schematics(id) ON DELETE CASCADE,
                UNIQUE(schematic_id, player_name, material_id)
            );
            """);

        // 全局仓库表 (Phase 5: 仓库管理与取货模式)
        executeUpdate("""
            CREATE TABLE IF NOT EXISTS warehouses (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                world TEXT NOT NULL,
                x1 INTEGER, y1 INTEGER, z1 INTEGER,
                x2 INTEGER, y2 INTEGER, z2 INTEGER,
                created_at INTEGER DEFAULT (strftime('%s', 'now') * 1000)
            );
            """);

        // 原理图引用仓库的关系表 (Phase 5)
        executeUpdate("""
            CREATE TABLE IF NOT EXISTS schematic_warehouses (
                schematic_id TEXT NOT NULL,
                warehouse_id INTEGER NOT NULL,
                FOREIGN KEY (schematic_id) REFERENCES schematics(id) ON DELETE CASCADE,
                FOREIGN KEY (warehouse_id) REFERENCES warehouses(id) ON DELETE CASCADE,
                UNIQUE(schematic_id, warehouse_id)
            );
            """);

        // 仓库库存总数表 (Phase 5)
        executeUpdate("""
            CREATE TABLE IF NOT EXISTS warehouse_inventory (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                warehouse_id INTEGER NOT NULL,
                item_id TEXT NOT NULL,
                count INTEGER NOT NULL,
                FOREIGN KEY (warehouse_id) REFERENCES warehouses(id) ON DELETE CASCADE
            );
            """);

        // 容器明细表 (Phase 5: 记录每个箱子有什么物品，不存数量)
        executeUpdate("""
            CREATE TABLE IF NOT EXISTS container_inventory (
                area_id INTEGER NOT NULL,
                area_type TEXT NOT NULL,
                pos_x INTEGER, pos_y INTEGER, pos_z INTEGER,
                item_id TEXT NOT NULL,
                UNIQUE(area_id, pos_x, pos_y, pos_z, item_id)
            );
            """);

        // 安全迁移：合并 material_entries 中的重复 (schematic_id, item_id) 行。
        // 必须在 createIndexes() 之前执行，否则唯一索引会因存量重复行创建失败。
        migrateDeduplicateMaterialEntries();

        // 创建索引以提升查询性能
        createIndexes();
    }

    /**
     * 数据库迁移：合并 material_entries 的重复行，为唯一索引铺路。
     *
     * <p>重复行只可能来自同一原理图被解析多次（解析器对同种物品已在内存中聚合），
     * 因此每行都是同一份清单的副本，合并时必须<b>保留单行原值</b>——
     * 若对 count 求和会把"材料翻倍"的错误固化成看似正常的数字。
     *
     * <p>相反，player_inventories 记录玩家实际持有量，分散在多个重复行上的
     * 数量必须<b>求和守恒</b>，否则玩家进度会凭空减少。
     *
     * <p>claims.material_id 是 ON DELETE CASCADE 外键，若直接删除重复行会
     * 级联删除玩家认领，因此所有引用必须先重定向到保留行。
     */
    private void migrateDeduplicateMaterialEntries() throws SQLException {
        // 无重复行时直接跳过，避免每次启动都执行迁移语句
        try (var rs = executeQuery(
                "SELECT COUNT(*) FROM (SELECT schematic_id, item_id FROM material_entries " +
                "GROUP BY schematic_id, item_id HAVING COUNT(*) > 1)")) {
            if (!rs.next() || rs.getInt(1) == 0) {
                return;
            }
        }

        SyncMaterial.LOGGER.warn("数据库迁移：检测到 material_entries 存在重复行，开始合并");

        beginTransaction();
        try {
            // 1. 背包记录：保留行累加同玩家在其他重复行上的持有量（守恒）
            executeUpdate("""
                UPDATE player_inventories SET count = count + COALESCE((
                  SELECT SUM(pi2.count) FROM player_inventories pi2
                  JOIN material_entries me2 ON pi2.material_id = me2.id
                  JOIN material_entries me1 ON me1.schematic_id = me2.schematic_id
                                            AND me1.item_id = me2.item_id
                  WHERE me1.id = player_inventories.material_id
                    AND pi2.schematic_id = player_inventories.schematic_id
                    AND pi2.player_name  = player_inventories.player_name
                    AND pi2.material_id  > player_inventories.material_id), 0)
                WHERE material_id IN (
                  SELECT MIN(id) FROM material_entries GROUP BY schematic_id, item_id)
                """);

            // 2. 仅重定向不在保留行上的背包记录（玩家只持有非保留行的情况）
            executeUpdate("""
                UPDATE OR IGNORE player_inventories SET material_id = (
                  SELECT MIN(m2.id) FROM material_entries m1
                  JOIN material_entries m2 ON m1.schematic_id = m2.schematic_id
                                           AND m1.item_id = m2.item_id
                  WHERE m1.id = player_inventories.material_id)
                WHERE material_id NOT IN (
                  SELECT MIN(id) FROM material_entries GROUP BY schematic_id, item_id)
                """);

            // 3. 认领记录重定向（同玩家对同物品的重复认领合一）
            executeUpdate("""
                UPDATE OR IGNORE claims SET material_id = (
                  SELECT MIN(m2.id) FROM material_entries m1
                  JOIN material_entries m2 ON m1.schematic_id = m2.schematic_id
                                           AND m1.item_id = m2.item_id
                  WHERE m1.id = claims.material_id)
                WHERE material_id IN (SELECT id FROM material_entries)
                """);

            // 4. 删除重复行，保留 MIN(id) 的原始 count（不求和）
            executeUpdate("""
                DELETE FROM material_entries WHERE id NOT IN (
                  SELECT MIN(id) FROM material_entries GROUP BY schematic_id, item_id)
                """);

            // 5. 兜底清扫：重定向冲突等未预见路径可能残留的孤儿引用
            executeUpdate("DELETE FROM claims WHERE material_id NOT IN (SELECT id FROM material_entries)");
            executeUpdate("DELETE FROM player_inventories WHERE material_id NOT IN (SELECT id FROM material_entries)");

            commitTransaction();
            SyncMaterial.LOGGER.info("数据库迁移：material_entries 重复行合并完成");
        } catch (SQLException e) {
            rollbackAfterFailure(e);
            SyncMaterial.LOGGER.error("数据库迁移：合并 material_entries 重复行失败", e);
            throw e;
        }
    }

    /**
     * 创建数据库索引
     */
    private void createIndexes() throws SQLException {
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_material_entries_schematic ON material_entries(schematic_id);");
        // 唯一约束：每个原理图的每种物品只有一行（配合 watcher 的 upsert 保证幂等）
        executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS idx_material_entries_unique ON material_entries(schematic_id, item_id);");
        
        // Claims indexes
        executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS idx_claim_unique ON claims(schematic_id, material_id, player_name);");
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_claims_schematic ON claims(schematic_id);");
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_claims_player ON claims(player_name);");

        // Staging area inventory indexes
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_staging_inventory_area ON staging_area_inventory(staging_area_id)");
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_staging_inventory_item ON staging_area_inventory(item_id)");

        // Deputy owners indexes (Phase 4)
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_deputy_owners_schematic ON deputy_owners(schematic_id);");
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_deputy_owners_player ON deputy_owners(player_name);");

        // Warehouse indexes (Phase 5)
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_schematic_warehouses_schematic ON schematic_warehouses(schematic_id);");
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_schematic_warehouses_warehouse ON schematic_warehouses(warehouse_id);");
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_warehouse_inventory_warehouse ON warehouse_inventory(warehouse_id);");
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_warehouse_inventory_item ON warehouse_inventory(item_id);");
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_container_inventory_area ON container_inventory(area_id, area_type);");
        executeUpdate("CREATE INDEX IF NOT EXISTS idx_container_inventory_pos ON container_inventory(pos_x, pos_y, pos_z);");
    }

    /**
     * 执行UPDATE/INSERT/DELETE语句
     */
    public synchronized int executeUpdate(String sql, Object... params) throws SQLException {
        awaitUsable();
        try (PreparedStatement stmt = connection.prepareStatement(sql)) {
            setParameters(stmt, params);
            return stmt.executeUpdate();
        }
    }

    /**
     * 校验准入并等待其他线程事务结束；所有 SQL 入口在持有 monitor 后调用。
     */
    private void awaitUsable() throws SQLException {
        ensureOpen();
        Thread self = Thread.currentThread();
        while (transactionOwner != null && transactionOwner != self) {
            try {
                wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("等待事务释放时被中断", e);
            }
            ensureOpen(); // 等待期间可能已被 seal/close
        }
    }

    private void ensureOpen() throws SQLException {
        if (state != State.OPEN) {
            throw new SQLException("数据库未打开或已关闭，拒绝执行 SQL: " + state);
        }
    }

    /**
     * 开始事务。同一线程可重入（仅最外层真正切换 autoCommit）；
     * 其他线程若已持有事务，则等待其结束——单 Connection 无法承载并行事务，
     * 强行并发会让两个事务互相吞并（先开始者 commit 时报 auto-commit mode）。
     */
    public synchronized void beginTransaction() throws SQLException {
        awaitUsable();
        Thread self = Thread.currentThread();
        if (transactionDepth == 0) {
            connection.setAutoCommit(false);
            transactionRollbackOnly = false;
            transactionOwner = self;
        }
        transactionDepth++;
    }

    /**
     * 提交事务（同线程可重入）。仅最外层真正提交；
     * 若任一内层已回滚，则外层整体回滚而非提交，避免提交半成品数据。
     */
    public synchronized void commitTransaction() throws SQLException {
        if (transactionDepth == 0 || transactionOwner != Thread.currentThread()) {
            // 未持有事务时调用：保持幂等而非抛错，兼容旧调用点
            return;
        }
        transactionDepth--;
        if (transactionDepth > 0) {
            return;
        }

        Connection conn = connection;
        if (transactionRollbackOnly) {
            SQLException rejected = new SQLException("事务已被内层标记为回滚，外层提交被拒绝");
            try {
                conn.rollback();
            } catch (SQLException rollbackFailure) {
                rejected.addSuppressed(rollbackFailure);
                sealAfterFailedCleanup(conn, "仅回滚事务清理失败");
                throw rejected;
            }
            endTransactionAfterCleanup(rejected);
            throw rejected;
        }

        try {
            conn.commit();
        } catch (SQLException commitFailure) {
            try {
                // 不能直接恢复 autoCommit：JDBC 会提交残留事务，必须先回滚
                conn.rollback();
            } catch (SQLException rollbackFailure) {
                commitFailure.addSuppressed(rollbackFailure);
                sealAfterFailedCleanup(conn, "提交失败且回滚失败");
                throw commitFailure;
            }
            endTransactionAfterCleanup(commitFailure);
            throw commitFailure;
        }
        try {
            endOutermostTransaction();
        } catch (SQLException restoreFailure) {
            // commit 已经成功，绝不能按普通失败回滚或让调用方重放 action。
            // 连接状态无法确认恢复，仍按 fail-closed 封存并物理关闭。
            sealAfterFailedCleanup(conn, "提交成功后 autoCommit 恢复失败");
            throw new TransactionCommittedException(
                    "事务已提交，但 autoCommit 恢复失败", restoreFailure, null);
        }
    }

    /**
     * 回滚事务（同线程可重入）。内层回滚只做标记，实际回滚在最外层执行，
     * 保证 autoCommit 状态不被中途破坏。
     */
    public synchronized void rollbackTransaction() throws SQLException {
        if (transactionDepth == 0 || transactionOwner != Thread.currentThread()) {
            return;
        }
        transactionDepth--;
        if (transactionDepth > 0) {
            transactionRollbackOnly = true;
            return;
        }
        Connection conn = connection;
        try {
            conn.rollback();
        } catch (SQLException rollbackFailure) {
            sealAfterFailedCleanup(conn, "事务回滚失败");
            throw rollbackFailure;
        }
        try {
            endOutermostTransaction();
        } catch (SQLException restoreFailure) {
            // 回滚虽已成功，但连接模式未知；不能继续保持 OPEN 接受后续 SQL。
            sealAfterFailedCleanup(conn, "事务回滚后 autoCommit 恢复失败");
            throw restoreFailure;
        }
    }

    /**
     * 在事务中执行回调。回调全程持有 connection monitor；
     * 正常返回提交、异常回滚，嵌套沿用 depth 与 rollback-only 语义。
     */
    public synchronized <T> T inTransaction(Transaction<T> action) throws SQLException {
        if (action == null) {
            throw new NullPointerException("action");
        }
        beginTransaction();
        try {
            T result = action.run();
            if (state != State.OPEN) {
                throw new SQLException("数据库在事务回调期间已封存或关闭，事务不能提交");
            }
            if (transactionDepth == 0 || transactionOwner != Thread.currentThread()) {
                throw new SQLException("事务在回调期间被提前结束，拒绝确认提交");
            }
            return commitWithResult(result);
        } catch (SQLException e) {
            rollbackAfterFailure(e);
            throw e;
        } catch (RuntimeException e) {
            rollbackAfterFailure(e);
            throw e;
        } catch (Error e) {
            rollbackAfterFailure(e);
            throw e;
        }
    }

    private <T> T commitWithResult(T result) throws SQLException {
        try {
            commitTransaction();
            return result;
        } catch (TransactionCommittedException committed) {
            throw committed.withResult(result);
        }
    }

    private void rollbackAfterFailure(Throwable failure) {
        try {
            rollbackTransaction();
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    /**
     * 物理提交已成功、但事务连接收尾失败的受检结果。调用方可以完成已提交的派生
     * 副作用，但不得把该异常当成未提交失败并重放 action。public commitTransaction
     * 没有 action 结果，因此其 {@link #actionResult()} 为 {@code null}。
     */
    public static final class TransactionCommittedException extends SQLException {
        private static final long serialVersionUID = 1L;
        private final transient Object actionResult;

        private TransactionCommittedException(String message, SQLException cause, Object actionResult) {
            super(message, cause);
            this.actionResult = actionResult;
        }

        public Object actionResult() {
            return actionResult;
        }

        private TransactionCommittedException withResult(Object result) {
            return new TransactionCommittedException(getMessage(), (SQLException) getCause(), result);
        }
    }

    /**
     * 事务回调。运行期间数据库由当前线程独占，可直接调用本类 SQL 入口。
     */
    @FunctionalInterface
    public interface Transaction<T> {
        T run() throws SQLException;
    }

    /** 释放事务归属并唤醒等待中的线程 */
    private void endOutermostTransaction() throws SQLException {
        transactionRollbackOnly = false;
        transactionOwner = null;
        try {
            connection.setAutoCommit(true);
        } finally {
            notifyAll();
        }
    }

    /** 已成功回滚后收尾；恢复失败保留为原异常的抑制异常，并封存故障连接。 */
    private void endTransactionAfterCleanup(SQLException primary) {
        Connection conn = connection;
        try {
            endOutermostTransaction();
        } catch (SQLException cleanupFailure) {
            primary.addSuppressed(cleanupFailure);
            sealAfterFailedCleanup(conn, "事务回滚后 autoCommit 恢复失败");
        }
    }

    /**
     * 提交或回滚失败且无法安全恢复：转为 SEALED、丢弃连接并唤醒等待者。
     * 此时绝不能 setAutoCommit(true)，否则可能把残留事务提交出去。
     */
    private void sealAfterFailedCleanup(Connection conn, String reason) {
        if (state != State.CLOSED) {
            state = State.SEALED;
        }
        transactionDepth = 0;
        transactionRollbackOnly = false;
        transactionOwner = null;
        closeOpenQueryResults(reason);
        connection = null;
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException e) {
                SyncMaterial.LOGGER.warn("关闭故障数据库连接失败（{}）", reason, e);
            }
        }
        notifyAll();
    }

    /**
     * 执行PRAGMA语句（可能返回结果）
     */
    public synchronized void executePragma(String sql) throws SQLException {
        awaitUsable();
        try (PreparedStatement stmt = connection.prepareStatement(sql)) {
            boolean hasResultSet = stmt.execute();
            if (hasResultSet) {
                // 消费结果集（如果有的话）
                try (ResultSet rs = stmt.getResultSet()) {
                    // 简单消费结果，不处理具体内容
                    while (rs.next()) {
                        // 什么都不做，只是消费结果
                    }
                }
            }
        }
    }

    /**
     * 执行查询。已签发但未关闭的结果由 seal/close 统一物理关闭。
     */
    public synchronized QueryResult executeQuery(String sql, Object... params) throws SQLException {
        awaitUsable();
        PreparedStatement stmt = connection.prepareStatement(sql);
        try {
            setParameters(stmt, params);
            ResultSet rs = stmt.executeQuery();
            QueryResult queryResult = new QueryResult(this, rs, stmt);
            openQueryResults.add(queryResult);
            return queryResult;
        } catch (SQLException | RuntimeException e) {
            // 绑定参数或执行失败时也必须释放 Statement，否则连接上的语句资源泄漏
            try {
                stmt.close();
            } catch (SQLException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    /**
     * 查询结果封装。代理读取与 close 均锁定所属数据库；
     * seal/close 会从所有者侧物理关闭仍未关闭的结果。
     */
    public static class QueryResult implements AutoCloseable {
        private final SchematicDatabase database;
        private final ResultSet resultSet;
        private final PreparedStatement statement;
        private boolean closed = false;

        QueryResult(SchematicDatabase database, ResultSet resultSet, PreparedStatement statement) {
            this.database = database;
            this.resultSet = resultSet;
            this.statement = statement;
        }

        /**
         * 原始 ResultSet 逃生口：绕过本类锁与生命周期检查，仅供无法迁移的旧调用。
         * seal/close 会物理关闭底层 ResultSet，之后继续使用会失败。
         */
        public ResultSet getResultSet() {
            return resultSet;
        }

        // 代理方法共用数据库 monitor，并拒绝已关闭或已 seal/close 的结果
        public boolean next() throws SQLException {
            synchronized (database) {
                ensureUsable();
                return resultSet.next();
            }
        }

        public String getString(String columnLabel) throws SQLException {
            synchronized (database) {
                ensureUsable();
                return resultSet.getString(columnLabel);
            }
        }

        public String getString(int columnIndex) throws SQLException {
            synchronized (database) {
                ensureUsable();
                return resultSet.getString(columnIndex);
            }
        }

        public int getInt(String columnLabel) throws SQLException {
            synchronized (database) {
                ensureUsable();
                return resultSet.getInt(columnLabel);
            }
        }

        public int getInt(int columnIndex) throws SQLException {
            synchronized (database) {
                ensureUsable();
                return resultSet.getInt(columnIndex);
            }
        }

        public long getLong(String columnLabel) throws SQLException {
            synchronized (database) {
                ensureUsable();
                return resultSet.getLong(columnLabel);
            }
        }

        public long getLong(int columnIndex) throws SQLException {
            synchronized (database) {
                ensureUsable();
                return resultSet.getLong(columnIndex);
            }
        }

        private void ensureUsable() throws SQLException {
            if (closed) {
                throw new SQLException("查询结果已关闭");
            }
            // 已 seal/close 的数据库拒绝读取；其他线程持有事务时等待其结束
            database.awaitUsable();
        }

        @Override
        public void close() throws SQLException {
            synchronized (database) {
                if (closed) {
                    return;
                }
                // 未封存时与其他 SQL 一样等待他线程事务结束，避免关闭语句干扰进行中的事务
                if (database.state == State.OPEN) {
                    try {
                        database.awaitUsable();
                    } catch (SQLException e) {
                        // 等待期间可能被 seal/close 从所有者侧物理关闭；此时 close 仍是幂等的
                        if (closed) {
                            return;
                        }
                        throw e;
                    }
                }
                closePhysical();
            }
        }

        /**
         * 物理关闭且只执行一次。调用方必须持有 database monitor。
         * seal 路径会忽略异常，显式 close 保留 SQLException 兼容性。
         */
        private void closePhysical() throws SQLException {
            if (closed) {
                return;
            }
            closed = true;
            database.openQueryResults.remove(this);
            SQLException failure = null;
            try {
                resultSet.close();
            } catch (SQLException e) {
                failure = e;
            }
            try {
                statement.close();
            } catch (SQLException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
            if (failure != null) {
                throw failure;
            }
        }

        private void closeQuietlyOnLifecycle(String reason) {
            try {
                closePhysical();
            } catch (SQLException e) {
                SyncMaterial.LOGGER.warn("关闭查询结果失败（{}）", reason, e);
            }
        }
    }

    /**
     * 在 seal/close 时物理关闭所有尚未关闭的查询结果。调用方必须持有 monitor。
     */
    private void closeOpenQueryResults(String reason) {
        for (QueryResult queryResult : new ArrayList<>(openQueryResults)) {
            queryResult.closeQuietlyOnLifecycle(reason);
        }
    }

    /**
     * 执行查询并使用Consumer处理结果（自动管理资源）
     */
    public synchronized void executeQueryAndProcess(String sql, ResultSetConsumer consumer, Object... params) throws SQLException {
        awaitUsable();
        try (PreparedStatement stmt = connection.prepareStatement(sql)) {
            setParameters(stmt, params);
            try (ResultSet rs = stmt.executeQuery()) {
                consumer.accept(rs);
            }
        }
    }

    @FunctionalInterface
    public interface ResultSetConsumer {
        void accept(ResultSet rs) throws SQLException;
    }

    /**
     * 设置PreparedStatement参数
     */
    private void setParameters(PreparedStatement stmt, Object... params) throws SQLException {
        for (int i = 0; i < params.length; i++) {
            stmt.setObject(i + 1, params[i]);
        }
    }

    /**
     * 加载指定原理图的所有玩家背包数据
     */
    public synchronized Map<String, Map<Integer, Integer>> loadPlayerInventories(String schematicId) throws SQLException {
        Map<String, Map<Integer, Integer>> result = new java.util.HashMap<>();
        try (var rs = executeQuery(
            "SELECT player_name, material_id, count FROM player_inventories WHERE schematic_id = ?",
            schematicId
        )) {
            while (rs.next()) {
                String playerName = rs.getString("player_name");
                int materialId = rs.getInt("material_id");
                int count = rs.getInt("count");
                result.computeIfAbsent(playerName, k -> new java.util.HashMap<>()).put(materialId, count);
            }
        }
        return result;
    }

    /**
     * 插入或更新玩家背包数据
     */
    public synchronized void upsertPlayerInventory(String schematicId, String playerName, int materialId, int count) throws SQLException {
        executeUpdate(
            "INSERT INTO player_inventories (schematic_id, player_name, material_id, count) VALUES (?, ?, ?, ?) " +
            "ON CONFLICT(schematic_id, player_name, material_id) DO UPDATE SET count = ?, updated_at = (strftime('%s', 'now') * 1000)",
            schematicId, playerName, materialId, count, count
        );
    }

    // ========== 副负责人管理 (Phase 4) ==========

    /**
     * 获取主负责人名称
     */
    public synchronized String getUploadedBy(String schematicId) throws SQLException {
        try (var rs = executeQuery(
            "SELECT uploaded_by FROM schematics WHERE id = ?",
            schematicId
        )) {
            if (rs.next()) {
                String name = rs.getString("uploaded_by");
                return name != null ? name : "";
            }
            return "";
        }
    }

    /**
     * 检查是否是主负责人
     */
    public synchronized boolean isMainOwner(String schematicId, String playerName) throws SQLException {
        try (var rs = executeQuery(
            "SELECT 1 FROM schematics WHERE id = ? AND uploaded_by = ?",
            schematicId, playerName
        )) {
            return rs.next();
        }
    }

    /**
     * 检查是否是负责人（主负责人或副负责人）
     */
    public synchronized boolean isOwner(String schematicId, String playerName) throws SQLException {
        if (isMainOwner(schematicId, playerName)) return true;
        return isDeputyOwner(schematicId, playerName);
    }

    /**
     * 添加副负责人
     */
    public synchronized void addDeputyOwner(String schematicId, String playerName) throws SQLException {
        executeUpdate(
            "INSERT OR IGNORE INTO deputy_owners (schematic_id, player_name) VALUES (?, ?)",
            schematicId, playerName
        );
    }

    /**
     * 移除副负责人
     */
    public synchronized void removeDeputyOwner(String schematicId, String playerName) throws SQLException {
        executeUpdate(
            "DELETE FROM deputy_owners WHERE schematic_id = ? AND player_name = ?",
            schematicId, playerName
        );
    }

    /**
     * 检查是否是副负责人
     */
    public synchronized boolean isDeputyOwner(String schematicId, String playerName) throws SQLException {
        try (var rs = executeQuery(
            "SELECT 1 FROM deputy_owners WHERE schematic_id = ? AND player_name = ?",
            schematicId, playerName
        )) {
            return rs.next();
        }
    }

    /**
     * 获取所有副负责人
     */
    public synchronized java.util.List<String> getDeputyOwners(String schematicId) throws SQLException {
        java.util.List<String> result = new java.util.ArrayList<>();
        executeQueryAndProcess(
            "SELECT player_name FROM deputy_owners WHERE schematic_id = ?",
            rs -> {
                while (rs.next()) {
                    result.add(rs.getString("player_name"));
                }
            },
            schematicId
        );
        return result;
    }

    /**
     * 转让主负责人
     */
    public synchronized void transferOwnership(String schematicId, String newOwnerName) throws SQLException {
        executeUpdate(
            "UPDATE schematics SET uploaded_by = ? WHERE id = ?",
            newOwnerName, schematicId
        );
    }

    /**
     * 设置自行认领开关
     */
    public synchronized void setAllowSelfClaim(String schematicId, boolean allow) throws SQLException {
        executeUpdate(
            "UPDATE schematics SET allow_self_claim = ? WHERE id = ?",
            allow ? 1 : 0, schematicId
        );
    }

    /**
     * 获取自行认领开关状态
     */
    public synchronized boolean getAllowSelfClaim(String schematicId) throws SQLException {
        try (var rs = executeQuery(
            "SELECT allow_self_claim FROM schematics WHERE id = ?",
            schematicId
        )) {
            return rs.next() && rs.getInt("allow_self_claim") == 1;
        }
    }

    /**
     * 级联删除原理图的所有关联记录（事务保护）
     * 删除顺序：staging_area_inventory → staging_areas → material_entries → schematics
     */
    public synchronized void deleteSchematicRecords(String schematicId) throws SQLException {
        beginTransaction();
        try {
            executeUpdate("DELETE FROM staging_area_inventory WHERE staging_area_id IN (SELECT id FROM staging_areas WHERE schematic_id = ?)", schematicId);
            executeUpdate("DELETE FROM staging_areas WHERE schematic_id = ?", schematicId);
            executeUpdate("DELETE FROM material_entries WHERE schematic_id = ?", schematicId);
            executeUpdate("DELETE FROM schematics WHERE id = ?", schematicId);
            commitTransaction();
        } catch (SQLException e) {
            rollbackAfterFailure(e);
            throw e;
        }
    }

    /**
     * 封存数据库：拒绝新的 SQL 与事务准入，回滚未完成事务并唤醒等待者。
     * 幂等；已封存/已关闭时不做任何事。连接仍保持打开，最终由 {@link #close()} 释放。
     */
    public synchronized void seal() {
        if (state == State.SEALED || state == State.CLOSED) {
            return;
        }
        state = State.SEALED;
        try {
            closeOpenQueryResults("数据库封存");
            abortActiveTransaction("数据库封存");
        } finally {
            // 无论回滚过程发生什么，都必须唤醒等待者
            notifyAll();
        }
    }

    /**
     * 数据库是否处于可执行 SQL 的 OPEN 状态。
     */
    public synchronized boolean isOpen() {
        return state == State.OPEN;
    }

    /**
     * 回滚未完成事务并清除归属。只有回滚成功才恢复 auto-commit；
     * 失败时交由 {@link #sealAfterFailedCleanup} 关闭连接，避免提交半成品。
     */
    private void abortActiveTransaction(String reason) {
        if (transactionDepth == 0 && transactionOwner == null) {
            return;
        }
        Connection conn = connection;
        boolean rolledBack = false;
        if (conn != null) {
            try {
                conn.rollback();
                rolledBack = true;
            } catch (SQLException e) {
                SyncMaterial.LOGGER.warn("回滚未完成事务失败（{}）", reason, e);
            }
        }
        if (!rolledBack) {
            sealAfterFailedCleanup(conn, reason);
            return;
        }
        transactionDepth = 0;
        transactionRollbackOnly = false;
        transactionOwner = null;
        try {
            if (!conn.getAutoCommit()) {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            SyncMaterial.LOGGER.warn("恢复事务 auto-commit 失败（{}）", reason, e);
        }
    }

    /**
     * 关闭数据库连接。幂等；会先回滚未完成事务并拒绝后续 SQL。
     */
    public synchronized void close() {
        if (state == State.CLOSED) {
            return;
        }
        state = State.CLOSED;
        try {
            closeOpenQueryResults("数据库关闭");
            abortActiveTransaction("数据库关闭");
        } finally {
            Connection conn = connection;
            connection = null;
            try {
                if (conn != null) {
                    try {
                        conn.close();
                        SyncMaterial.LOGGER.info("数据库连接已关闭");
                    } catch (SQLException e) {
                        SyncMaterial.LOGGER.error("关闭数据库连接失败", e);
                    }
                }
            } finally {
                notifyAll();
            }
        }
    }
}
