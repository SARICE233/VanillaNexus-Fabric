package com.vanillawhitelist;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * HTTP 短请求传输（本版唯一的传输层，无长连接）。
 *
 * <p>每个周期向网站 POST 一批待发消息，网站响应里捎回待执行指令。投递语义为
 * 「至少一次」：数据库中的消息在拿到 2xx 之前不删除；失败只回灌内存中的新消息，
 * 因此进程崩溃最多造成重复，不会造成丢失（队列上限触发的丢弃单独计数）。</p>
 *
 * <p>下行指令必须同时满足：响应体 HMAC-SHA256 签名正确 + 回显本次请求的 nonce +
 * 指令 id 未执行过。缺任何一项都只记日志、不执行，遥测投递本身不受影响。</p>
 */
public class HttpTransport implements Transport {

	/** 内存待发队列上限，超出丢弃最旧的（落库队列另有 1000 条上限） */
	private static final int MAX_LIVE = 2000;
	/** 失败日志的节流间隔：同一种失败每 5 分钟最多刷屏一次 */
	private static final long FAIL_LOG_INTERVAL_MS = 5 * 60_000L;
	/** 单次响应最多执行的指令数，防止被灌爆主线程任务队列 */
	private static final int MAX_COMMANDS_PER_RESPONSE = 50;
	/** 响应体大小上限（字节），超出则整份忽略 */
	private static final int MAX_RESPONSE_BYTES = 1_048_576;
	private static final int REQUEST_TIMEOUT_SECONDS = 15;
	/** 已执行指令 id 的 LRU 容量 */
	private static final int SEEN_COMMAND_LIMIT = 512;
	private static final String SIGNATURE_HEADER = "X-VWL-Signature";

	private final VwlConfig config;
	private final MessageHandler handler;
	private volatile Database db;

