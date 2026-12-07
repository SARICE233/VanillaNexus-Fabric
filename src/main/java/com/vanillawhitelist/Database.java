package com.vanillawhitelist;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** SQLite 持久化。表结构与 Paper 版保持一致：kv_store + message_queue */
public class Database {
	/** 消息队列上限，超出后丢弃最旧的 */
	private static final int MAX_QUEUE = 1000;

	/** 一条待投递消息（带行号，便于投递成功后再删除） */
	public record Queued(long id, String message) {
	}

	private final Path file;
	private final Object lock = new Object();
	private Connection conn;

	public Database(Path dir) {
		this.file = dir.resolve("data.db");
	}

	/** @return 是否成功打开（失败时降级为无持久化，不影响插件其余功能） */
	public boolean open() {
		synchronized (lock) {
			try {
				if (file.getParent() != null) Files.createDirectories(file.getParent());
				Class.forName("org.sqlite.JDBC");
				conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
				try (Statement st = conn.createStatement()) {
					// 与 titles.db 保持一致：WAL + 忙等，避免 HTTP 线程与主线程互相 SQLITE_BUSY
					st.execute("PRAGMA journal_mode=WAL");
					st.execute("PRAGMA busy_timeout=5000");
				} catch (SQLException ignored) {
					// WAL 不可用时退回默认日志模式
				}
				createTables();
				return true;
			} catch (Throwable t) {
				VanillaWhitelistMod.LOGGER.error("[VWL] 数据库打开失败，本次运行不做持久化", t);
				conn = null;
				return false;
			}
		}
	}

	public void close() {
		synchronized (lock) {
			try {
				if (conn != null) conn.close();
			} catch (Exception ignored) {
			}
			conn = null;
		}
	}

	public boolean isReady() {
		synchronized (lock) {
			return conn != null;
		}
	}

	private void createTables() throws SQLException {
		try (Statement st = conn.createStatement()) {
			st.executeUpdate("CREATE TABLE IF NOT EXISTS kv_store (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
			st.executeUpdate("CREATE TABLE IF NOT EXISTS message_queue (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at INTEGER NOT NULL, message TEXT NOT NULL)");
			st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_msg_created ON message_queue(created_at)");
			st.executeUpdate("CREATE TABLE IF NOT EXISTS player_totals ("
					+ "uuid TEXT PRIMARY KEY, name TEXT NOT NULL,"
					+ "first_join INTEGER NOT NULL DEFAULT 0, last_join INTEGER NOT NULL DEFAULT 0,"
					+ "playtime_seconds INTEGER NOT NULL DEFAULT 0, deaths INTEGER NOT NULL DEFAULT 0,"
					+ "kills INTEGER NOT NULL DEFAULT 0, blocks_placed INTEGER NOT NULL DEFAULT 0,"
					+ "blocks_broken INTEGER NOT NULL DEFAULT 0, distance_cm INTEGER NOT NULL DEFAULT 0,"
					+ "advancements INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0)");
			st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_totals_playtime ON player_totals(playtime_seconds DESC)");
			st.executeUpdate("CREATE TABLE IF NOT EXISTS command_seen (command_id TEXT PRIMARY KEY, seen_at INTEGER NOT NULL)");
			st.executeUpdate("CREATE TABLE IF NOT EXISTS temp_whitelist ("
					+ "name TEXT PRIMARY KEY, uuid TEXT, expires_at INTEGER NOT NULL,"
					+ "created_at INTEGER NOT NULL, source TEXT)");
			st.executeUpdate("CREATE TABLE IF NOT EXISTS command_audit ("
					+ "id INTEGER PRIMARY KEY AUTOINCREMENT, command_id TEXT, action TEXT,"
					+ "player_name TEXT, success INTEGER NOT NULL, detail TEXT, created_at INTEGER NOT NULL)");
		}
	}

	public long getLong(String key, long defaultValue) {
		synchronized (lock) {
			if (conn == null) return defaultValue;
			try (PreparedStatement ps = conn.prepareStatement("SELECT value FROM kv_store WHERE key = ?")) {
				ps.setString(1, key);
				try (ResultSet rs = ps.executeQuery()) {
					if (rs.next()) return Long.parseLong(rs.getString(1));
				}
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] getLong 失败: {}", e.toString());
			}
			return defaultValue;
		}
	}

