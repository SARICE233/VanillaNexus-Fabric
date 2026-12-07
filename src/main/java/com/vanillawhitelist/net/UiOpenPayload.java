package com.vanillawhitelist.net;

import com.vanillawhitelist.VanillaWhitelistMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** 服务端 → 客户端：打开/刷新富 GUI，载荷是 JSON 快照。 */
public record UiOpenPayload(String json) implements CustomPacketPayload {

    public static final Type<UiOpenPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath(VanillaWhitelistMod.MOD_ID, "ui_open"));
    public static final StreamCodec<RegistryFriendlyByteBuf, UiOpenPayload> CODEC =
            StreamCodec.composite(ByteBufCodecs.STRING_UTF8, UiOpenPayload::json, UiOpenPayload::new);

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
