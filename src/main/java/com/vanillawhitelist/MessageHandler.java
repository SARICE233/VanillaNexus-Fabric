package com.vanillawhitelist;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.UserWhiteList;
import net.minecraft.server.players.UserWhiteListEntry;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 处理网站下发的指令（HTTP 模式：指令来自上报响应的 commands 数组）。
 * 指令结果不直接回复，而是 push 进待发队列，随下一次 POST 回传。
 *
 * <p>白名单写入必须在服务端线程执行；Mojang 档案解析是阻塞网络调用，放到独立
 * 守护线程，解析完成后再切回服务端线程落库——避免远程加白把 tick 卡住。</p>
 */
public class MessageHandler {

	private static final ExecutorService PROFILE_LOOKUP = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "VWL-ProfileLookup");
		t.setDaemon(true);
		return t;
	});

	/** 异步白名单操作的结果回调；error 为 null 表示成功 */
	public interface WhitelistCallback {
		void done(String error, String playerName);
	}

	private final VwlConfig config;
	private volatile MinecraftServer server;
	private volatile Transport transport;

	public MessageHandler(VwlConfig config) { this.config = config; }
	public void setServer(MinecraftServer s) { this.server = s; }
	public MinecraftServer getServer() { return server; }
	public void setTransport(Transport t) { this.transport = t; }

	/** 处理一条网站指令（跑在 HTTP 线程，白名单操作会切回服务端线程执行） */
	public void handleCommand(String json) {
		JsonObject msg;
		try {
			msg = JsonParser.parseString(json).getAsJsonObject();
		} catch (Exception e) {
			return;
		}
		String type = str(msg, "type");
		if (type == null) return;
		switch (type) {
			case "whitelist_add" -> whitelist(msg, true);
			case "whitelist_remove" -> whitelist(msg, false);
			case "whitelist_add_temp" -> whitelistTemp(msg);
			case "player_data_request" -> requestPlayerData(msg);
			default -> { }
		}
	}

	/** 网站下发临时白名单（到期自动移除）。 */
	private void whitelistTemp(JsonObject msg) {
		String id = str(msg, "id");
		String name = str(msg, "player_name");
		String action = "whitelist_add_temp";
		MinecraftServer srv = server;
		if (srv == null) {
			result(id, action, false, name, "INTERNAL_ERROR");
			return;
		}
		String nameError = validatePlayerName(name);
		if (nameError != null) {
			result(id, action, false, name, nameError);
			return;
		}
		long now = System.currentTimeMillis();
		long expiresAt;
		try {
			if (msg.has("expires_at") && !msg.get("expires_at").isJsonNull()) {
				expiresAt = msg.get("expires_at").getAsLong();
			} else {
				long seconds = msg.has("duration_seconds") && !msg.get("duration_seconds").isJsonNull()
						? msg.get("duration_seconds").getAsLong() : 86_400L;
				expiresAt = now + seconds * 1000L;
			}
		} catch (RuntimeException e) {
			result(id, action, false, name, "INVALID_DURATION");
			return;
		}
		long min = now + 60_000L;
		long max = now + 365L * 24L * 3600_000L;
		if (expiresAt < min || expiresAt > max) {
			result(id, action, false, name, "INVALID_DURATION");
			return;
		}
		String source = str(msg, "source");
		if (source == null || source.isBlank()) source = "remote";
		final long expiry = expiresAt;
		final String origin = source;
		srv.execute(() -> addTempWhitelistAsync(srv, name, expiry, origin,
				(error, resolved) -> result(id, action, error == null, resolved, error)));
	}

	/**
	 * 临时白名单的核心实现：已有临时记录则续期；否则先加白，再记录到期时间。
	 * 结果回调在服务端线程执行。
	 */
	public static void addTempWhitelistAsync(MinecraftServer srv, String name, long expiresAt,
											 String source, WhitelistCallback callback) {
		String nameError = validatePlayerName(name);
		if (nameError != null) {
			callback.done(nameError, name);
			return;
		}
		TempWhitelist.Entry existing = TempWhitelist.get(name);
		if (existing != null) {
			if (TempWhitelist.add(name, existing.uuid(), expiresAt, source)) {
				callback.done(null, name);
			} else {
				callback.done("INTERNAL_ERROR", name);
			}
			return;
		}
		applyWhitelistAsync(srv, name, true, (error, resolved) -> {
			if (error != null) {
				callback.done(error, resolved);
				return;
			}
			String uuid = whitelistUuid(srv, name);
			if (!TempWhitelist.add(name, uuid, expiresAt, source)) {
				// 加白成功但到期记录没写进去：回滚，避免变成永久白名单
				removeWhitelistIfMatches(srv, name, uuid, (rollbackError, ignored) -> { });
				callback.done("INTERNAL_ERROR", name);
				return;
			}
			callback.done(null, resolved);
		});
	}

	/** 临时白名单到期移除：仅当 UUID 仍与记录一致时才移除。 */
	public static void removeWhitelistIfMatches(MinecraftServer srv, String name, String uuid,
												WhitelistCallback callback) {
		if (srv == null) {
			callback.done("INTERNAL_ERROR", name);
			return;
		}
		try {
			UserWhiteList wl = srv.getPlayerList().getWhiteList();
			UserWhiteListEntry existing = findByName(wl, name);
			if (existing == null) {
				callback.done(null, name);
				return;
			}
			NameAndId user = existing.getUser();
			if (uuid != null && user != null && user.id() != null
					&& !uuid.equals(user.id().toString())) {
				callback.done("UUID_MISMATCH", name);
				return;
			}
			wl.remove(existing);
			wl.save();
			callback.done(null, name);
		} catch (Exception e) {
			VanillaWhitelistMod.LOGGER.error("[VWL] 移除临时白名单失败", e);
			callback.done("INTERNAL_ERROR", name);
		}
	}

	private static String whitelistUuid(MinecraftServer srv, String name) {
		try {
			UserWhiteListEntry entry = findByName(srv.getPlayerList().getWhiteList(), name);
			if (entry == null || entry.getUser() == null || entry.getUser().id() == null) return null;
			return entry.getUser().id().toString();
		} catch (Exception e) {
			return null;
		}
	}

	/** 网站请求全量玩家累计（远端数据丢失后的恢复入口）。 */
	private void requestPlayerData(JsonObject msg) {
		String id = str(msg, "id");
		MinecraftServer srv = server;
		if (srv == null) {
			playerDataAck(id, false, "INTERNAL_ERROR", 0, 0);
			return;
		}
		try {
			// 导出前先刷新在线玩家，保证快照包含当前会话的数据
			srv.execute(() -> {
				PlayerTotals.snapshotOnline(srv);
				PlayerTotals.exportSnapshot(id, (ok, players, pages, error) ->
						playerDataAck(id, ok, error, players, pages));
			});
		} catch (Exception e) {
			playerDataAck(id, false, "INTERNAL_ERROR", 0, 0);
		}
	}

	private void playerDataAck(String id, boolean ok, String error, int players, int pages) {
		VanillaWhitelistMod.LOGGER.info("[VWL][audit] 结果 id={} action=player_data_request success={} players={} pages={} error={}",
				id, ok, players, pages, error);
		VanillaWhitelistMod.auditCommand(id, "player_data_request", null, ok, error);
		JsonObject ack = new JsonObject();
		ack.addProperty("type", "player_data_ack");
		if (id != null) ack.addProperty("id", id);
		ack.addProperty("success", ok);
		if (ok) {
			ack.addProperty("players", players);
			ack.addProperty("pages", pages);
		} else if (error != null) {
			ack.addProperty("error", error);
		}
		Transport t = transport;
		if (t != null) t.push(ack.toString());
	}

	private void whitelist(JsonObject msg, boolean add) {
		String id = str(msg, "id");
		String name = str(msg, "player_name");
		String action = add ? "whitelist_add" : "whitelist_remove";
		MinecraftServer srv = server;
		if (srv == null) {
			result(id, action, false, name, "INTERNAL_ERROR");
			return;
		}
		String nameError = validatePlayerName(name);
		if (nameError != null) {
			result(id, action, false, name, nameError);
			return;
		}
		try {
			srv.execute(() -> applyWhitelistAsync(srv, name, add, (error, resolved) ->
					result(id, action, error == null, resolved != null ? resolved : name, error)));
		} catch (Exception e) {
			result(id, action, false, name, "INTERNAL_ERROR");
		}
	}

	/**
	 * 在服务端线程发起一次白名单操作。
	 * 在线玩家与离线模式服务器立即完成；正版服务器对离线玩家做异步档案解析。
	 */
	public static void applyWhitelistAsync(MinecraftServer srv, String name, boolean add, WhitelistCallback callback) {
		String nameError = validatePlayerName(name);
		if (nameError != null) {
			callback.done(nameError, name);
			return;
		}
		UserWhiteList wl;
		try {
			wl = srv.getPlayerList().getWhiteList();
		} catch (Exception e) {
			callback.done("INTERNAL_ERROR", name);
			return;
		}
		UserWhiteListEntry existing = findByName(wl, name);
		if (!add) {
			if (existing == null) {
				callback.done("NOT_WHITELISTED", name);
				return;
			}
			try {
				wl.remove(existing);
				wl.save();
				VanillaWhitelistMod.LOGGER.info("[VWL] 白名单移除成功: {}", name);
				callback.done(null, name);
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.error("[VWL] 白名单操作异常", e);
				callback.done("INTERNAL_ERROR", name);
			}
			return;
		}
		if (!srv.getPlayerList().isUsingWhitelist()) {
			callback.done("WHITELIST_DISABLED", name);
			return;
		}
		if (existing != null) {
			callback.done("ALREADY_WHITELISTED", name);
			return;
		}
		ServerPlayer online = srv.getPlayerList().getPlayerByName(name);
		if (online != null) {
			addEntry(srv, wl, new NameAndId(online.getGameProfile()), name, callback);
			return;
		}
		if (!srv.usesAuthentication()) {
			addEntry(srv, wl, NameAndId.createOffline(name), name, callback);
			return;
		}
		CompletableFuture.supplyAsync(() -> fetchProfile(srv, name), PROFILE_LOOKUP)
				.whenComplete((profile, error) -> {
					try {
						srv.execute(() -> completeAdd(srv, name, profile, error, callback));
					} catch (Exception e) {
						callback.done("INTERNAL_ERROR", name);
					}
				});
	}

	private static void completeAdd(MinecraftServer srv, String name, GameProfile profile,
									Throwable error, WhitelistCallback callback) {
		if (error != null || profile == null) {
			VanillaWhitelistMod.LOGGER.warn("[VWL] 无法解析玩家档案: {}（{}）", name,
					error == null ? "未找到" : error.toString());
			callback.done("PROFILE_LOOKUP_FAILED", name);
			return;
		}
		UserWhiteList wl = srv.getPlayerList().getWhiteList();
		UserWhiteListEntry again = findByName(wl, name);
		if (again != null) {
			callback.done("ALREADY_WHITELISTED", name);
			return;
		}
		if (!srv.getPlayerList().isUsingWhitelist()) {
			callback.done("WHITELIST_DISABLED", name);
			return;
		}
		addEntry(srv, wl, new NameAndId(profile), name, callback);
	}

	private static void addEntry(MinecraftServer srv, UserWhiteList wl, NameAndId user,
								 String name, WhitelistCallback callback) {
		try {
			if (!srv.getPlayerList().isUsingWhitelist()) {
				callback.done("WHITELIST_DISABLED", name);
				return;
			}
			wl.add(new UserWhiteListEntry(user));
			wl.save();
			VanillaWhitelistMod.LOGGER.info("[VWL] 白名单添加成功: {}", name);
			callback.done(null, user.name() != null ? user.name() : name);
		} catch (Exception e) {
			VanillaWhitelistMod.LOGGER.error("[VWL] 白名单操作异常", e);
			callback.done("INTERNAL_ERROR", name);
		}
	}

	private static GameProfile fetchProfile(MinecraftServer srv, String name) {
		try {
			Optional<GameProfile> fetched = srv.services().profileResolver().fetchByName(name);
			return fetched.orElse(null);
		} catch (Exception e) {
			VanillaWhitelistMod.LOGGER.debug("[VWL] 解析玩家资料失败: {}", e.toString());
			return null;
		}
	}

	/** @return 错误码；合法则返回 null */
	public static String validatePlayerName(String name) {
		if (name == null || name.isEmpty()) return "PLAYER_NAME_EMPTY";
		if (name.length() < 3 || name.length() > 16) return "PLAYER_NAME_INVALID_LENGTH";
		if (!name.matches("[A-Za-z0-9_]+")) return "PLAYER_NAME_INVALID_CHARS";
		return null;
	}

	private static UserWhiteListEntry findByName(UserWhiteList wl, String name) {
		for (UserWhiteListEntry e : wl.getEntries()) {
			NameAndId u = e.getUser();
			if (u != null && u.name() != null && u.name().equalsIgnoreCase(name)) return e;
		}
		return null;
	}

	/** 指令结果入待发队列，随下一次 POST 回传网站 */
	private void result(String id, String action, boolean success, String name, String error) {
		VanillaWhitelistMod.LOGGER.info("[VWL][audit] 结果 id={} action={} success={} player={} error={}",
				id, action, success, name, error);
		VanillaWhitelistMod.auditCommand(id, action, name, success, error);
		JsonObject o = new JsonObject();
		o.addProperty("type", "whitelist_result");
		if (id != null) o.addProperty("id", id);
		o.addProperty("action", action);
		o.addProperty("success", success);
		if (name != null) o.addProperty("player_name", name);
		if (error != null) o.addProperty("error", error);
		Transport t = transport;
		if (t != null) t.push(o.toString());
	}

	private static String str(JsonObject o, String key) {
		return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : null;
	}

	/** 保留给后台任务读取的配置（当前未使用，避免未读字段告警） */
	VwlConfig configRef() { return config; }
}