	/**
	 * 强制 HTTP/1.1。Java 的 HttpClient 默认 Version.HTTP_2，对 http:// （明文）目标会先发
	 * h2c 升级（Connection: Upgrade, HTTP2-Settings + Upgrade: h2c）。
	 * 多数反代（nginx < 1.25.1 的明文 http2、宝塔/1Panel 默认站点）都不收 h2c，直接回
	 * 405 Method Not Allowed —— 请求根本到不了网站代码，日志却只显示 405，极易被误判成
	 * 「地址写错」。2026-12-06 实测：同一 URL 带 h2c 头 → 405；走 1.1 → 正常进业务（401/200）。
	 */
	private final HttpClient http = HttpClient.newBuilder()
			.version(HttpClient.Version.HTTP_1_1)
			.connectTimeout(Duration.ofSeconds(10))
			.build();
	private final ScheduledExecutorService scheduler;
	/** 待发消息（已盖协议版本号）。只在 HTTP 线程或同步块里取放 */
	private final ArrayDeque<String> outbox = new ArrayDeque<>();
	/** 保证 stop() 与 cycle() 不会同时搬运队列 */
	private final ReentrantLock cycleLock = new ReentrantLock();
	private final SecureRandom random = new SecureRandom();
	/** 已执行过的网站指令 id，防止响应重放或网站重发造成二次执行 */
	private final Map<String, Boolean> seenCommands = new LinkedHashMap<>(256, 0.75f, true) {
		private static final long serialVersionUID = 1L;

		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
			return size() > SEEN_COMMAND_LIMIT;
		}
	};

	private volatile boolean running = false;
	private volatile long lastSuccessAt = 0L;
	private volatile long lastFailLogAt = 0L;
	private volatile String lastFailReason = null;
	private final AtomicLong droppedLive = new AtomicLong();
	private final AtomicLong droppedQueue = new AtomicLong();

	// 诊断指标：/vwl status 与日志用
	private volatile int lastResponseStatus = 0;
	private volatile int lastResponseBytes = 0;
	private volatile String signatureState = "N/A";
	private volatile String nonceState = "N/A";
	private volatile int signatureFailures = 0;
	private volatile String loggedSignatureState = "";
	private volatile long lastMetricsLogAt = 0L;
	private volatile boolean legacyWarningLogged = false;

	public HttpTransport(VwlConfig config, MessageHandler handler) {
		this.config = config;
		this.handler = handler;
		this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "VWL-HTTP");
			t.setDaemon(true);
			return t;
		});
	}

	public void setDatabase(Database database) {
		this.db = database;
		if (database != null && database.isReady()) {
			synchronized (seenCommands) {
				seenCommands.clear();
				for (String id : database.loadSeenCommands(SEEN_COMMAND_LIMIT)) {
					seenCommands.put(id, Boolean.TRUE);
				}
			}
		}
	}

	@Override
	public void start() {
		running = true;
		int seconds = Math.max(3, config.pollIntervalSeconds);
		scheduler.scheduleWithFixedDelay(this::cycle, 2, seconds, TimeUnit.SECONDS);
	}

	@Override
	public void push(String json) {
		if (!running) return;
		String payload = VanillaWhitelistMod.stampProtocol(json);
		synchronized (outbox) {
			outbox.addLast(payload);
			while (outbox.size() > MAX_LIVE) {
				outbox.pollFirst();
				droppedLive.incrementAndGet();
			}
		}
	}

	/** 是否「网站可达」：最近一次 POST 成功距今不超过 3 个轮询周期（至少 60 秒） */
	@Override
	public boolean isConnected() {
		if (!running) return false;
		long windowMs = Math.max(60, 3 * Math.max(3, config.pollIntervalSeconds)) * 1000L;
		return lastSuccessAt > 0L && System.currentTimeMillis() - lastSuccessAt < windowMs;
	}

	/**
	 * 停止传输层。先中断在途请求，再把内存 outbox 落库，保证重启后还能补发。
	 * 必须在 Database.close() 之前调用。
	 */
	@Override
	public void stop() {
		running = false;
		scheduler.shutdownNow();
		try {
			// 等满一个请求超时：HTTP 线程可能正卡在 connect/send，提前关库会让它在途批次丢失
			if (!scheduler.awaitTermination(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
				VanillaWhitelistMod.LOGGER.warn("[VWL] HTTP 线程未能在 {} 秒内退出，可能有少量消息未能落库",
						REQUEST_TIMEOUT_SECONDS);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		persistOutbox();
	}

	/** 上次 POST 的状态描述，供 /vwl status 显示 */
	public String describeState() {
		if (isConnected()) return "正常（" + config.url + "）";
		if (lastFailReason != null) return "失败：" + lastFailReason;
		return "尚未完成第一次上报（" + config.url + "）";
	}

	/** 丢弃计数（内存队列超限 + 落库队列超限） */
	public long droppedMessages() {
		return droppedLive.get() + droppedQueue.get();
	}

	/** 当前生效协议版本（1 或 2）。 */
	public int protocolVersion() {
		return config.effectiveProtocolVersion();
	}

	public int lastResponseStatus() {
		return lastResponseStatus;
	}

	/** 最近一次响应体的 UTF-8 字节数；v2 正常且 commands 为空时通常是 58 字节左右。 */
	public int lastResponseBytes() {
		return lastResponseBytes;
	}

	/** 最近一次验签状态：OK / FAIL / UNSIGNED / NONCE_FAIL / LEGACY / EMPTY / N/A。 */
	public String signatureState() {
		return signatureState;
	}

	/** 最近一次 nonce 校验状态：OK / FAIL / LEGACY / N/A。 */
	public String nonceState() {
		return nonceState;
	}

	public int signatureFailures() {
		return signatureFailures;
	}

	// ── 内部 ──────────────────────────────────────────────

	private void cycle() {
		if (!running) return;
		List<Database.Queued> dbRows = List.of();
		List<String> live = new ArrayList<>();
		cycleLock.lock();
		try {
			Database d = db;
			if (d != null && d.isReady()) dbRows = d.pollAll();
			synchronized (outbox) {
				while (!outbox.isEmpty()) live.add(outbox.pollFirst());
			}

			String nonce = newNonce();
			JsonObject body = new JsonObject();
			body.addProperty("type", "ingest");
			body.addProperty("secret", config.secret);
			body.addProperty("server_id", config.serverId);
			body.addProperty("protocol_version", config.effectiveProtocolVersion());
			body.addProperty("impl", VanillaWhitelistMod.IMPL);
			body.addProperty("impl_version", VanillaWhitelistMod.implVersion());
			body.addProperty("sent_at", System.currentTimeMillis());
			body.addProperty("nonce", nonce);
			JsonArray arr = new JsonArray();
			for (Database.Queued row : dbRows) arr.add(JsonParser.parseString(row.message()));
			for (String m : live) arr.add(JsonParser.parseString(m));
			body.add("messages", arr);

			HttpRequest req = HttpRequest.newBuilder(URI.create(config.url.trim()))
					.timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
					.header("Content-Type", "application/json; charset=utf-8")
					.header("User-Agent", "VanillaWhitelist/" + VanillaWhitelistMod.implVersion())
					.POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
					.build();
			HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
			lastResponseStatus = resp.statusCode();
			byte[] raw;
			try (InputStream in = resp.body()) {
				// 只读上限 + 1 字节：超过上限立即停止，避免恶意/故障站点把内存打高
				raw = in.readNBytes(MAX_RESPONSE_BYTES + 1);
			}
			boolean tooLarge = raw.length > MAX_RESPONSE_BYTES;
			lastResponseBytes = raw.length;
			String respBody = tooLarge ? null : new String(raw, StandardCharsets.UTF_8);

			if (resp.statusCode() / 100 == 2) {
				lastSuccessAt = System.currentTimeMillis();
				if (lastFailReason != null) {
					VanillaWhitelistMod.LOGGER.info("[VWL] 网站恢复可达，继续上报");
					lastFailReason = null;
				}
				List<Long> delivered = new ArrayList<>(dbRows.size());
				for (Database.Queued row : dbRows) delivered.add(row.id());
				Database d2 = db;
				if (d2 != null && d2.isReady()) d2.deleteMessages(delivered);
				handleCommands(resp.headers(), respBody, tooLarge, nonce);
				return;
			}
			String reason = "HTTP " + resp.statusCode();
			if (resp.statusCode() == 400) {
				reason += "（网站拒绝协议版本：确认 protocolVersion 为 1 或 2）";
			} else if (resp.statusCode() == 401 || resp.statusCode() == 403) {
				reason += "（网站拒绝，检查两侧 secret 是否一致）";
			} else if (resp.statusCode() == 405) {
				// 405 只可能来自反向代理：它拒掉了请求形态（h2c 升级 / 非 POST），没进网站代码
				reason += "（反代拒绝请求形态：确认 url 是站点入口 + /vwl/ingest，并确认本模组按 HTTP/1.1 发送）";
			} else if (resp.statusCode() == 404) {
				reason += "（路径不存在：url 必须以 /vwl/ingest 结尾）";
			}
			fail(live, reason);
		} catch (InterruptedException e) {
			fail(live, "interrupted");
			Thread.currentThread().interrupt();
		} catch (Exception e) {
			fail(live, e.toString());
		} finally {
			maybeLogMetrics();
			cycleLock.unlock();
		}
	}

	/**
	 * 投递失败：数据库里的消息不删除，下个周期原样重试；内存里的新消息回写数据库。
	 * 数据库不可用时才退回内存队列（可能丢，但总比静默丢弃可追踪）。
	 */
	private void fail(List<String> live, String reason) {
		if (!live.isEmpty()) {
			Database d = db;
			if (d != null && d.isReady()) {
				droppedQueue.addAndGet(d.enqueueMessages(live));
			} else {
				synchronized (outbox) {
					for (int i = live.size() - 1; i >= 0; i--) {
						outbox.addFirst(live.get(i));
					}
				}
			}
		}
		lastFailReason = reason;
		long now = System.currentTimeMillis();
		if (now - lastFailLogAt >= FAIL_LOG_INTERVAL_MS) {
			lastFailLogAt = now;
			VanillaWhitelistMod.LOGGER.warn("[VWL] 上报失败（{}），本轮 {} 条待重试: {}",
					reason, live.size(), config.url);
		}
	}

	/** 停止时把内存队列落库，避免 /vwl off、reload、关服丢掉未发出的消息 */
	private void persistOutbox() {
		List<String> pending = new ArrayList<>();
		synchronized (outbox) {
			while (!outbox.isEmpty()) pending.add(outbox.pollFirst());
		}
		if (pending.isEmpty()) return;
		Database d = db;
		if (d != null && d.isReady()) {
			droppedQueue.addAndGet(d.enqueueMessages(pending));
		} else {
			VanillaWhitelistMod.LOGGER.warn("[VWL] 数据库不可用，{} 条待发消息未能落库", pending.size());
		}
	}

	/**
	 * 处理响应指令。
	 *
	 * <p>v2：必须通过 HMAC + nonce 校验；v1：兼容旧站点的无签名响应（仅灰度用）。</p>
	 */
	private void handleCommands(HttpHeaders headers, String body, boolean tooLarge, String requestNonce) {
		if (config.effectiveProtocolVersion() <= 1) {
			handleLegacyCommands(body, tooLarge);
			return;
		}
		if (tooLarge) {
			signatureState = "TOO_LARGE";
			nonceState = "N/A";
			VanillaWhitelistMod.LOGGER.warn("[VWL] 网站响应超过 {} 字节，已忽略其中的指令", MAX_RESPONSE_BYTES);
			return;
		}
		if (body == null || body.isBlank()) {
			signatureState = "EMPTY";
			nonceState = "N/A";
			return;
		}
		String signature = headers.firstValue(SIGNATURE_HEADER).orElse(null);
		if (signature == null) {
			authFailure("UNSIGNED", "响应头缺少 " + SIGNATURE_HEADER, false);
			return;
		}
		if (!verifySignature(body, signature)) {
			authFailure("FAIL", "HMAC 不匹配（确认签名对象是响应体原始字节、hex 不带 sha256= 前缀）", false);
			return;
		}
		JsonObject root;
		try {
			root = JsonParser.parseString(body).getAsJsonObject();
		} catch (Exception e) {
			signatureState = "OK";
			nonceState = "N/A";
			return;
		}
		String echoed = root.has("nonce") && root.get("nonce").isJsonPrimitive()
				? root.get("nonce").getAsString() : null;
		if (echoed == null || !constantTimeEquals(echoed, requestNonce)) {
			authFailure("OK", "响应 nonce 缺失或与本次请求不一致", true);
			return;
		}
		String key = "OK/OK";
		if (!key.equals(loggedSignatureState)) {
			loggedSignatureState = key;
			VanillaWhitelistMod.LOGGER.info("[VWL] 网站响应验签通过（v2，{} 字节，HTTP {}）",
					lastResponseBytes, lastResponseStatus);
		}
		signatureState = "OK";
		nonceState = "OK";
		signatureFailures = 0;
		executeCommands(root);
	}

	/** v1 旧协议：响应无签名，直接解析 commands；只建议灰度期使用。 */
	private void handleLegacyCommands(String body, boolean tooLarge) {
		signatureState = "LEGACY";
		nonceState = "LEGACY";
		signatureFailures = 0;
		if (!legacyWarningLogged) {
			legacyWarningLogged = true;
			VanillaWhitelistMod.LOGGER.warn("[VWL] 当前为协议 v1：下行指令没有 nonce/签名，仅建议灰度期使用");
		}
		if (tooLarge) {
			VanillaWhitelistMod.LOGGER.warn("[VWL] 网站响应超过 {} 字节，已忽略其中的指令", MAX_RESPONSE_BYTES);
			return;
		}
		if (body == null || body.isBlank()) return;
		try {
			executeCommands(JsonParser.parseString(body).getAsJsonObject());
		} catch (Exception ignored) {
		}
	}

	private void executeCommands(JsonObject root) {
		if (!root.has("commands") || !root.get("commands").isJsonArray()) return;
		JsonArray commands = root.getAsJsonArray("commands");
		int executed = 0;
		for (var el : commands) {
			if (executed >= MAX_COMMANDS_PER_RESPONSE) {
				VanillaWhitelistMod.LOGGER.warn("[VWL] 单次响应指令超过 {} 条，其余已忽略", MAX_COMMANDS_PER_RESPONSE);
				break;
			}
			if (!el.isJsonObject()) continue;
			JsonObject command = el.getAsJsonObject();
			String id = command.has("id") && !command.get("id").isJsonNull()
					? command.get("id").getAsString() : null;
			if (id == null || id.isBlank()) {
				VanillaWhitelistMod.LOGGER.warn("[VWL] 收到缺少 id 的指令，已忽略");
				continue;
			}
			if (!markSeen(id)) continue;
			String type = command.has("type") && !command.get("type").isJsonNull()
					? command.get("type").getAsString() : "unknown";
			VanillaWhitelistMod.LOGGER.info("[VWL][audit] 执行远端指令 id={} type={}", id, type);
			try {
				handler.handleCommand(command.toString());
				executed++;
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 指令处理异常: {}", e.toString());
			}
		}
	}

	/** 先查内存，再落库；数据库不可用时退回内存去重。 */
	private boolean markSeen(String id) {
		synchronized (seenCommands) {
			if (seenCommands.containsKey(id)) return false;
		}
		Database d = db;
		if (d != null && d.isReady() && !d.markCommandSeen(id)) {
			synchronized (seenCommands) {
				seenCommands.put(id, Boolean.TRUE);
			}
			return false;
		}
		synchronized (seenCommands) {
			seenCommands.put(id, Boolean.TRUE);
		}
		return true;
	}

	/**
	 * 记录一次鉴权失败，并在配置允许时连续失败 3 次后临时降级到 v1。
	 * 自动降级只改内存配置，不改文件；重启后仍回到 v2。
	 */
	private void authFailure(String state, String detail, boolean nonceFailed) {
		signatureState = nonceFailed ? "OK" : state;
		nonceState = nonceFailed ? "FAIL" : "N/A";
		signatureFailures++;
		String key = signatureState + "/" + nonceState;
		if (!key.equals(loggedSignatureState)) {
			loggedSignatureState = key;
			VanillaWhitelistMod.LOGGER.error("[VWL] 网站响应鉴权失败（{} 字节，HTTP {}，验签 {} / nonce {}）：{}。指令已忽略。",
					lastResponseBytes, lastResponseStatus, signatureState, nonceState, detail);
		}
		if (config.fallbackToV1OnSignatureFailure && signatureFailures >= 3
				&& config.effectiveProtocolVersion() == 2) {
			config.protocolVersion = 1;
			signatureFailures = 0;
			VanillaWhitelistMod.LOGGER.error("============================================================");
			VanillaWhitelistMod.LOGGER.error(" 连续验签失败，已临时降级为 v1（下行指令无签名）。");
			VanillaWhitelistMod.LOGGER.error(" 请检查网站签名实现；修复后用 /vwl protocol 2 切回。");
			VanillaWhitelistMod.LOGGER.error(" 本次降级只改内存配置，重启后恢复 v2。");
			VanillaWhitelistMod.LOGGER.error("============================================================");
		}
	}

	/** 每分钟最多打一条响应指标，避免刷屏；/vwl status 可随时查看。 */
	private void maybeLogMetrics() {
		if (lastResponseStatus == 0) return;
		long now = System.currentTimeMillis();
		if (now - lastMetricsLogAt < 60_000L) return;
		lastMetricsLogAt = now;
		VanillaWhitelistMod.LOGGER.info("[VWL] 响应指标：{} 字节 | HTTP {} | 协议 v{} | 验签 {} | nonce {}",
				lastResponseBytes, lastResponseStatus, config.effectiveProtocolVersion(),
				signatureState, nonceState);
	}

	private boolean verifySignature(String body, String signature) {
		try {
			String hex = signature.trim();
			if (hex.regionMatches(true, 0, "sha256=", 0, 7)) hex = hex.substring(7);
			byte[] given = HexFormat.of().parseHex(hex);
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(config.secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			byte[] expected = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
			return MessageDigest.isEqual(expected, given);
		} catch (Exception e) {
			return false;
		}
	}

	private static boolean constantTimeEquals(String a, String b) {
		if (a == null || b == null) return false;
		return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
	}

	private String newNonce() {
		byte[] bytes = new byte[16];
		random.nextBytes(bytes);
		return HexFormat.of().formatHex(bytes);
	}
}
