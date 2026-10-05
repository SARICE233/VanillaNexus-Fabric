package com.vanillawhitelist;

import net.minecraft.server.level.ServerPlayer;

/**
 * 识别并排除假人玩家（Chunkloader 假人、Carpet 假人等模组合成玩家）。
 *
 * 判据：真实网络玩家永远由 PlayerList 直接构造为 {@link ServerPlayer} 本类；
 * 各类假人模组（如 de.chunkloader.fakeplayer.ChunkloaderFakePlayer、
 * Carpet 的 EntityPlayerMPFake）都是继承 ServerPlayer 的子类，
 * 但会走正常的注册流程进入玩家列表。因此「非本类」即合成玩家。
 * 不依赖、不读取任何假人模组的内部 API。
 */
public final class FakePlayers {

	private FakePlayers() { }

	/** 是否为合成玩家（假人） */
	public static boolean isFake(ServerPlayer p) {
		return p.getClass() != ServerPlayer.class;
	}

	/** 配置开启排除且该玩家是假人时返回 true；命中即表示应从统计与事件中无视该玩家 */
	public static boolean excluded(VwlConfig config, ServerPlayer p) {
		return p.getClass() != ServerPlayer.class && (config == null || config.excludeFakePlayers);
	}
}
