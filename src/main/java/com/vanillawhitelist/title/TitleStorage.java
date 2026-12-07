package com.vanillawhitelist.title;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 称号系统的 SQLite 持久化（独立库文件 config/titles.db，与上报用的 data.db 分开）。
 *
 * <p>四张表：</p>
 * <ul>
 *   <li>{@code titles_owned(uuid, title_id, unlocked_at)} —— 已解锁称号</li>
 *   <li>{@code title_selected(uuid, title_id)} —— 当前装备的称号（每人至多一个）</li>
 *   <li>{@code title_lock(uuid, role)} —— 控制台下发的 fuzhu/pain 锁</li>
 *   <li>{@code title_contribution(uuid, item_id, amount)} —— 矿物商店的捐献累计</li>
 * </ul>
 *
 * <p><b>线程安全</b>：所有读写都在同一个 {@code lock} 监视器下串行执行，
 * 连接只在临界区内使用；SQLite 单连接本来就不支持并发写，串行化是唯一正确做法。</p>
 *
 * <p><b>失败降级</b>：库打不开时 {@code conn == null}，所有查询返回「空/0」，
 * 所有写入返回 false，绝不抛异常打断服务器启动或 tick。</p>
 */
public final class TitleStorage implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("vanillawhitelist");

    /** 称号库文件名（相对 config/）。 */
    public static final String FILE_NAME = "titles.db";

    /** 表名：已解锁称号。 */
    public static final String TABLE_OWNED = "titles_owned";
    /** 表名：当前装备的称号。 */
    public static final String TABLE_SELECTED = "title_selected";
    /** 表名：控制台特权锁。 */
    public static final String TABLE_LOCK = "title_lock";
    /** 表名：捐献累计。 */
    public static final String TABLE_CONTRIBUTION = "title_contribution";

    /** 称号 id 最大长度，与 {@code TitleSpec.MAX_ID_LENGTH} 对齐。 */
    public static final int MAX_TITLE_ID_LENGTH = 48;
    /** 物品 id 最大长度。 */
    public static final int MAX_ITEM_ID_LENGTH = 128;
    /** 单条捐献累计的上限，防止被刷成天文数字后溢出。 */
    public static final long MAX_CONTRIBUTION = 1_000_000_000L;
    /** 合法角色名（与 LockSpec 对齐）。 */
    public static final Set<String> ROLES = Collections.unmodifiableSet(
            new LinkedHashSet<>(java.util.Arrays.asList("fuzhu", "pain")));

    private final Path file;
    private final Object lock = new Object();
    private Connection conn;

    public TitleStorage(Path dir) {
        this.file = dir == null ? null : dir.resolve(FILE_NAME);
    }

    /** 库文件路径（dir 为 null 时返回 null）。 */
    public Path file() {
        return file;
    }

    /**
     * 打开数据库并建表。
     *
     * @return 是否成功；失败时降级为「无持久化」，不影响其余功能
     */
    public boolean open() {
        synchronized (lock) {
            if (conn != null) {
                return true;
            }
            if (file == null) {
                LOGGER.error("[title] 称号库目录为 null，本次运行不做持久化");
                return false;
            }
            try {
                Path parent = file.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Class.forName("org.sqlite.JDBC");
                conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
                try (Statement st = conn.createStatement()) {
                    st.execute("PRAGMA journal_mode=WAL");
                } catch (SQLException ignored) {
                    // WAL 不可用（只读介质等）不算失败，退回默认日志模式
                }
                createTables();
                return true;
            } catch (Throwable t) {
                LOGGER.error("[title] 称号库打开失败，本次运行不做持久化", t);
                closeQuietly();
                return false;
            }
        }
    }

    private void createTables() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS " + TABLE_OWNED
                    + " (uuid TEXT NOT NULL, title_id TEXT NOT NULL, unlocked_at INTEGER NOT NULL,"
                    + " PRIMARY KEY (uuid, title_id))");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_titles_owned_uuid ON " + TABLE_OWNED + "(uuid)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS " + TABLE_SELECTED
                    + " (uuid TEXT NOT NULL PRIMARY KEY, title_id TEXT NOT NULL)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS " + TABLE_LOCK
                    + " (uuid TEXT NOT NULL, role TEXT NOT NULL, PRIMARY KEY (uuid, role))");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS " + TABLE_CONTRIBUTION
                    + " (uuid TEXT NOT NULL, item_id TEXT NOT NULL, amount INTEGER NOT NULL,"
                    + " PRIMARY KEY (uuid, item_id))");
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            closeQuietly();
        }
    }

    private void closeQuietly() {
        try {
            if (conn != null) {
                conn.close();
            }
        } catch (Exception ignored) {
            // 关闭失败没有补救手段，忽略即可
        }
        conn = null;
    }

    public boolean isReady() {
        synchronized (lock) {
            return conn != null;
        }
    }

    // ---------------------------------------------------------------- titles_owned

    /** 已解锁称号（按解锁时间升序）。 */
    public Set<String> owned(UUID uuid) {
        requireUuid(uuid);
        Set<String> out = new LinkedHashSet<>();
        synchronized (lock) {
            if (conn == null) {
                return out;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT title_id FROM " + TABLE_OWNED + " WHERE uuid = ? ORDER BY unlocked_at ASC, title_id ASC")) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            } catch (SQLException e) {
                LOGGER.debug("[title] 读取已解锁称号失败: {}", e.toString());
            }
        }
        return out;
    }

    public boolean isOwned(UUID uuid, String titleId) {
        requireUuid(uuid);
        String id = normalizeTitleId(titleId);
        synchronized (lock) {
            if (conn == null) {
                return false;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM " + TABLE_OWNED + " WHERE uuid = ? AND title_id = ? LIMIT 1")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, id);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            } catch (SQLException e) {
                LOGGER.debug("[title] 查询称号归属失败: {}", e.toString());
                return false;
            }
        }
    }

    /**
     * 解锁称号（幂等）。
     *
     * @return true 表示本次确实新增；已拥有或写库失败返回 false
     */
    public boolean unlock(UUID uuid, String titleId) {
        requireUuid(uuid);
        String id = normalizeTitleId(titleId);
        synchronized (lock) {
            if (conn == null) {
                return false;
            }
            if (isOwnedLocked(uuid, id)) {
                return false;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO " + TABLE_OWNED + " (uuid, title_id, unlocked_at) VALUES (?, ?, ?)")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, id);
                ps.setLong(3, System.currentTimeMillis());
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                LOGGER.debug("[title] 解锁称号失败: {}", e.toString());
                return false;
            }
        }
    }

    /** 撤销称号（管理员回收）；若正在装备则同时清掉装备。 */
    public boolean revoke(UUID uuid, String titleId) {
        requireUuid(uuid);
        String id = normalizeTitleId(titleId);
        synchronized (lock) {
            if (conn == null) {
                return false;
            }
            boolean changed = false;
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM " + TABLE_OWNED + " WHERE uuid = ? AND title_id = ?")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, id);
                changed = ps.executeUpdate() > 0;
            } catch (SQLException e) {
                LOGGER.debug("[title] 撤销称号失败: {}", e.toString());
                return false;
            }
            if (changed) {
                Optional<String> current = selected(uuid);
                if (current.isPresent() && current.get().equals(id)) {
                    clearSelected(uuid);
                }
            }
            return changed;
        }
    }

    // ---------------------------------------------------------------- title_selected

    /** 当前装备的称号；没有装备或读库失败返回空。 */
    public Optional<String> selected(UUID uuid) {
        requireUuid(uuid);
        synchronized (lock) {
            if (conn == null) {
                return Optional.empty();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT title_id FROM " + TABLE_SELECTED + " WHERE uuid = ?")) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.ofNullable(rs.getString(1));
                    }
                }
            } catch (SQLException e) {
                LOGGER.debug("[title] 读取装备称号失败: {}", e.toString());
            }
            return Optional.empty();
        }
    }

    /**
     * 装备称号：必须已拥有。
     *
     * @return true 表示已装备；未拥有或写库失败返回 false
     */
    public boolean equip(UUID uuid, String titleId) {
        requireUuid(uuid);
        String id = normalizeTitleId(titleId);
        synchronized (lock) {
            if (conn == null) {
                return false;
            }
            if (!isOwnedLocked(uuid, id)) {
                return false;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO " + TABLE_SELECTED + " (uuid, title_id) VALUES (?, ?)"
                            + " ON CONFLICT(uuid) DO UPDATE SET title_id = excluded.title_id")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, id);
                ps.executeUpdate();
                return true;
            } catch (SQLException e) {
                LOGGER.debug("[title] 装备称号失败: {}", e.toString());
                return false;
            }
        }
    }

    /** 取消装备。 */
    public boolean clearSelected(UUID uuid) {
        requireUuid(uuid);
        synchronized (lock) {
            if (conn == null) {
                return false;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM " + TABLE_SELECTED + " WHERE uuid = ?")) {
                ps.setString(1, uuid.toString());
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                LOGGER.debug("[title] 取消装备失败: {}", e.toString());
                return false;
            }
        }
    }

    // ---------------------------------------------------------------- title_lock

    /** 该玩家是否持有某个控制台锁。 */
    public boolean hasLock(UUID uuid, String role) {
        requireUuid(uuid);
        String r = normalizeRole(role);
        synchronized (lock) {
            if (conn == null) {
                return false;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM " + TABLE_LOCK + " WHERE uuid = ? AND role = ? LIMIT 1")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, r);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            } catch (SQLException e) {
                LOGGER.debug("[title] 查询特权锁失败: {}", e.toString());
                return false;
            }
        }
    }

    /** 下发控制台锁（幂等）。 */
    public boolean grantLock(UUID uuid, String role) {
        requireUuid(uuid);
        String r = normalizeRole(role);
        synchronized (lock) {
            if (conn == null) {
                return false;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT OR IGNORE INTO " + TABLE_LOCK + " (uuid, role) VALUES (?, ?)")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, r);
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                LOGGER.debug("[title] 下发特权锁失败: {}", e.toString());
                return false;
            }
        }
    }

    /** 撤销控制台锁。 */
    public boolean revokeLock(UUID uuid, String role) {
        requireUuid(uuid);
        String r = normalizeRole(role);
        synchronized (lock) {
            if (conn == null) {
                return false;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM " + TABLE_LOCK + " WHERE uuid = ? AND role = ?")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, r);
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                LOGGER.debug("[title] 撤销特权锁失败: {}", e.toString());
                return false;
            }
        }
    }

    /** 该玩家持有的全部锁。 */
    public Set<String> locks(UUID uuid) {
        requireUuid(uuid);
        Set<String> out = new LinkedHashSet<>();
        synchronized (lock) {
            if (conn == null) {
                return out;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT role FROM " + TABLE_LOCK + " WHERE uuid = ? ORDER BY role ASC")) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(rs.getString(1));
                    }
                }
            } catch (SQLException e) {
                LOGGER.debug("[title] 读取特权锁失败: {}", e.toString());
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- title_contribution

    /** 某玩家对某种物品的累计捐献。 */
    public long contribution(UUID uuid, String itemId) {
        requireUuid(uuid);
        String item = normalizeItemId(itemId);
        synchronized (lock) {
            if (conn == null) {
                return 0L;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT amount FROM " + TABLE_CONTRIBUTION + " WHERE uuid = ? AND item_id = ?")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, item);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getLong(1);
                    }
                }
            } catch (SQLException e) {
                LOGGER.debug("[title] 读取捐献失败: {}", e.toString());
            }
            return 0L;
        }
    }

    /** 该玩家全部捐献（itemId -> amount）。 */
    public Map<String, Long> contributions(UUID uuid) {
        requireUuid(uuid);
        Map<String, Long> out = new LinkedHashMap<>();
        synchronized (lock) {
            if (conn == null) {
                return out;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT item_id, amount FROM " + TABLE_CONTRIBUTION + " WHERE uuid = ? ORDER BY item_id ASC")) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.put(rs.getString(1), rs.getLong(2));
                    }
                }
            } catch (SQLException e) {
                LOGGER.debug("[title] 读取捐献列表失败: {}", e.toString());
            }
        }
        return out;
    }

    /**
     * 累加捐献。
     *
     * @param delta 本次新增数量；{@code <= 0} 视为非法输入，直接返回当前值且不写库
     * @return 累加后的总量；写库失败时返回原值
     */
    public long addContribution(UUID uuid, String itemId, long delta) {
        requireUuid(uuid);
        String item = normalizeItemId(itemId);
        if (delta <= 0L) {
            return contribution(uuid, item);
        }
        synchronized (lock) {
            if (conn == null) {
                return 0L;
            }
            long current = 0L;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT amount FROM " + TABLE_CONTRIBUTION + " WHERE uuid = ? AND item_id = ?")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, item);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        current = rs.getLong(1);
                    }
                }
            } catch (SQLException e) {
                LOGGER.debug("[title] 读取捐献失败: {}", e.toString());
                return 0L;
            }
            long next = current > MAX_CONTRIBUTION - delta ? MAX_CONTRIBUTION : current + delta;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO " + TABLE_CONTRIBUTION + " (uuid, item_id, amount) VALUES (?, ?, ?)"
                            + " ON CONFLICT(uuid, item_id) DO UPDATE SET amount = excluded.amount")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, item);
                ps.setLong(3, next);
                ps.executeUpdate();
                return next;
            } catch (SQLException e) {
                LOGGER.debug("[title] 累加捐献失败: {}", e.toString());
                return current;
            }
        }
    }

    // ---------------------------------------------------------------- 内部

    private boolean isOwnedLocked(UUID uuid, String id) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM " + TABLE_OWNED + " WHERE uuid = ? AND title_id = ? LIMIT 1")) {
            ps.setString(1, uuid.toString());
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            LOGGER.debug("[title] 查询称号归属失败: {}", e.toString());
            return false;
        }
    }

    private static void requireUuid(UUID uuid) {
        if (uuid == null) {
            throw new IllegalArgumentException("uuid 不能为 null");
        }
    }

    /**
     * 归一化称号 id：小写、去空白，只允许 {@code [a-z0-9_.-]}。
     *
     * @throws IllegalArgumentException 为 null、空白、超长或含非法字符时
     */
    static String normalizeTitleId(String titleId) {
        if (titleId == null) {
            throw new IllegalArgumentException("称号 id 不能为 null");
        }
        String id = titleId.trim().toLowerCase(Locale.ROOT);
        if (id.isEmpty()) {
            throw new IllegalArgumentException("称号 id 不能为空");
        }
        if (id.length() > MAX_TITLE_ID_LENGTH) {
            throw new IllegalArgumentException("称号 id 不能超过 " + MAX_TITLE_ID_LENGTH + " 个字符: " + titleId);
        }
        if (!id.matches("[a-z0-9_.-]+")) {
            throw new IllegalArgumentException("称号 id 只能包含小写字母/数字/_ . -: " + titleId);
        }
        return id;
    }

    /**
     * 归一化物品 id。
     *
     * @throws IllegalArgumentException 为 null、空白、超长或含控制字符时
     */
    static String normalizeItemId(String itemId) {
        if (itemId == null) {
            throw new IllegalArgumentException("物品 id 不能为 null");
        }
        String id = itemId.trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("物品 id 不能为空");
        }
        if (id.length() > MAX_ITEM_ID_LENGTH) {
            throw new IllegalArgumentException("物品 id 不能超过 " + MAX_ITEM_ID_LENGTH + " 个字符");
        }
        for (int i = 0; i < id.length(); i++) {
            if (Character.isISOControl(id.charAt(i))) {
                throw new IllegalArgumentException("物品 id 不能包含控制字符（位置 " + i + "）");
            }
        }
        return id;
    }

    /**
     * 归一化角色名：只接受 fuzhu / pain。
     *
     * @throws IllegalArgumentException 其它任何取值
     */
    static String normalizeRole(String role) {
        if (role == null) {
            throw new IllegalArgumentException("角色不能为 null");
        }
        String key = role.trim().toLowerCase(Locale.ROOT);
        if (!ROLES.contains(key)) {
            throw new IllegalArgumentException("角色只能是 fuzhu 或 pain，实际: " + role);
        }
        return key;
    }
}
