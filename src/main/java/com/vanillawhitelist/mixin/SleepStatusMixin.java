package com.vanillawhitelist.mixin;

import com.vanillawhitelist.FakePlayers;
import com.vanillawhitelist.VanillaWhitelistMod;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.util.ArrayList;
import java.util.List;

/**
 * 睡觉比例修复：计算「跳过夜晚所需的睡觉人数」时排除假人。
 *
 * 原版按传入的玩家列表计数（睡着的人数 / 总人数 × 睡觉比例），Chunkloader 等
 * 假人永久不睡，却占着分母——挂机假人越多，真人越难跳过夜晚。
 * 这里在 SleepStatus 统计入口把假人从列表里滤掉，分子分母都只算真人。
 */
@Mixin(net.minecraft.server.players.SleepStatus.class)
public class SleepStatusMixin {

	@ModifyVariable(method = "update", at = @At("HEAD"), argsOnly = true)
	private List<ServerPlayer> vwl$excludeFakes(List<ServerPlayer> players) {
		var cfg = VanillaWhitelistMod.config();
		if (cfg == null || !cfg.fixFakePlayerSleep || players == null || players.isEmpty()) return players;
		boolean hasFake = false;
		for (ServerPlayer p : players) {
			if (FakePlayers.isFake(p)) { hasFake = true; break; }
		}
		if (!hasFake) return players;
		List<ServerPlayer> out = new ArrayList<>(players.size());
		for (ServerPlayer p : players) {
			if (!FakePlayers.isFake(p)) out.add(p);
		}
		return out;
	}

	@ModifyVariable(method = "areEnoughDeepSleeping", at = @At("HEAD"), argsOnly = true, ordinal = 0)
	private List<ServerPlayer> vwl$excludeFakesDeep(List<ServerPlayer> players) {
		return vwl$excludeFakes(players);
	}
}
