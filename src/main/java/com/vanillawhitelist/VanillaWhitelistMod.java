package com.vanillawhitelist;

import com.google.gson.JsonObject;
import com.vanillawhitelist.title.GuildService;
import com.vanillawhitelist.title.PrivilegeService;
import com.vanillawhitelist.title.TitleCommands;
import com.vanillawhitelist.title.TitleDisplay;
import com.vanillawhitelist.title.TitleGui;
import com.vanillawhitelist.title.TitleHooks;
import com.vanillawhitelist.title.TitleManager;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class VanillaWhitelistMod implements ModInitializer {
	public static final String MOD_ID = "vanillawhitelist";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	/** 通信协议版本。v2 起请求带 nonce，响应必须带 HMAC 签名。 */
	public static final int PROTOCOL_VERSION = 2;
	/** 实现标识，用于上报包体 */
	public static final String IMPL = "fabric-http";

	/**
	 * 给任意出站消息盖上 protocol_version。
	 * 所有出站消息（推送 + 指令结果）都经由此处，保证每条消息自描述。
	 */
	public static String stampProtocol(String json) {
		try {
			com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
			o.addProperty("protocol_version", protocolVersion());
			return new com.google.gson.Gson().toJson(o);
		} catch (Exception e) {
			return json;
		}
	}

	/** 当前生效的上报协议版本（1 或 2）。 */
	public static int protocolVersion() {
		VwlConfig c = config;
		return c == null ? PROTOCOL_VERSION : c.effectiveProtocolVersion();
	}

	/** 从模组元数据读取自身版本，避免与 gradle.properties 重复维护 */
	public static String implVersion() {
		try {
			return FabricLoader.getInstance().getModContainer(MOD_ID)
					.map(c -> c.getMetadata().getVersion().getFriendlyString())
					.orElse("unknown");
		} catch (Throwable t) {
			return "unknown";
		}
	}

	private static VwlConfig config;
	private static HttpTransport transport;
	private static MessageHandler handler;
	private static Database dbInstance;
	private static long tick = 0L;
	/** 当前服务器实例，供空服心跳线程只读使用 */
	private static volatile MinecraftServer serverRef;
	/** 最近一次收到服务端 tick 的时刻，用于判断 tick 是否已经停摆 */
	private static volatile long lastTickAt = 0L;
	/** 空服暂停时的兜底心跳调度器 */
	private static ScheduledExecutorService heartbeat;

	@Override
	public void onInitialize() {
		ServerLifecycleEvents.SERVER_STARTING.register(server -> {
			config = VwlConfig.load(FabricLoader.getInstance().getConfigDir());
			dbInstance = new Database(FabricLoader.getInstance().getConfigDir());
			dbInstance.open();
			Tracker.init(dbInstance);
			PlayerTotals.attach(dbInstance);
			StatsCollector.markServerStart();
			handler = new MessageHandler(config);
			handler.setServer(server);
			serverRef = server;
			tick = 0L;
			initTitles();
			if (!config.enabled) {
				LOGGER.info("[VWL] 配置中已禁用，不启动上报");
				return;
			}
			if (!checkSecret()) return;
			if (!checkUrl()) return;
			startTransport();
		});

		ServerLifecycleEvents.SERVER_STARTED.register(server ->
				PlayerTotals.importAll(server, false));

		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			TitleManager.shutdown();
			try {
				PlayerTotals.snapshotOnline(server);
			} catch (Throwable e) {
				LOGGER.debug("[VWL] 关服前保存玩家累计失败: {}", e.toString());
			}
			// 必须先停传输层：它要把内存队列落库、并等中断中的 HTTP 请求回收批次；
			// 数据库最后才关闭，否则在途消息会随 db.close() 一起丢。
			HttpTransport t = transport;
			transport = null;
			if (handler != null) handler.setTransport(null);
			if (t != null) t.stop();
			stopHeartbeat();
			Tracker.flush();
			serverRef = null;
			if (dbInstance != null) {
				dbInstance.close();
				dbInstance = null;
			}
			PlayerTotals.detach();
			handler = null;
			LOGGER.info("[VWL] 已停止");
		});

		ServerPlayConnectionEvents.JOIN.register((listener, sender, server) -> {
			ServerPlayer p = listener.player;
			// 假人（Chunkloader 等）spawn 也走注册流程，会触发本事件——不记、不推
			if (FakePlayers.excluded(config, p)) return;
			titleJoin(p);
			Tracker.onJoin(p);
			PlayerTotals.touch(p);
			push(playerEvent("join", p).toString());
		});

		ServerPlayConnectionEvents.DISCONNECT.register((listener, server) -> {
			ServerPlayer p = listener.player;
			if (FakePlayers.excluded(config, p)) return;
			titleLeave(p);
			long playtime = Tracker.onLeave(p);
			PlayerTotals.snapshotOnLeave(p);
			JsonObject o = playerEvent("leave", p);
			o.addProperty("playtime_seconds", playtime);
			push(o.toString());
		});

		ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
			if (entity instanceof ServerPlayer p) {
				// 假人在 marker/mobTarget 模式下可被"击杀"，同样不算玩家死亡
				if (FakePlayers.excluded(config, p)) return;
				JsonObject o = playerEvent("death", p);
				o.addProperty("cause", source.getMsgId());
				push(o.toString());
			}
		});

		PlayerBlockBreakEvents.AFTER.register((level, player, pos, state, blockEntity) -> {
			if (player instanceof ServerPlayer sp && !FakePlayers.excluded(config, sp)) {
				Tracker.onBlockBreak(sp, StatsCollector.dimensionName(sp.level().dimension().identifier()));
			}
		});

		// 区块首次生成即「探索」：这是 world_stats 里 chunks_generated 的数据来源。
		// 已探索区块没有直接 API，此前用已加载数冒充是错的；生成数是只增不减的真实累计。
		ServerChunkEvents.CHUNK_GENERATE.register((level, chunk) ->
				Tracker.onChunkGenerated(StatsCollector.dimensionName(level.dimension().identifier())));

		ServerTickEvents.END_SERVER_TICK.register(server -> {
			// 称号系统独立于上报开关：即使 config 未加载或上报被禁用，称号显示与 buff 也要刷新
			titleTick(server);
			if (config == null) return;
			lastTickAt = System.currentTimeMillis();
			for (ServerPlayer p : server.getPlayerList().getPlayers()) {
				if (FakePlayers.excluded(config, p)) continue;
				Tracker.DimensionChange change = Tracker.checkDimensionChange(p);
				if (change != null) {
					JsonObject o = playerEvent("dimension_change", p);
					o.addProperty("from", change.from());
					o.addProperty("to", change.to());
					push(o.toString());
				}
			}
			tick++;
			// 先落库再判断传输层：/vwl off 关掉上报后，统计仍要照常持久化
			if (tick % 600L == 0L) Tracker.flush();
			// 本地累计快照独立于网站可达性：远端丢了数据，本地仍要有最新值
			if (tick % (Math.max(60, config.playerStatsIntervalSeconds) * 20L) == 0L) {
				PlayerTotals.snapshotOnline(server);
			}
			if (transport == null) return;
			// 网站不可达时不采集定时快照：这些是「当前状态」而不是事件，
			// 缓存下来只会让网站恢复后收到一批过期遥测（与 Paper/WS 版行为对齐）。
			// 事件类消息（join/leave/death/advancement/dimension_change）不受影响，照常入队。
			if (!transport.isConnected()) return;
			if (tick % (Math.max(1, config.pushIntervalSeconds) * 20L) == 0L) {
				push(StatsCollector.serverStats(server, config).toString());
				JsonObject alert = StatsCollector.checkAlerts(server, config);
				if (alert != null) push(alert.toString());
			}
			if (tick % (Math.max(1, config.worldStatsIntervalSeconds) * 20L) == 0L) {
				push(StatsCollector.worldStats(server, config).toString());
			}
			if (tick % (Math.max(1, config.playerStatsIntervalSeconds) * 20L) == 0L) {
				push(StatsCollector.playerStatsBatch(server, config).toString());
				JsonObject adv = StatsCollector.playerAdvancements(server, config, true);
				if (adv.getAsJsonArray("players").size() > 0) push(adv.toString());
			}
		});

		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
			registerCommands(dispatcher);
			// /playertitle 与 /vwl 是两棵独立的命令树：前者玩家可用，后者仅管理员
			TitleCommands.register(dispatcher);
		});

		LOGGER.info("[VWL] VanillaWhitelist 模组已加载（HTTP 传输，MC 1.21.11）");
	}

	private static void startTransport() {
		transport = new HttpTransport(config, handler);
		handler.setTransport(transport);
		transport.setDatabase(dbInstance);
		try {
			transport.start();
			LOGGER.info("[VWL] 已启动 HTTP 上报：每 {} 秒 POST {}", Math.max(3, config.pollIntervalSeconds), config.url);
		} catch (Exception e) {
			LOGGER.error("[VWL] HTTP 上报启动失败", e);
			transport = null;
		}
		startHeartbeat();
	}

	/**
	 * 关掉传输层：先把引用摘掉再停调度器，避免停机过程中还有推送被塞进队列。
	 */
	private static void stopTransport() {
		HttpTransport t = transport;
		transport = null;
		stopHeartbeat();
		if (handler != null) handler.setTransport(null);
		if (t != null) t.stop();
	}

	/**
	 * 运行时总开关：/vwl on 与 /vwl off。
	 * 关掉 = 停止上报与指令接收；事件与统计仍照常采集落库，网站恢复后补发。
	 * 状态会写回配置文件。
	 */
	private static int setEnabled(CommandSourceStack src, boolean enable) {
		if (config == null) {
			src.sendFailure(Component.literal("[VWL] 模组尚未初始化完成"));
			return 0;
		}
		if (config.enabled == enable) {
			// 配置说已开启但传输层没起来（例如启动时密钥/url 不合格），/vwl on 应修复而不是空转
			if (enable && transport == null) {
				if (!checkSecret()) {
					src.sendFailure(Component.literal("[VWL] 密钥不合格（为空 / 仍是默认值 / 短于 16 字符），未开启"));
					return 0;
				}
				if (!checkUrl()) {
					src.sendFailure(Component.literal("[VWL] url 未配置或不合法，未开启"));
					return 0;
				}
				if (handler == null) {
					handler = new MessageHandler(config);
					handler.setServer(src.getServer());
				}
				startTransport();
				src.sendSuccess(() -> Component.literal("[VWL] 已开启 HTTP 上报"), true);
				return 1;
			}
			src.sendSuccess(() -> Component.literal("[VWL] 上报服务已经是" + (enable ? "开启" : "关闭") + "状态"), false);
			return 1;
		}
		if (enable) {
			if (!checkSecret()) {
				src.sendFailure(Component.literal("[VWL] 密钥不合格（为空 / 仍是默认值 / 短于 16 字符），未开启"));
				return 0;
			}
			if (!checkUrl()) {
				src.sendFailure(Component.literal("[VWL] url 未配置或不合法（需以 http:// 或 https:// 开头），未开启"));
				return 0;
			}
			if (handler == null) {
				handler = new MessageHandler(config);
				handler.setServer(src.getServer());
			}
			config.enabled = true;
			startTransport();
			persistConfig(src);
			src.sendSuccess(() -> Component.literal("[VWL] 已开启 HTTP 上报"), true);
		} else {
			config.enabled = false;
			stopTransport();
			persistConfig(src);
			src.sendSuccess(() -> Component.literal("[VWL] 已关闭 HTTP 上报（统计仍照常落库）"), true);
		}
		return 1;
	}

	/** 把开关状态写回配置文件，使其重启后仍然生效 */
	private static void persistConfig(CommandSourceStack src) {
		if (!VwlConfig.save(FabricLoader.getInstance().getConfigDir(), config)) {
			src.sendFailure(Component.literal("[VWL] 配置写回失败，本次开关不会保留到重启后"));
		}
	}

	/**
	 * 空服暂停兜底心跳。
	 *
	 * 服务器连续 pause-when-empty-seconds（默认 60 秒）没有玩家在线时会暂停 tick，
	 * ServerTickEvent 不再触发，定时推送会整体停摆 —— 白名单服务器的常态恰恰是空的，
	 * 网站会因此把服务器误判为离线。这里用独立守护线程兜底：只有当
	 * 「tick 路径确实停了」且「当前确实没有玩家在线」时才补发一份心跳，
	 * 以免服务器真卡死时伪造存活信号。
	 */
	private static void heartbeatCheck() {
		try {
			MinecraftServer srv = serverRef;
			HttpTransport t = transport;
			if (srv == null || t == null || config == null || !t.isConnected()) return;
			int seconds = Math.max(5, config.pushIntervalSeconds);
			if (System.currentTimeMillis() - lastTickAt < seconds * 1000L + 5000L) return; // tick 路径正常
			if (!srv.getPlayerList().getPlayers().isEmpty()) return;  // 有玩家说明 tick 没停
			String json = StatsCollector.pausedHeartbeat(config);
			if (json == null) return;
			t.push(json);
			if (config.debug) LOGGER.info("[VWL] 服务器空置暂停，已补发一次心跳");
		} catch (Throwable e) {
			LOGGER.debug("[VWL] 心跳检查异常: {}", e.toString());
		}
	}

	private static void startHeartbeat() {
		stopHeartbeat();
		int seconds = Math.max(5, config != null ? config.pushIntervalSeconds : 30);
		heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "VWL-Heartbeat");
			t.setDaemon(true);
			return t;
		});
		lastTickAt = System.currentTimeMillis();
		heartbeat.scheduleWithFixedDelay(VanillaWhitelistMod::heartbeatCheck, seconds, seconds, TimeUnit.SECONDS);
	}

	private static void stopHeartbeat() {
		ScheduledExecutorService hb = heartbeat;
		heartbeat = null;
		if (hb != null) hb.shutdownNow();
	}

	/** 密钥强度校验，与 Paper 行为一致；不合格则拒绝启动上报 */
	private static boolean checkSecret() {
		if (config.isSecretStrong()) return true;
		LOGGER.error("============================================================");
		LOGGER.error(" 上报密钥为空、仍是默认值、或短于 16 字符！");
		LOGGER.error(" 请在 config/vanillawhitelist.json 里设置一个强随机 secret。");
		LOGGER.error(" 上报服务将不会启动。");
		LOGGER.error("============================================================");
		return false;
	}

	/** url 可用性校验；不合格则拒绝启动上报 */
	private static boolean checkUrl() {
		if (config.isUrlUsable()) {
			if (config.isInsecureHttp()) {
				LOGGER.warn("============================================================");
				LOGGER.warn(" 当前使用明文 http:// 接收端：secret 与下行指令都暴露在链路中。");
				LOGGER.warn(" 仅限本机回环或完全可信的内网；生产环境请改用 https:// 并删除 allowInsecureHttp。");
				LOGGER.warn("============================================================");
			}
			return true;
		}
		LOGGER.error("============================================================");
		LOGGER.error(" url 未配置或不合法：{}", config.url);
		LOGGER.error(" 请在 config/vanillawhitelist.json 里配置网站接收端地址，");
		LOGGER.error(" 例如 \"url\": \"https://example.com/vwl/ingest\"。");
		LOGGER.error(" 明文 http:// 默认被拒绝；确需使用时同时设置 \"allowInsecureHttp\": true。");
		LOGGER.error(" 上报服务将不会启动。");
		LOGGER.error("============================================================");
		return false;
	}

	/**
	 * 初始化称号系统：读配置 + 开存储 + 安装四个子系统。
	 *
	 * <p>任何异常都被吞掉并记日志：称号是附加功能，坏掉不能连累白名单与上报。</p>
	 */
	private static void initTitles() {
		try {
			TitleHooks.reset();
		} catch (Throwable e) {
			LOGGER.error("[VWL] 重置称号扩展点失败", e);
		}
		try {
			TitleManager manager = TitleManager.init(FabricLoader.getInstance().getConfigDir());
			LOGGER.info("[VWL] 称号系统已初始化：{} 个称号", manager.config().titles().size());
		} catch (Throwable e) {
			// 核心层挂了也要把子系统装上：桩的 install() 是空实现，装上不会有副作用，
			// 而漏装会让 T4-T7 的子系统在运行期完全没有入口。
			LOGGER.error("[VWL] 称号核心初始化失败", e);
		}
		installSubsystems();
		// 命令树在服务器构造期就注册了，此时 guild/lock 还没安装；装完立即同步，
		// 避免它们要等到第一个 20 tick 刷新周期才可用。
		try {
			TitleCommands.syncHooks();
		} catch (Throwable e) {
			LOGGER.debug("[VWL] 同步称号子命令失败: {}", e.toString());
		}
	}

	/**
	 * 依次安装四个子系统。
	 *
	 * <p>每个 install() 单独 try/catch：某个子系统实现有问题时，其余三个仍然可用，
	 * 且异常不会冒泡到服务器启动流程。</p>
	 */
	private static void installSubsystems() {
		try {
			TitleDisplay.install();
		} catch (Throwable e) {
			LOGGER.error("[VWL] TitleDisplay 安装失败", e);
		}
		try {
			TitleGui.install();
		} catch (Throwable e) {
			LOGGER.error("[VWL] TitleGui 安装失败", e);
		}
		try {
			GuildService.install();
		} catch (Throwable e) {
			LOGGER.error("[VWL] GuildService 安装失败", e);
		}
		try {
			PrivilegeService.install();
		} catch (Throwable e) {
			LOGGER.error("[VWL] PrivilegeService 安装失败", e);
		}
	}

	/** 每 tick 的称号刷新（内部按 20 tick 节流）。 */
	private static void titleTick(MinecraftServer server) {
		try {
			TitleManager manager = TitleManager.get();
			if (manager != null) manager.tick(server);
		} catch (Throwable e) {
			LOGGER.debug("[VWL] 称号 tick 异常: {}", e.toString());
		}
	}

	private static void titleJoin(ServerPlayer p) {
		try {
			TitleManager manager = TitleManager.get();
			if (manager != null) manager.onJoin(p);
		} catch (Throwable e) {
			LOGGER.debug("[VWL] 称号登录处理异常: {}", e.toString());
		}
	}

	private static void titleLeave(ServerPlayer p) {
		try {
			TitleManager manager = TitleManager.get();
			if (manager != null) manager.onLeave(p);
		} catch (Throwable e) {
			LOGGER.debug("[VWL] 称号离线处理异常: {}", e.toString());
		}
	}

	private static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("vwl")
				.requires(src -> src.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_ADMIN))
				.then(Commands.literal("status").executes(ctx -> {
					String state = transport != null ? transport.describeState() : "未启动";
					long dropped = transport != null ? transport.droppedMessages() : 0L;
					String metrics = transport == null
							? "协议: - | 响应: - | 验签: -"
							: "协议: v" + transport.protocolVersion()
							+ " | HTTP: " + transport.lastResponseStatus()
							+ " | 响应: " + transport.lastResponseBytes() + "B"
							+ " | 验签: " + transport.signatureState()
							+ " | nonce: " + transport.nonceState()
							+ (transport.signatureFailures() > 0
									? " | 连续失败: " + transport.signatureFailures()
									: "");
					ctx.getSource().sendSuccess(() -> Component.literal(
							"[VWL] 传输: HTTP | 服务: " + ((config != null && config.enabled) ? "已开启" : "已关闭")
									+ " | 网站: " + state
									+ " | 待发队列: " + (dbInstance != null ? dbInstance.queueSize() : 0)
									+ " | 累计玩家: " + PlayerTotals.playerCount()
									+ " | 已丢弃: " + dropped), false);
					ctx.getSource().sendSuccess(() -> Component.literal("[VWL] " + metrics), false);
					return 1;
				}))
				.then(Commands.literal("on").executes(ctx -> setEnabled(ctx.getSource(), true)))
				.then(Commands.literal("off").executes(ctx -> setEnabled(ctx.getSource(), false)))
				.then(Commands.literal("protocol")
						.then(Commands.argument("version", IntegerArgumentType.integer(1, 2))
								.executes(ctx -> {
									if (config == null) {
										ctx.getSource().sendFailure(Component.literal("[VWL] 模组尚未初始化完成"));
										return 0;
									}
									int version = IntegerArgumentType.getInteger(ctx, "version");
									config.protocolVersion = version;
									persistConfig(ctx.getSource());
									ctx.getSource().sendSuccess(() -> Component.literal(
											"[VWL] 上报协议已切换为 v" + version
													+ (version == 1 ? "（无 nonce/签名，仅灰度用）" : "（nonce + HMAC 签名）")), true);
									return 1;
								})))
				.then(Commands.literal("resync").executes(ctx -> {
					if (transport == null) {
						ctx.getSource().sendFailure(Component.literal("[VWL] 上报未启动，无法回传累计快照"));
						return 0;
					}
					MinecraftServer srv = ctx.getSource().getServer();
					PlayerTotals.snapshotOnline(srv);
					PlayerTotals.exportSnapshot(null, (ok, players, pages, error) -> {
						try {
							srv.execute(() -> {
								if (ok) {
									ctx.getSource().sendSuccess(() -> Component.literal(
											"[VWL] 已入队累计快照: " + players + " 名玩家 / " + pages + " 页"), false);
								} else {
									ctx.getSource().sendFailure(Component.literal("[VWL] 累计快照失败: " + error));
								}
							});
						} catch (Exception ignored) {
						}
					});
					return 1;
				}))
				.then(Commands.literal("import").executes(ctx -> {
					PlayerTotals.importAll(ctx.getSource().getServer(), true);
					ctx.getSource().sendSuccess(() -> Component.literal(
							"[VWL] 已开始重新扫描 world/stats、world/advancements 与 usercache"), false);
					return 1;
				}))
				.then(Commands.literal("stats").executes(ctx -> {
					if (config == null || transport == null) {
						ctx.getSource().sendFailure(Component.literal("[VWL] 上报未启动"));
						return 0;
					}
					// 推一次「全量快照」：四条都是当前状态，不含历史事件。
					// 命令跑在服务端线程，直接读玩家/世界是安全的。
					MinecraftServer srv = ctx.getSource().getServer();
					transport.push(StatsCollector.serverStats(srv, config).toString());
					transport.push(StatsCollector.worldStats(srv, config).toString());
					transport.push(StatsCollector.playerStatsBatch(srv, config).toString());
					transport.push(StatsCollector.playerAdvancements(srv, config, false).toString());
					ctx.getSource().sendSuccess(() -> Component.literal(
							"[VWL] 已入队全量快照：server_stats / world_stats / player_stats_batch / player_advancements（随下次 POST 发出）"), false);
					return 1;
				}))
				.then(Commands.literal("reload").executes(ctx -> reload(ctx.getSource())))
				.then(Commands.literal("whitelist")
						.then(Commands.literal("add")
								.then(Commands.argument("player", StringArgumentType.word())
										.executes(ctx -> whitelistCommand(ctx, true))))
						.then(Commands.literal("remove")
								.then(Commands.argument("player", StringArgumentType.word())
										.executes(ctx -> whitelistCommand(ctx, false))))));
	}

	private static int whitelistCommand(CommandContext<CommandSourceStack> ctx, boolean add) {
		CommandSourceStack src = ctx.getSource();
		String name = StringArgumentType.getString(ctx, "player");
		MessageHandler.applyWhitelistAsync(src.getServer(), name, add, (error, resolved) -> {
			if (error == null) {
				src.sendSuccess(() -> Component.literal("[VWL] " + (add ? "已添加白名单: " : "已移除白名单: ") + resolved), true);
			} else {
				src.sendFailure(Component.literal("[VWL] 操作失败: " + error));
			}
		});
		return 1;
	}

	private static int reload(CommandSourceStack src) {
		VwlConfig fresh = VwlConfig.load(FabricLoader.getInstance().getConfigDir());
		stopTransport();
		config = fresh;
		// 必须重建 handler：它持有的是旧 config 的引用，改了 secret 后不重建会继续用旧密钥
		handler = new MessageHandler(config);
		handler.setServer(src.getServer());
		if (!config.enabled) {
			src.sendSuccess(() -> Component.literal("[VWL] 配置已重载（上报已禁用）"), false);
			return 1;
		}
		if (!checkSecret()) {
			src.sendFailure(Component.literal("[VWL] 配置已重载，但密钥不合格，上报未启动"));
			return 0;
		}
		if (!checkUrl()) {
			src.sendFailure(Component.literal("[VWL] 配置已重载，但 url 不合法，上报未启动"));
			return 0;
		}
		startTransport();
		src.sendSuccess(() -> Component.literal("[VWL] 配置已重载，HTTP 上报已重启"), false);
		return 1;
	}

	/** 成就达成：计数 + 实时推送明细（供 Mixin 调用） */
	public static void onAdvancementEarned(ServerPlayer p, String advancementId) {
		Tracker.onAdvancement(p);
		JsonObject o = playerEvent("advancement", p);
		o.addProperty("advancement", advancementId);
		push(o.toString());
	}

	private static JsonObject playerEvent(String event, ServerPlayer p) {
		JsonObject o = new JsonObject();
		o.addProperty("type", "player_event");
		o.addProperty("event", event);
		o.addProperty("player_name", p.getName().getString());
		o.addProperty("player_uuid", p.getUUID().toString());
		return o;
	}

	private static void push(String json) {
		if (transport != null) transport.push(json);
	}

	/** 供本地累计导出等子系统入队消息。 */
	public static void pushMessage(String json) {
		push(json);
	}

	public static boolean isSiteReachable() {
		return transport != null && transport.isConnected();
	}

	public static VwlConfig config() { return config; }

	/** 当前服务器实例；未启动/已停止时为 null（只读，供称号等子系统使用）。 */
	public static MinecraftServer server() { return serverRef; }

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
	}
}