	public void setLong(String key, long value) {
		synchronized (lock) {
			if (conn == null) return;
			try (PreparedStatement ps = conn.prepareStatement(
					"INSERT INTO kv_store(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value")) {
				ps.setString(1, key);
				ps.setString(2, Long.toString(value));
				ps.executeUpdate();
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] setLong 失败: {}", e.toString());
			}
		}
	}

	/** 一次读出所有 player_* 计数键，供离线导入时批量合并，避免每名玩家查 4 次库 */
	public Map<String, Long> allPlayerLongs() {
		Map<String, Long> out = new HashMap<>();
		synchronized (lock) {
			if (conn == null) return out;
			try (Statement st = conn.createStatement();
				 ResultSet rs = st.executeQuery("SELECT key, value FROM kv_store WHERE key LIKE 'player_%'")) {
				while (rs.next()) {
					try {
						out.put(rs.getString(1), Long.parseLong(rs.getString(2)));
					} catch (NumberFormatException ignored) {
					}
				}
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 读取玩家计数失败: {}", e.toString());
			}
		}
		return out;
	}

	public long incrementLong(String key, long delta) {
		synchronized (lock) {
			long v = getLong(key, 0L) + delta;
			setLong(key, v);
			return v;
		}
	}

	/** 批量写入（单事务） */
	public void bulkUpsertLong(Map<String, Long> entries) {
		if (entries == null || entries.isEmpty()) return;
		synchronized (lock) {
			if (conn == null) return;
			try {
				boolean auto = conn.getAutoCommit();
				conn.setAutoCommit(false);
				try (PreparedStatement ps = conn.prepareStatement(
						"INSERT INTO kv_store(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value")) {
					for (Map.Entry<String, Long> e : entries.entrySet()) {
						ps.setString(1, e.getKey());
						ps.setString(2, Long.toString(e.getValue()));
						ps.addBatch();
					}
					ps.executeBatch();
				}
				conn.commit();
				conn.setAutoCommit(auto);
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] bulkUpsert 失败: {}", e.toString());
				try { conn.rollback(); } catch (Exception ignored) { }
			}
		}
	}

	/**
	 * 批量入队（单事务）。超出上限时删除最旧的消息。
	 *
	 * @return 被丢弃的旧消息条数
	 */
	public int enqueueMessages(List<String> messages) {
		if (messages == null || messages.isEmpty()) return 0;
		synchronized (lock) {
			if (conn == null) return 0;
			try {
				boolean auto = conn.getAutoCommit();
				conn.setAutoCommit(false);
				try {
					try (PreparedStatement ps = conn.prepareStatement(
							"INSERT INTO message_queue(created_at, message) VALUES(?, ?)")) {
						for (String json : messages) {
							if (json == null) continue;
							ps.setLong(1, System.currentTimeMillis());
							ps.setString(2, json);
							ps.addBatch();
						}
						ps.executeBatch();
					}
					int dropped;
					try (PreparedStatement del = conn.prepareStatement(
							"DELETE FROM message_queue WHERE id NOT IN (SELECT id FROM message_queue ORDER BY id DESC LIMIT ?)")) {
						del.setInt(1, MAX_QUEUE);
						dropped = del.executeUpdate();
					}
					conn.commit();
					conn.setAutoCommit(auto);
					return dropped;
				} catch (Exception e) {
					try { conn.rollback(); } catch (Exception ignored) { }
					try { conn.setAutoCommit(auto); } catch (Exception ignored) { }
					throw e;
				}
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 批量入队失败: {}", e.toString());
				return 0;
			}
		}
	}

	/** 读取全部待发消息（不删除；投递成功后再调用 {@link #deleteMessages}） */
	public List<Queued> pollAll() {
		List<Queued> out = new ArrayList<>();
		synchronized (lock) {
			if (conn == null) return out;
			try (Statement st = conn.createStatement();
				 ResultSet rs = st.executeQuery("SELECT id, message FROM message_queue ORDER BY id ASC")) {
				while (rs.next()) out.add(new Queued(rs.getLong(1), rs.getString(2)));
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 读取队列失败: {}", e.toString());
			}
		}
		return out;
	}

	/** 投递成功后删除对应行（单事务） */
	public void deleteMessages(List<Long> ids) {
		if (ids == null || ids.isEmpty()) return;
		synchronized (lock) {
			if (conn == null) return;
			boolean auto = true;
			try {
				auto = conn.getAutoCommit();
				conn.setAutoCommit(false);
				try (PreparedStatement ps = conn.prepareStatement("DELETE FROM message_queue WHERE id = ?")) {
					for (Long id : ids) {
						if (id == null) continue;
						ps.setLong(1, id);
						ps.addBatch();
					}
					ps.executeBatch();
				}
				conn.commit();
				conn.setAutoCommit(auto);
			} catch (Exception e) {
				try { conn.rollback(); } catch (Exception ignored) { }
				try { conn.setAutoCommit(auto); } catch (Exception ignored) { }
				VanillaWhitelistMod.LOGGER.debug("[VWL] 删除已投递消息失败: {}", e.toString());
			}
		}
	}

	public int queueSize() {
		synchronized (lock) {
			if (conn == null) return 0;
			try (Statement st = conn.createStatement();
				 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM message_queue")) {
				if (rs.next()) return rs.getInt(1);
			} catch (Exception ignored) { }
			return 0;
		}
	}

	// ---------------------------------------------------------------- 玩家累计数据

	/**
	 * 批量写入玩家累计数据（单事务）。冲突时取两者的较大值，
	 * 保证导入旧存档不会把模组运行期已经累计的数据改小。
	 */
	public void upsertPlayerTotals(List<PlayerTotals.Row> rows) {
		if (rows == null || rows.isEmpty()) return;
		synchronized (lock) {
			if (conn == null) return;
			boolean auto = true;
			try {
				auto = conn.getAutoCommit();
				conn.setAutoCommit(false);
				try (PreparedStatement ps = conn.prepareStatement(
						"INSERT INTO player_totals(uuid, name, first_join, last_join, playtime_seconds,"
								+ " deaths, kills, blocks_placed, blocks_broken, distance_cm, advancements, updated_at)"
								+ " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
								+ " ON CONFLICT(uuid) DO UPDATE SET"
								+ " name = CASE WHEN excluded.name <> '' AND excluded.name <> 'unknown'"
								+ "   AND excluded.last_join >= player_totals.last_join"
								+ "   THEN excluded.name ELSE player_totals.name END,"
								+ " first_join = CASE WHEN player_totals.first_join = 0 THEN excluded.first_join"
								+ "   ELSE player_totals.first_join END,"
								+ " last_join = MAX(player_totals.last_join, excluded.last_join),"
								+ " playtime_seconds = MAX(player_totals.playtime_seconds, excluded.playtime_seconds),"
								+ " deaths = MAX(player_totals.deaths, excluded.deaths),"
								+ " kills = MAX(player_totals.kills, excluded.kills),"
								+ " blocks_placed = MAX(player_totals.blocks_placed, excluded.blocks_placed),"
								+ " blocks_broken = MAX(player_totals.blocks_broken, excluded.blocks_broken),"
								+ " distance_cm = MAX(player_totals.distance_cm, excluded.distance_cm),"
								+ " advancements = MAX(player_totals.advancements, excluded.advancements),"
								+ " updated_at = MAX(player_totals.updated_at, excluded.updated_at)")) {
					for (PlayerTotals.Row row : rows) {
						if (row == null || row.uuid() == null) continue;
						ps.setString(1, row.uuid());
						ps.setString(2, row.name() == null ? "unknown" : row.name());
						ps.setLong(3, row.firstJoin());
						ps.setLong(4, row.lastJoin());
						ps.setLong(5, row.playtimeSeconds());
						ps.setLong(6, row.deaths());
						ps.setLong(7, row.kills());
						ps.setLong(8, row.blocksPlaced());
						ps.setLong(9, row.blocksBroken());
						ps.setLong(10, row.distanceCm());
						ps.setLong(11, row.advancements());
						ps.setLong(12, row.updatedAt());
						ps.addBatch();
					}
					ps.executeBatch();
				}
				conn.commit();
				conn.setAutoCommit(auto);
			} catch (Exception e) {
				try { conn.rollback(); } catch (Exception ignored) { }
				try { conn.setAutoCommit(auto); } catch (Exception ignored) { }
				VanillaWhitelistMod.LOGGER.debug("[VWL] 写入玩家累计失败: {}", e.toString());
			}
		}
	}

	public List<PlayerTotals.Row> allPlayerTotals() {
		List<PlayerTotals.Row> out = new ArrayList<>();
		synchronized (lock) {
			if (conn == null) return out;
			try (Statement st = conn.createStatement();
				 ResultSet rs = st.executeQuery(
						 "SELECT uuid, name, first_join, last_join, playtime_seconds, deaths, kills,"
								 + " blocks_placed, blocks_broken, distance_cm, advancements, updated_at"
								 + " FROM player_totals ORDER BY playtime_seconds DESC, uuid ASC")) {
				while (rs.next()) {
					out.add(new PlayerTotals.Row(rs.getString(1), rs.getString(2), rs.getLong(3),
							rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7),
							rs.getLong(8), rs.getLong(9), rs.getLong(10), rs.getLong(11), rs.getLong(12)));
				}
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 读取玩家累计失败: {}", e.toString());
			}
		}
		return out;
	}

	public int countPlayerTotals() {
		synchronized (lock) {
			if (conn == null) return 0;
			try (Statement st = conn.createStatement();
				 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM player_totals")) {
				if (rs.next()) return rs.getInt(1);
			} catch (Exception ignored) { }
			return 0;
		}
	}

	// ---------------------------------------------------------------- 指令去重（跨重启）

	/**
	 * 记录一条已执行的远端指令 id。
	 *
	 * @return true 表示首次出现；false 表示重复（应忽略）
	 */
	public boolean markCommandSeen(String commandId) {
		if (commandId == null || commandId.isBlank()) return false;
		synchronized (lock) {
			if (conn == null) return true; // 无持久化时退回内存去重
			try (PreparedStatement ps = conn.prepareStatement(
					"INSERT OR IGNORE INTO command_seen(command_id, seen_at) VALUES(?, ?)")) {
				ps.setString(1, commandId);
				ps.setLong(2, System.currentTimeMillis());
				if (ps.executeUpdate() == 0) return false;
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 指令去重写入失败: {}", e.toString());
				return true;
			}
			try (Statement st = conn.createStatement()) {
				st.executeUpdate("DELETE FROM command_seen WHERE command_id NOT IN"
						+ " (SELECT command_id FROM command_seen ORDER BY seen_at DESC LIMIT 512)");
			} catch (Exception ignored) {
			}
			return true;
		}
	}

	/** 启动时恢复最近执行过的指令 id。 */
	public Set<String> loadSeenCommands(int limit) {
		Set<String> out = new LinkedHashSet<>();
		synchronized (lock) {
			if (conn == null) return out;
			try (PreparedStatement ps = conn.prepareStatement(
					"SELECT command_id FROM command_seen ORDER BY seen_at DESC LIMIT ?")) {
				ps.setInt(1, Math.max(1, limit));
				try (ResultSet rs = ps.executeQuery()) {
					while (rs.next()) out.add(rs.getString(1));
				}
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 读取指令去重失败: {}", e.toString());
			}
		}
		return out;
	}

	// ---------------------------------------------------------------- 临时白名单

	public boolean upsertTempWhitelist(TempWhitelist.Entry entry) {
		if (entry == null || entry.name() == null) return false;
		synchronized (lock) {
			if (conn == null) return false;
			try (PreparedStatement ps = conn.prepareStatement(
					"INSERT INTO temp_whitelist(name, uuid, expires_at, created_at, source) VALUES(?, ?, ?, ?, ?)"
							+ " ON CONFLICT(name) DO UPDATE SET uuid = excluded.uuid,"
							+ " expires_at = excluded.expires_at, source = excluded.source")) {
				ps.setString(1, entry.name());
				ps.setString(2, entry.uuid());
				ps.setLong(3, entry.expiresAt());
				ps.setLong(4, entry.createdAt());
				ps.setString(5, entry.source());
				return ps.executeUpdate() > 0;
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 写入临时白名单失败: {}", e.toString());
				return false;
			}
		}
	}

	public void deleteTempWhitelist(String name) {
		synchronized (lock) {
			if (conn == null || name == null) return;
			try (PreparedStatement ps = conn.prepareStatement("DELETE FROM temp_whitelist WHERE name = ?")) {
				ps.setString(1, name);
				ps.executeUpdate();
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 删除临时白名单失败: {}", e.toString());
			}
		}
	}

	public TempWhitelist.Entry tempWhitelist(String name) {
		synchronized (lock) {
			if (conn == null || name == null) return null;
			try (PreparedStatement ps = conn.prepareStatement(
					"SELECT name, uuid, expires_at, created_at, source FROM temp_whitelist WHERE name = ?")) {
				ps.setString(1, name);
				try (ResultSet rs = ps.executeQuery()) {
					if (rs.next()) return readTempWhitelist(rs);
				}
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 读取临时白名单失败: {}", e.toString());
			}
		}
		return null;
	}

	public List<TempWhitelist.Entry> tempWhitelistAll() {
		List<TempWhitelist.Entry> out = new ArrayList<>();
		synchronized (lock) {
			if (conn == null) return out;
			try (Statement st = conn.createStatement();
				 ResultSet rs = st.executeQuery(
						 "SELECT name, uuid, expires_at, created_at, source FROM temp_whitelist ORDER BY expires_at ASC")) {
				while (rs.next()) out.add(readTempWhitelist(rs));
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 读取临时白名单列表失败: {}", e.toString());
			}
		}
		return out;
	}

	public List<TempWhitelist.Entry> expiredTempWhitelist(long now) {
		List<TempWhitelist.Entry> out = new ArrayList<>();
		synchronized (lock) {
			if (conn == null) return out;
			try (PreparedStatement ps = conn.prepareStatement(
					"SELECT name, uuid, expires_at, created_at, source FROM temp_whitelist WHERE expires_at <= ?")) {
				ps.setLong(1, now);
				try (ResultSet rs = ps.executeQuery()) {
					while (rs.next()) out.add(readTempWhitelist(rs));
				}
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 读取到期白名单失败: {}", e.toString());
			}
		}
		return out;
	}

	private static TempWhitelist.Entry readTempWhitelist(ResultSet rs) throws SQLException {
		return new TempWhitelist.Entry(rs.getString(1), rs.getString(2), rs.getLong(3),
				rs.getLong(4), rs.getString(5));
	}

	// ---------------------------------------------------------------- 指令审计

	public record AuditEntry(String commandId, String action, String playerName,
							 boolean success, String detail, long createdAt) {
	}

	public void auditCommand(String commandId, String action, String playerName, boolean success, String detail) {
		synchronized (lock) {
			if (conn == null) return;
			try (PreparedStatement ps = conn.prepareStatement(
					"INSERT INTO command_audit(command_id, action, player_name, success, detail, created_at)"
							+ " VALUES(?, ?, ?, ?, ?, ?)")) {
				ps.setString(1, commandId);
				ps.setString(2, action);
				ps.setString(3, playerName);
				ps.setInt(4, success ? 1 : 0);
				ps.setString(5, detail);
				ps.setLong(6, System.currentTimeMillis());
				ps.executeUpdate();
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 审计写入失败: {}", e.toString());
				return;
			}
			try (Statement st = conn.createStatement()) {
				st.executeUpdate("DELETE FROM command_audit WHERE id NOT IN"
						+ " (SELECT id FROM command_audit ORDER BY id DESC LIMIT 2000)");
			} catch (Exception ignored) {
			}
		}
	}

	public List<AuditEntry> recentAudit(int limit) {
		List<AuditEntry> out = new ArrayList<>();
		synchronized (lock) {
			if (conn == null) return out;
			try (PreparedStatement ps = conn.prepareStatement(
					"SELECT command_id, action, player_name, success, detail, created_at"
							+ " FROM command_audit ORDER BY id DESC LIMIT ?")) {
				ps.setInt(1, Math.max(1, limit));
				try (ResultSet rs = ps.executeQuery()) {
					while (rs.next()) {
						out.add(new AuditEntry(rs.getString(1), rs.getString(2), rs.getString(3),
								rs.getInt(4) != 0, rs.getString(5), rs.getLong(6)));
					}
				}
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 读取审计失败: {}", e.toString());
			}
		}
		return out;
	}
}
