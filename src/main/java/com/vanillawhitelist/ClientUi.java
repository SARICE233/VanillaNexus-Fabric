package com.vanillawhitelist;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vanillawhitelist.net.UiActionPayload;
import com.vanillawhitelist.net.UiOpenPayload;
import com.vanillawhitelist.title.TitleActions;
import com.vanillawhitelist.title.TitleConfig;
import com.vanillawhitelist.title.TitleManager;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 服务端侧的双 GUI 协调器。
 *
 * <p>带模组的客户端在登录时发 hello，服务端记录能力标记；玩家执行 /playertitle gui 时
 * 优先发 JSON 快照打开客户端富界面。没有 hello（原版客户端）则回退到服务端容器 GUI。</p>
 */
public final class ClientUi {

    private static final Set<UUID> CAPABLE = ConcurrentHashMap.newKeySet();

    private ClientUi() {
    }

    /** 由主类在 onInitialize 调用一次。 */
    public static void register() {
        PayloadTypeRegistry.playS2C().register(UiOpenPayload.TYPE, UiOpenPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(UiActionPayload.TYPE, UiActionPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(UiActionPayload.TYPE, (payload, context) ->
                context.server().execute(() -> handle(context.player(), payload.json())));
        ServerPlayConnectionEvents.DISCONNECT.register((listener, server) ->
                CAPABLE.remove(listener.player.getUUID()));
    }

    public static boolean isCapable(ServerPlayer player) {
        return player != null && CAPABLE.contains(player.getUUID());
    }

    /**
     * 尝试用客户端富 GUI 打开称号界面。
     *
     * @return true 表示已发送；false 表示客户端不支持，调用方应回退到容器 GUI
     */
    public static boolean openTitles(ServerPlayer player) {
        if (!isCapable(player) || !ServerPlayNetworking.canSend(player, UiOpenPayload.TYPE)) {
            return false;
        }
        TitleManager manager = TitleManager.get();
        if (manager == null) return false;
        String json = buildTitles(player, manager);
        if (json == null) return false;
        try {
            ServerPlayNetworking.send(player, new UiOpenPayload(json));
            return true;
        } catch (Exception e) {
            VanillaWhitelistMod.LOGGER.debug("[ui] 发送富 GUI 失败: {}", e.toString());
            return false;
        }
    }

    private static String buildTitles(ServerPlayer player, TitleManager manager) {
        try {
            UUID id = player.getUUID();
            JsonObject root = new JsonObject();
            root.addProperty("kind", "titles");
            root.addProperty("player", player.getName().getString());
            root.addProperty("selected", manager.getSelected(id).orElse(""));
            root.addProperty("achievements", Math.max(0L, PlayerTotals.advancementCount(id)));
            JsonArray titles = new JsonArray();
            for (TitleConfig.Entry entry : manager.config().titles()) {
                if (entry == null) continue;
                JsonObject title = new JsonObject();
                title.addProperty("id", entry.id());
                title.addProperty("name", entry.displayName());
                title.addProperty("source", entry.source());
                title.addProperty("owned", manager.isOwned(id, entry.id()));
                title.addProperty("enabled", entry.enabled());
                title.addProperty("glitch", entry.glitch());
                var requirement = entry.requirement();
                title.addProperty("requirement_item", requirement.itemId());
                title.addProperty("requirement_count", requirement.count());
                Identifier itemId = Identifier.tryParse(requirement.itemId());
                Item item = itemId == null ? null : BuiltInRegistries.ITEM.getValue(itemId);
                if (item != null && item != Items.AIR) {
                    title.addProperty("requirement_key", item.getDescriptionId());
                }
                title.addProperty("contributed",
                        manager.contribution(id, requirement.itemId()));
                int[] palette = entry.palette();
                title.addProperty("color", String.format("#%06X", palette[0] & 0xFFFFFF));
                titles.add(title);
            }
            root.add("titles", titles);
            return root.toString();
        } catch (RuntimeException e) {
            VanillaWhitelistMod.LOGGER.debug("[ui] 构建称号快照失败: {}", e.toString());
            return null;
        }
    }

    private static void handle(ServerPlayer player, String json) {
        if (player == null) return;
        String action;
        String titleId;
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            action = root.has("action") ? root.get("action").getAsString() : "";
            titleId = root.has("id") && !root.get("id").isJsonNull() ? root.get("id").getAsString() : "";
        } catch (RuntimeException e) {
            return;
        }
        if ("hello".equals(action)) {
            CAPABLE.add(player.getUUID());
            VanillaWhitelistMod.LOGGER.info("[ui] 客户端富 GUI 已连接: {}", player.getName().getString());
            return;
        }
        if ("open".equals(action)) {
            openTitles(player);
            return;
        }
        String message = switch (action) {
            case "equip" -> TitleActions.equip(player, titleId);
            case "unlock" -> TitleActions.unlockOrEquip(player, titleId);
            case "deposit" -> TitleActions.deposit(player, titleId);
            default -> "未知动作: " + action;
        };
        if (message != null && !message.isBlank()) {
            player.sendSystemMessage(Component.literal("[称号] " + message)
                    .withStyle(message.startsWith("已") ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
        }
        openTitles(player);
    }
}
