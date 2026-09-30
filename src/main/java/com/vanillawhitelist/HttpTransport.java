package com.vanillawhitelist;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * HTTP 短请求传输（本版唯一的传输层，无长连接）。
 *
 * 每隔 pollIntervalSeconds 向网站 POST 一批待发消息（统计 / 事件 / 指令结果），
 * 网站在 HTTP 响应体里捎回待执行指令（如白名单增删），指令结果随下一次 POST 回传。
 *
 * 相比 WebSocket 长连接：没有保活、闪断、半开检测、重连退避这一整类连接生命周期问题；
 * 网站端只需要一个能处理 POST 的后端（纯 PHP 虚拟主机也可以）。
 *
 * 可靠性语义：POST 拿到 2xx 才算投递成功，失败的消息写入 SQLite 离线队列，
 * 下个周期优先补发；进程重启后队列仍在。
 */
public class HttpTransport implements Transport {

	/** 内存待发队列上限，超出丢弃最旧的（落库队列另有 1000 条上限） */
	private static final int MAX_LIVE = 2000;
	/** 失败日志的节流间隔：同一种失败每 5 分钟最多刷屏一次 */
	private static final long FAIL_LOG_INTERVAL_MS = 5 * 60_000L;

	private final VwlConfig config;
	private final MessageHandler handler;
	private volatile Database db;

	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(10))
			.build();
	private final ScheduledExecutorService scheduler;
	/** 待发消息（已盖协议版本号）。只在 HTTP 线程 cycle() 里被取放 */
	private final ArrayDeque<String> outbox = new ArrayDeque<>();

	private volatile boolean running = false;
	private volatile long lastSuccessAt = 0L;
	private volatile long lastFailLogAt = 0L;
	private volatile String lastFailReason = null;

	public HttpTransport(VwlConfig config, MessageHandler handler) {
		this.config = config;
		this.handler = handler;
		this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "VWL-HTTP");
			t.setDaemon(true);
			return t;
		});
	}

	public void setDatabase(Database database) { this.db = database; }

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
			while (outbox.size() > MAX_LIVE) outbox.pollFirst();
		}
	}

	/** 是否「网站可达」：最近一次 POST 成功距今不超过 3 个轮询周期（至少 60 秒） */
	@Override
	public boolean isConnected() {
		if (!running) return false;
		long windowMs = Math.max(60, 3 * Math.max(3, config.pollIntervalSeconds)) * 1000L;
		return lastSuccessAt > 0L && System.currentTimeMillis() - lastSuccessAt < windowMs;
	}

	@Override
	public void stop() {
		running = false;
		scheduler.shutdownNow();
	}

	/** 上次 POST 的状态描述，供 /vwl status 显示 */
	public String describeState() {
		if (isConnected()) return "正常（" + config.url + "）";
		if (lastFailReason != null) return "失败：" + lastFailReason;
		return "尚未完成第一次上报（" + config.url + "）";
	}

	// ── 内部 ──────────────────────────────────────────────

	private void cycle() {
		List<String> batch = drain();
		try {
			JsonObject body = new JsonObject();
			body.addProperty("type", "ingest");
			body.addProperty("secret", config.secret);
			body.addProperty("server_id", config.serverId);
			body.addProperty("protocol_version", VanillaWhitelistMod.PROTOCOL_VERSION);
			body.addProperty("impl", VanillaWhitelistMod.IMPL);
			body.addProperty("impl_version", VanillaWhitelistMod.implVersion());
			body.addProperty("sent_at", System.currentTimeMillis());
			JsonArray arr = new JsonArray();
			for (String m : batch) arr.add(JsonParser.parseString(m));
			body.add("messages", arr);

			HttpRequest req = HttpRequest.newBuilder(URI.create(config.url.trim()))
					.timeout(Duration.ofSeconds(15))
					.header("Content-Type", "application/json; charset=utf-8")
					.header("User-Agent", "VanillaWhitelist/" + VanillaWhitelistMod.implVersion())
					.POST(HttpRequest.BodyPublishers.ofString(body.toString(), java.nio.charset.StandardCharsets.UTF_8))
					.build();
			HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());

			if (resp.statusCode() / 100 == 2) {
				lastSuccessAt = System.currentTimeMillis();
				if (lastFailReason != null) {
					VanillaWhitelistMod.LOGGER.info("[VWL] 网站恢复可达，继续上报");
					lastFailReason = null;
				}
				handleCommands(resp.body());
				return;
			}
			String reason = "HTTP " + resp.statusCode();
			if (resp.statusCode() == 401 || resp.statusCode() == 403) {
				reason += "（网站拒绝，检查两侧 secret 是否一致）";
			}
			fail(batch, reason);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (Exception e) {
			fail(batch, e.toString());
		}
	}

	/** 投递失败：消息写回 SQLite 队列等下个周期补发，并节流地记一条日志 */
	private void fail(List<String> batch, String reason) {
		Database d = db;
		if (d != null && d.isReady()) {
			for (String m : batch) d.enqueueMessage(m);
		}
		lastFailReason = reason;
		long now = System.currentTimeMillis();
		if (now - lastFailLogAt >= FAIL_LOG_INTERVAL_MS) {
			lastFailLogAt = now;
			VanillaWhitelistMod.LOGGER.warn("[VWL] 上报失败（{}），已缓冲 {} 条待重试: {}", reason, batch.size(), config.url);
		}
	}

	/** 取出待发批次：离线队列（较旧）在前，内存队列在后 */
	private List<String> drain() {
		List<String> out = new ArrayList<>();
		Database d = db;
		if (d != null && d.isReady()) out.addAll(d.dequeueAll());
		synchronized (outbox) {
			while (!outbox.isEmpty()) out.add(outbox.pollFirst());
		}
		return out;
	}

	/** 响应体形如 {"commands":[{...指令对象...}]}，逐条交给共用消息处理层 */
	private void handleCommands(String responseBody) {
		if (responseBody == null || responseBody.isBlank()) return;
		JsonObject resp;
		try {
			resp = JsonParser.parseString(responseBody).getAsJsonObject();
		} catch (Exception e) {
			return;
		}
		if (!resp.has("commands") || !resp.get("commands").isJsonArray()) return;
		for (var el : resp.getAsJsonArray("commands")) {
			if (!el.isJsonObject()) continue;
			try {
				handler.handleCommand(el.getAsJsonObject().toString());
			} catch (Exception e) {
				VanillaWhitelistMod.LOGGER.debug("[VWL] 指令处理异常: {}", e.toString());
			}
		}
	}
}
