package com.vanillawhitelist;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** 配置文件，落盘为 config/vanillawhitelist.json */
public class VwlConfig {
	/** 出厂默认密钥。仍在用它时拒绝启动上报（与 Paper 行为一致） */
	public static final String DEFAULT_SECRET = "change-me-to-a-random-string";

	/** 网站接收端地址，如 https://example.com/vwl/ingest（PHP 虚拟主机也可以） */
	public String url = "";

	/**
	 * 是否允许 http:// 明文接收端。
	 * 默认拒绝：下行指令会改变白名单，明文链路等于把服务器入口交给中间人。
	 * 只有在本机回环或完全可信的内网调试时才应打开。
	 */
	public boolean allowInsecureHttp = false;

	public String secret = "change-me-to-a-random-string";
	public boolean enabled = true;
	public String serverId = "main";

	/**
	 * 上报协议版本：2 = v2（nonce + 响应 HMAC，默认），1 = v1 旧版（无签名，仅灰度用）。
	 * 其它值按 2 处理。
	 */
	public int protocolVersion = 2;

	/**
	 * v2 连续验签失败时是否临时降级为 v1。
	 * 默认关闭；打开会在网站签名故障时牺牲下行安全性换取指令可用。
	 */
	public boolean fallbackToV1OnSignatureFailure = false;
	/** 是否把假人模组的合成玩家（Chunkloader 假人、Carpet 假人等 ServerPlayer 子类）排除出统计与事件 */
	public boolean excludeFakePlayers = true;
	/** 修复假人影响睡觉比例：跳夜人数计算排除假人（SleepStatus 注入，假人不睡却占分母） */
	public boolean fixFakePlayerSleep = true;

	/**
	 * HTTP 轮询间隔（秒）：把待发消息 POST 给网站，并取回待执行指令。
	 * 指令（如白名单增删）的往返延迟上界就是这个值。
	 */
	public int pollIntervalSeconds = 10;

	public int pushIntervalSeconds = 30;
	public int worldStatsIntervalSeconds = 300;
	public int playerStatsIntervalSeconds = 600;
	public boolean debug = false;

	// ── 性能告警 ──────────────────────────────────────────────
	/** 是否启用性能告警 */
	public boolean alertsEnabled = true;
	/** TPS 低于此值告警（0 = 关闭该项） */
	public double tpsWarning = 15.0;
	/** TPS 低于此值升级为 critical */
	public double tpsCritical = 10.0;
	/** 内存占用百分比高于此值告警 */
	public double memoryPercentWarning = 85.0;
	/** 内存占用百分比高于此值升级为 critical */
	public double memoryPercentCritical = 95.0;
	/** 同类告警的冷却秒数（严重级别升级不受此限制） */
	public int alertCooldownSeconds = 300;

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/** 密钥强度校验：非空、非默认值、且不短于 16 字符 */
	public boolean isSecretStrong() {
		return secret != null && !secret.isBlank()
				&& !secret.equals(DEFAULT_SECRET)
				&& secret.length() >= 16;
	}

	/** @return url 是否已配置且带主机名，且满足传输安全要求 */
	public boolean isUrlUsable() {
		if (url == null || url.isBlank()) return false;
		String s = url.trim();
		if (s.startsWith("https://")) return true;
		return allowInsecureHttp && s.startsWith("http://");
	}

	/** @return 实际生效的协议版本：只接受 1 或 2，其它值按 2 处理 */
	public int effectiveProtocolVersion() {
		return protocolVersion == 1 ? 1 : 2;
	}

	/** @return 是否为明文 http 接收端（用于启动时告警） */
	public boolean isInsecureHttp() {
		return url != null && url.trim().startsWith("http://");
	}

	/**
	 * 把配置写回 config/vanillawhitelist.json。
	 * 供运行时开关（/vwl on|off）使用，保证「指令切换」与「手改配置」是同一份真相。
	 * @return 是否写入成功
	 */
	public static boolean save(Path dir, VwlConfig cfg) {
		Path file = dir.resolve("vanillawhitelist.json");
		try {
			Files.createDirectories(dir);
			try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
				GSON.toJson(cfg, w);
			}
			return true;
		} catch (Exception e) {
			VanillaWhitelistMod.LOGGER.error("[VWL] 配置写入失败", e);
			return false;
		}
	}

	public static VwlConfig load(Path dir) {
		Path file = dir.resolve("vanillawhitelist.json");
		VwlConfig cfg = new VwlConfig();
		try {
			if (Files.exists(file)) {
				try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
					VwlConfig loaded = GSON.fromJson(r, VwlConfig.class);
					if (loaded != null) {
						cfg = loaded;
						if (cfg.protocolVersion != 1 && cfg.protocolVersion != 2) {
							VanillaWhitelistMod.LOGGER.warn(
									"[VWL] protocolVersion={} 非法（只接受 1 或 2），本次按 2 处理",
									cfg.protocolVersion);
							cfg.protocolVersion = 2;
						}
					}
				}
			} else {
				Files.createDirectories(dir);
				try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
					GSON.toJson(cfg, w);
				}
			}
		} catch (Exception e) {
			VanillaWhitelistMod.LOGGER.error("[VWL] 配置读写失败，使用默认值", e);
		}
		return cfg;
	}
}
