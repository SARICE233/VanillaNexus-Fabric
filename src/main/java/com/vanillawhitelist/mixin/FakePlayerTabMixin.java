package com.vanillawhitelist.mixin;

import com.vanillawhitelist.FakePlayers;
import com.vanillawhitelist.VanillaWhitelistMod;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * Tab 列表修复：发给客户端的玩家列表包里剔除假人条目。
 *
 * 假人走正常注册流程，会进入 ADD_PLAYER 广播，导致 Tab 里的「玩家数」虚高。
 * 在所有发往客户端的公共出口（ServerCommonPacketListenerImpl#send）统一过滤：
 * 包内条目对应的玩家若还在 PlayerList 里且是假人，则从包中移除。
 * 移除类条目（玩家已下线、反查不到）原样放行，保证客户端能清掉旧条目。
 *
 * 注：同一包对象可能广播给多个玩家，这里直接改包内 entries——过滤是幂等的
 * （删过的再删结果一致），且所有真实客户端都应收到同样剔除后的列表，安全。
 */
@Mixin(ServerCommonPacketListenerImpl.class)
public class FakePlayerTabMixin {

	@Shadow
	@Final
	protected MinecraftServer server;

	@Inject(method = "send(Lnet/minecraft/network/protocol/Packet;)V", at = @At("HEAD"))
	private void vwl$stripFakeEntries(Packet<?> packet, CallbackInfo ci) {
		vwl$strip(packet);
	}

	@Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;)V", at = @At("HEAD"))
	private void vwl$stripFakeEntriesWithListener(Packet<?> packet, ChannelFutureListener listener, CallbackInfo ci) {
		vwl$strip(packet);
	}

	@Unique
	private void vwl$strip(Packet<?> packet) {
		if (!(packet instanceof ClientboundPlayerInfoUpdatePacket info)) return;
		var cfg = VanillaWhitelistMod.config();
		if (cfg == null || !cfg.fixFakePlayerTabList) return;
		PlayerList players = server.getPlayerList();
		List<ClientboundPlayerInfoUpdatePacket.Entry> entries =
				((ClientboundPlayerInfoUpdatePacketAccessor) info).vwl$entries();
		if (entries == null || entries.isEmpty()) return;
		boolean anyFake = false;
		for (ClientboundPlayerInfoUpdatePacket.Entry e : entries) {
			ServerPlayer p = players.getPlayer(e.profileId());
			if (p != null && FakePlayers.isFake(p)) { anyFake = true; break; }
		}
		if (!anyFake) return;
		List<ClientboundPlayerInfoUpdatePacket.Entry> filtered = new ArrayList<>(entries.size());
		for (ClientboundPlayerInfoUpdatePacket.Entry e : entries) {
			ServerPlayer p = players.getPlayer(e.profileId());
			if (p != null && FakePlayers.isFake(p)) continue;
			filtered.add(e);
		}
		((ClientboundPlayerInfoUpdatePacketAccessor) info).vwl$setEntries(filtered);
	}
}
