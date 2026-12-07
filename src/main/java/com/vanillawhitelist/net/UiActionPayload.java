package com.vanillawhitelist.net;

import com.vanillawhitelist.VanillaWhitelistMod;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** 客户端 → 服务端：GUI 动作（hello / equip / unlock / deposit）。 */
public record UiActionPayload(String json) implements CustomPacketPayload {

    public static final Type<UiActionPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath(VanillaWhitelistMod.MOD_ID, "ui_action"));
    public static final StreamCodec<RegistryFriendlyByteBuf, UiActionPayload> CODEC =
            StreamCodec.composite(ByteBufCodecs.STRING_UTF8, UiActionPayload::json, UiActionPayload::new);

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
