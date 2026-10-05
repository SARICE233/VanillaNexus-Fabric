package com.vanillawhitelist.mixin;

import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/** 暴露玩家列表包的 entries 字段（private final）读写，供发送口过滤假人条目 */
@Mixin(ClientboundPlayerInfoUpdatePacket.class)
public interface ClientboundPlayerInfoUpdatePacketAccessor {

	@Accessor("entries")
	List<ClientboundPlayerInfoUpdatePacket.Entry> vwl$entries();

	@Accessor("entries")
	@Mutable
	void vwl$setEntries(List<ClientboundPlayerInfoUpdatePacket.Entry> entries);
}
