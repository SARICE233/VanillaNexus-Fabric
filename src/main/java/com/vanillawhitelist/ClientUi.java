package com.vanillawhitelist;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vanillawhitelist.net.UiActionPayload;
import com.vanillawhitelist.net.UiOpenPayload;
import com.vanillawhitelist.title.GuildService;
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

import java.util.List;
import java.util.Map;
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

    /** 尝试用客户端富 GUI 打开公会界面。 */
    public static boolean openGuild(ServerPlayer player) {
        if (!isCapable(player) || !ServerPlayNetworking.canSend(player, UiOpenPayload.TYPE)) {
            return false;
        }
        try {
            JsonObject root = new JsonObject();
            root.addProperty("kind", "guild");
            root.addProperty("player", player.getName().getString());
            GuildService.GuildMember member = GuildService.memberOfPlayer(player.getUUID());
            GuildService.Guild guild = GuildService.guildOfPlayer(player.getUUID());
            root.addProperty("has_guild", guild != null && member != null);
            if (guild == null || member == null) {
                ServerPlayNetworking.send(player, new UiOpenPayload(root.toString()));
                return true;
            }
            root.addProperty("name", guild.name());
            root.addProperty("tag", guild.tag());
            root.addProperty("level", guild.level());
            root.addProperty("experience", guild.experience());
            long expInLevel = Math.max(0L, guild.experience() - (long) (guild.level() - 1) * GuildService.LEVEL_EXP);
            long expForNext = guild.level() >= GuildService.MAX_LEVEL ? 0L : GuildService.LEVEL_EXP;
            root.addProperty("exp_in_level", expInLevel);
            root.addProperty("exp_for_next", expForNext);
            root.addProperty("level_max", GuildService.MAX_LEVEL);
            root.addProperty("level_progress", expForNext <= 0L ? 1.0 : expInLevel / (double) expForNext);
            root.addProperty("bank_rows", guild.bankRows());
            root.addProperty("leader", guild.leaderUuid());
            root.addProperty("rank", GuildService.rankLabel(member.rank()));
            root.addProperty("contribution", member.contribution());

            List<GuildService.GuildMember> memberList = new java.util.ArrayList<>(GuildService.membersOf(guild.id()));
            memberList.sort((a, b) -> Long.compare(b.contribution(), a.contribution()));
            JsonArray members = new JsonArray();
            var server = player.level().getServer();
            String leaderName = guild.leaderUuid();
            int onlineCount = 0;
            for (GuildService.GuildMember m : memberList) {
                JsonObject entry = new JsonObject();
                entry.addProperty("name", m.playerName());
                entry.addProperty("rank", GuildService.rankLabel(m.rank()));
                entry.addProperty("contribution", m.contribution());
                boolean online = false;
                try {
                    online = server != null && server.getPlayerList()
                            .getPlayer(UUID.fromString(m.playerUuid())) != null;
                } catch (RuntimeException ignored) {
                }
                if (online) onlineCount++;
                if (m.playerUuid().equalsIgnoreCase(guild.leaderUuid())
                        || GuildService.RANK_LEADER.equals(m.rank())) {
                    leaderName = m.playerName();
                }
                entry.addProperty("online", online);
                members.add(entry);
            }
            root.addProperty("leader_name", leaderName);
            root.addProperty("member_count", memberList.size());
            root.addProperty("online_count", onlineCount);
            root.add("members", members);

            JsonArray bank = new JsonArray();
            long bankUsed = 0L;
            var bankMap = GuildService.bankOf(guild.id());
            for (Map.Entry<String, Long> e : bankMap.entrySet()) {
                bankUsed += e.getValue();
                JsonObject entry = new JsonObject();
                entry.addProperty("item", e.getKey());
                entry.addProperty("amount", e.getValue());
                Identifier id = Identifier.tryParse(e.getKey());
                Item item = id == null ? null : BuiltInRegistries.ITEM.getValue(id);
                if (item != null && item != Items.AIR) {
                    entry.addProperty("name_key", item.getDescriptionId());
                }
                bank.add(entry);
            }
            root.addProperty("bank_used", bankUsed);
            root.addProperty("bank_capacity", (long) guild.bankRows() * 9 * 64);
            root.add("bank", bank);

            JsonArray buffs = new JsonArray();
            buffs.add(buff("速度 I", 2, guild.level()));
            buffs.add(buff("急迫 I", 3, guild.level()));
            buffs.add(buff("抗性 I", 5, guild.level()));
            root.add("buffs", buffs);

            GuildService.Task task = GuildService.taskOf(guild.id(), player.getUUID());
            JsonObject taskJson = new JsonObject();
            taskJson.addProperty("progress", task.progress());
            taskJson.addProperty("target", task.target());
            taskJson.addProperty("claimed", task.claimed());
            taskJson.addProperty("reward_xp", GuildService.TASK_REWARD_XP);
            taskJson.addProperty("reward_contribution", GuildService.TASK_REWARD_CONTRIBUTION);
            root.add("task", taskJson);
            ServerPlayNetworking.send(player, new UiOpenPayload(root.toString()));
            return true;
        } catch (RuntimeException e) {
            VanillaWhitelistMod.LOGGER.debug("[ui] 构建公会快照失败: {}", e.toString());
            return false;
        }
    }

    private static JsonObject buff(String name, int requiredLevel, int guildLevel) {
        JsonObject buff = new JsonObject();
        buff.addProperty("name", name);
        buff.addProperty("required_level", requiredLevel);
        buff.addProperty("active", guildLevel >= requiredLevel);
        return buff;
    }

    private static void handle(ServerPlayer player, String json) {
        if (player == null) return;
        String action;
        String titleId;
        int amount = 64;
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            action = root.has("action") ? root.get("action").getAsString() : "";
            titleId = root.has("id") && !root.get("id").isJsonNull() ? root.get("id").getAsString() : "";
            if (root.has("amount") && !root.get("amount").isJsonNull()) {
                amount = root.get("amount").getAsInt();
            }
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
        if ("guild_open".equals(action)) {
            openGuild(player);
            return;
        }
        if ("guild_claim".equals(action)) {
            String message = GuildService.claimTask(player);
            player.sendSystemMessage(Component.literal("[公会] " + message)
                    .withStyle(message.startsWith("任务完成") ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
            openGuild(player);
            return;
        }
        if ("guild_deposit".equals(action)) {
            String message = GuildService.depositHand(player);
            player.sendSystemMessage(Component.literal("[公会] " + message)
                    .withStyle(message.startsWith("已") ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
            openGuild(player);
            return;
        }
        if ("guild_withdraw".equals(action)) {
            String message = GuildService.withdrawItem(player, titleId, amount);
            player.sendSystemMessage(Component.literal("[公会] " + message)
                    .withStyle(message.startsWith("已") ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
            openGuild(player);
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
