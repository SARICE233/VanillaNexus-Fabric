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

/**
 * 处理网站下发的指令（HTTP 模式：指令来自上报响应的 commands 数组）。
 * 指令结果不直接回复，而是 push 进待发队列，随下一次 POST 回传——
 * 上界是 pollIntervalSeconds，对白名单操作来说足够。
 */
public class MessageHandler {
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
			default -> { }
		}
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
		srv.execute(() -> {
			try {
				UserWhiteList wl = srv.getPlayerList().getWhiteList();
				UserWhiteListEntry existing = findByName(wl, name);
				if (!add) {
					if (existing == null) {
						result(id, action, false, name, "NOT_WHITELISTED");
						return;
					}
					wl.remove(existing);
					wl.save();
					VanillaWhitelistMod.LOGGER.info("[VWL] 白名单移除成功: {}", name);
					result(id, action, true, name, null);
					return;
				}
				if (!srv.getPlayerList().isUsingWhitelist()) {
					result(id, action, false, name, "WHITELIST_DISABLED");
					return;
				}
				if (existing != null) {
					result(id, action, false, name, "ALREADY_WHITELISTED");
					return;
				}
				wl.add(new UserWhiteListEntry(resolve(srv, name)));
				wl.save();
				VanillaWhitelistMod.LOGGER.info("[VWL] 白名单添加成功: {}", name);
				result(id, action, true, name, null);
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.error("[VWL] 白名单操作异常", e);
				result(id, action, false, name, "INTERNAL_ERROR");
			}
		});
	}

	/**
	 * 供游戏内命令调用：执行白名单操作。
	 * 必须在服务端线程调用。@return 错误码；成功返回 null
	 */
	public static String applyWhitelist(MinecraftServer srv, String name, boolean add) {
		String nameError = validatePlayerName(name);
		if (nameError != null) return nameError;
		try {
			UserWhiteList wl = srv.getPlayerList().getWhiteList();
			UserWhiteListEntry existing = findByName(wl, name);
			if (!add) {
				if (existing == null) return "NOT_WHITELISTED";
				wl.remove(existing);
				wl.save();
				return null;
			}
			if (!srv.getPlayerList().isUsingWhitelist()) return "WHITELIST_DISABLED";
			if (existing != null) return "ALREADY_WHITELISTED";
			wl.add(new UserWhiteListEntry(resolve(srv, name)));
			wl.save();
			return null;
		} catch (Exception e) {
			VanillaWhitelistMod.LOGGER.error("[VWL] 白名单操作异常", e);
			return "INTERNAL_ERROR";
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

	/** 解析玩家资料：优先在线玩家，其次 Mojang 档案解析，最后离线档案兜底 */
	private static NameAndId resolve(MinecraftServer srv, String name) {
		try {
			ServerPlayer online = srv.getPlayerList().getPlayerByName(name);
			if (online != null) return new NameAndId(online.getGameProfile());
			Optional<GameProfile> fetched = srv.services().profileResolver().fetchByName(name);
			if (fetched.isPresent()) return new NameAndId(fetched.get());
		} catch (Exception e) {
			VanillaWhitelistMod.LOGGER.debug("[VWL] 解析玩家资料失败: {}", e.toString());
		}
		return NameAndId.createOffline(name);
	}

	/** 指令结果入待发队列，随下一次 POST 回传网站 */
	private void result(String id, String action, boolean success, String name, String error) {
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
}
