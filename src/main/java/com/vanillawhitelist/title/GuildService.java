package com.vanillawhitelist.title;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.vanillawhitelist.VanillaWhitelistMod;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 组织/公会子系统：模型、SQLite 持久化、命令族、组织前缀与等级/银行/buff。
 *
 * <p>表：{@code guilds}、{@code guild_members}、{@code guild_bank}、{@code guild_invites}。
 * 组织名前缀通过 {@link TitleHooks#setOrgTagResolver} 提供给 Tab 显示层；
 * 公会 buff 通过 {@link TitleHooks#addBuffApplier} 与称号 buff 并存。</p>
 */
public final class GuildService {

    private static final Logger LOGGER = LoggerFactory.getLogger("vanillawhitelist");
    private static final String FILE_NAME = "guilds.db";
    public static final String RANK_LEADER = "LEADER";
    public static final String RANK_OFFICER = "OFFICER";
    public static final String RANK_MEMBER = "MEMBER";

    private static Store store;
    private static final Map<UUID, GuildMember> MEMBER_CACHE = new ConcurrentHashMap<>();
    private static final Map<Long, Guild> GUILD_CACHE = new ConcurrentHashMap<>();
    private static boolean eventsInstalled;

    /** 公会：id / 名称 / 标签 / 描述 / 会长 / 等级 / 经验 / 银行行数 / 创建时间。 */
    public record Guild(long id, String name, String tag, String description, String leaderUuid,
                        int level, long experience, int bankRows, long createdAt) {
    }

    /** 成员：公会 / 玩家 / 名称 / 职位 / 贡献 / 加入时间。 */
    public record GuildMember(long guildId, String playerUuid, String playerName, String rank,
                              long contribution, long joinedAt) {
    }

    public static final int TASK_TARGET = 64;
    public static final int TASK_REWARD_XP = 500;
    public static final int TASK_REWARD_CONTRIBUTION = 50;
    public static final long LEVEL_EXP = 5000L;
    public static final int MAX_LEVEL = 10;

    /** 等级公式（与数据库内 level 字段一致）。 */
    public static int levelFor(long experience) {
        return (int) Math.min((long) MAX_LEVEL, 1L + Math.max(0L, experience) / LEVEL_EXP);
    }

    /** 每日公会捐献任务。 */
    public record Task(int progress, int target, boolean claimed, String day) {
    }

    private GuildService() {
    }

    /** 由主类在服务器启动时调用；重复调用安全。 */
    public static void install() {
        closeStore();
        store = new Store(FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME));
        if (!store.open()) {
            LOGGER.warn("[guild] 公会存储打开失败，公会功能本次运行不可用");
        }
        TitleHooks.setOrgTagResolver(GuildService::orgTag);
        TitleHooks.addBuffApplier(GuildService::applyGuildBuffs);
        TitleHooks.registerSubcommand("guild", "组织/公会：创建、解散、邀请、踢出、晋升、捐献、聊天", false,
                GuildService::buildTree);
        if (!eventsInstalled) {
            eventsInstalled = true;
            ServerPlayConnectionEvents.JOIN.register((listener, sender, server) -> refreshMember(listener.player.getUUID()));
            ServerPlayConnectionEvents.DISCONNECT.register((listener, server) -> MEMBER_CACHE.remove(listener.player.getUUID()));
            ServerLifecycleEvents.SERVER_STOPPING.register(server -> closeStore());
        }
    }

    private static void closeStore() {
        Store current = store;
        store = null;
        if (current != null) current.close();
        MEMBER_CACHE.clear();
        GUILD_CACHE.clear();
    }

    // ---------------------------------------------------------------- 组织前缀 / buff

    private static String orgTag(UUID uuid) {
        GuildMember member = memberOf(uuid);
        if (member == null) return null;
        Guild guild = guildOf(member.guildId());
        if (guild == null) return null;
        String tag = guild.tag() == null || guild.tag().isBlank() ? guild.name() : guild.tag();
        int max = TitleConfig.MAX_ORG_MAX_LENGTH;
        TitleManager manager = TitleManager.get();
        if (manager != null) {
            max = manager.config().orgMaxLength();
        }
        if (tag.length() > max) tag = tag.substring(0, max);
        return tag;
    }

    private static void applyGuildBuffs(ServerPlayer player) {
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return;
        Guild guild = guildOf(member.guildId());
        if (guild == null) return;
        int level = guild.level();
        if (level >= 2) player.addEffect(new MobEffectInstance(MobEffects.SPEED, 600, 0, false, false, true));
        if (level >= 3) player.addEffect(new MobEffectInstance(MobEffects.HASTE, 600, 0, false, false, true));
        if (level >= 5) player.addEffect(new MobEffectInstance(MobEffects.RESISTANCE, 600, 0, false, false, true));
    }

    private static GuildMember memberOf(UUID uuid) {
        if (uuid == null) return null;
        GuildMember cached = MEMBER_CACHE.get(uuid);
        if (cached != null) return cached;
        Store s = store;
        if (s == null || !s.ready()) return null;
        GuildMember loaded = s.member(uuid.toString());
        if (loaded != null) MEMBER_CACHE.put(uuid, loaded);
        return loaded;
    }

    private static Guild guildOf(long id) {
        Guild cached = GUILD_CACHE.get(id);
        if (cached != null) return cached;
        Store s = store;
        if (s == null || !s.ready()) return null;
        Guild loaded = s.guild(id);
        if (loaded != null) GUILD_CACHE.put(id, loaded);
        return loaded;
    }

    private static void refreshMember(UUID uuid) {
        MEMBER_CACHE.remove(uuid);
        memberOf(uuid);
        GuildMember member = MEMBER_CACHE.get(uuid);
        if (member != null) guildOf(member.guildId());
    }

    // ---------------------------------------------------------------- 只读快照（GUI 用）

    public static GuildMember memberOfPlayer(UUID uuid) {
        return memberOf(uuid);
    }

    public static Guild guildOfPlayer(UUID uuid) {
        GuildMember member = memberOf(uuid);
        return member == null ? null : guildOf(member.guildId());
    }

    public static List<GuildMember> membersOf(long guildId) {
        Store s = store;
        return s == null ? List.of() : s.members(guildId);
    }

    public static Map<String, Long> bankOf(long guildId) {
        Store s = store;
        return s == null ? Map.of() : s.bank(guildId);
    }

    public static Task taskOf(long guildId, UUID uuid) {
        Store s = store;
        if (s == null || uuid == null) return new Task(0, TASK_TARGET, false, today());
        return s.task(guildId, uuid.toString(), today());
    }

    public static String rankLabel(String rank) {
        return switch (rank == null ? "" : rank) {
            case RANK_LEADER -> "会长";
            case RANK_OFFICER -> "副会长";
            case RANK_MEMBER -> "成员";
            default -> rank;
        };
    }

    private static Component itemComponent(String itemId) {
        Identifier id = Identifier.tryParse(itemId == null ? "" : itemId);
        Item item = id == null ? null : BuiltInRegistries.ITEM.getValue(id);
        if (item == null || item == Items.AIR) return Component.literal(itemId == null ? "?" : itemId);
        return Component.translatable(item.getDescriptionId());
    }

    private static String today() {
        return LocalDate.now().toString();
    }

    /** 领取每日任务奖励；返回给玩家看的结果。 */
    public static String claimTask(ServerPlayer player) {
        if (player == null) return "玩家无效";
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return "你还没有加入公会";
        Guild guild = guildOf(member.guildId());
        Store s = store;
        if (guild == null || s == null) return "公会存储不可用";
        Task task = s.task(guild.id(), member.playerUuid(), today());
        if (task.claimed()) return "今日任务奖励已领取";
        if (task.progress() < task.target()) {
            return "今日捐献进度 " + task.progress() + " / " + task.target();
        }
        if (!s.markTaskClaimed(guild.id(), member.playerUuid(), today(), task.target())) {
            return "领取失败，请稍后再试";
        }
        Guild updated = s.addExperienceAndContribution(guild.id(), member.playerUuid(),
                TASK_REWARD_XP, TASK_REWARD_CONTRIBUTION);
        if (updated != null) {
            GUILD_CACHE.put(guild.id(), updated);
            if (updated.level() > guild.level()) {
                broadcast(guild.id(), Component.literal("[公会] 公会升级到 " + updated.level()
                        + " 级，解锁新的公会 buff！").withStyle(ChatFormatting.LIGHT_PURPLE));
            }
        }
        return "任务完成：+" + TASK_REWARD_XP + " 公会经验，+" + TASK_REWARD_CONTRIBUTION + " 贡献";
    }

    /** GUI 动作：把主手物品存入公会银行。 */
    public static String depositHand(ServerPlayer player) {
        if (player == null) return "玩家无效";
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return "你还没有加入公会";
        Guild guild = guildOf(member.guildId());
        Store s = store;
        if (guild == null || s == null) return "公会存储不可用";
        ItemStack hand = player.getMainHandItem();
        if (hand.isEmpty()) return "请把要存入的物品拿在主手";
        int count = hand.getCount();
        if (s.bankTotal(guild.id()) + count > guild.bankRows() * 9 * 64) {
            return "公会银行容量不足";
        }
        s.addBank(guild.id(), BuiltInRegistries.ITEM.getKey(hand.getItem()).toString(), count);
        hand.setCount(0);
        return "已存入 " + count + " 个物品";
    }

    /** GUI 动作：从公会银行取出一组物品（默认 64 个）。 */
    public static String withdrawItem(ServerPlayer player, String itemId, int amount) {
        if (player == null) return "玩家无效";
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return "你还没有加入公会";
        if (RANK_MEMBER.equals(member.rank())) return "只有会长/副会长可以取出银行物品";
        Store s = store;
        if (s == null) return "公会存储不可用";
        Identifier id = Identifier.tryParse(itemId == null ? "" : itemId);
        Item item = id == null ? null : BuiltInRegistries.ITEM.getValue(id);
        if (item == null || item == Items.AIR) return "未知物品";
        int take = Math.max(1, Math.min(amount, 64 * 9));
        if (!s.takeBank(member.guildId(), itemId, take)) return "银行里没有足够的物品";
        int remaining = take;
        while (remaining > 0) {
            int n = Math.min(64, remaining);
            ItemStack stack = new ItemStack(item, n);
            if (!player.getInventory().add(stack)) {
                player.drop(stack, false);
            }
            remaining -= n;
        }
        return "已取出 " + take + " 个物品";
    }

    // ---------------------------------------------------------------- 命令树

    private static LiteralArgumentBuilder<CommandSourceStack> buildTree(String name) {
        return Commands.literal(name)
                .executes(GuildService::help)
                .then(Commands.literal("create")
                        .then(Commands.argument("name", StringArgumentType.word())
                                .then(Commands.argument("tag", StringArgumentType.word())
                                        .executes(GuildService::create))))
                .then(Commands.literal("disband").executes(GuildService::disband))
                .then(Commands.literal("invite")
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(GuildService::invite)))
                .then(Commands.literal("join")
                        .then(Commands.argument("guild", StringArgumentType.word())
                                .executes(GuildService::join)))
                .then(Commands.literal("leave").executes(GuildService::leave))
                .then(Commands.literal("kick")
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(GuildService::kick)))
                .then(Commands.literal("promote")
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(GuildService::promote)))
                .then(Commands.literal("demote")
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(GuildService::demote)))
                .then(Commands.literal("transfer")
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(GuildService::transfer)))
                .then(Commands.literal("info").executes(GuildService::info))
                .then(Commands.literal("top").executes(GuildService::top))
                .then(Commands.literal("gui").executes(GuildService::gui))
                .then(Commands.literal("task")
                        .executes(GuildService::taskInfo)
                        .then(Commands.literal("claim").executes(GuildService::taskClaim)))
                .then(Commands.literal("contribute").executes(GuildService::contribute))
                .then(Commands.literal("chat")
                        .then(Commands.argument("message", StringArgumentType.greedyString())
                                .executes(GuildService::chat)))
                .then(Commands.literal("bank")
                        .then(Commands.literal("deposit").executes(GuildService::deposit))
                        .then(Commands.literal("withdraw")
                                .then(Commands.argument("item", StringArgumentType.word())
                                        .then(Commands.argument("amount", IntegerArgumentType.integer(1))
                                                .executes(GuildService::withdraw))))
                        .then(Commands.literal("list").executes(GuildService::bankList)))
                .then(Commands.literal("buff").executes(GuildService::buffInfo));
    }

    private static int help(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().sendSuccess(() -> Component.literal(
                "[公会] /playertitle guild <create|disband|invite|join|leave|kick|promote|demote|transfer|info|top|contribute|chat|bank|buff>"), false);
        ctx.getSource().sendSuccess(() -> Component.literal(
                "[公会] 创建、解散、邀请、踢出、晋升、捐献、聊天；等级提升解锁公会 buff"), false);
        return 1;
    }

    private static int create(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        Store s = readyStore(ctx);
        if (s == null) return 0;
        if (s.member(player.getUUID().toString()) != null) return fail(ctx, "你已经在一个公会里");
        String name = StringArgumentType.getString(ctx, "name").trim();
        String tag = StringArgumentType.getString(ctx, "tag").trim();
        if (!validName(name)) return fail(ctx, "公会名需为 2-16 个汉字/字母/数字/下划线");
        if (!validTag(tag)) return fail(ctx, "公会标签需为 2-8 个汉字/字母/数字/下划线");
        if (s.guildByName(name) != null) return fail(ctx, "公会名已存在");
        if (s.guildByTag(tag) != null) return fail(ctx, "公会标签已存在");
        long now = System.currentTimeMillis();
        long id = s.createGuild(name, tag, "", player.getStringUUID(), now);
        if (id <= 0L) return fail(ctx, "创建失败");
        s.putMember(new GuildMember(id, player.getStringUUID(), player.getName().getString(), RANK_LEADER, 0L, now));
        Guild guild = s.guild(id);
        if (guild != null) GUILD_CACHE.put(id, guild);
        refreshMember(player.getUUID());
        ok(ctx, "公会创建成功: [" + tag + "] " + name);
        return 1;
    }

    private static int disband(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return fail(ctx, "你还没有加入公会");
        Guild guild = guildOf(member.guildId());
        if (guild == null) return fail(ctx, "公会不存在");
        if (!RANK_LEADER.equals(member.rank())) return fail(ctx, "只有会长可以解散公会");
        Store s = store;
        if (s == null) return fail(ctx, "公会存储不可用");
        List<GuildMember> members = s.members(guild.id());
        // 先广播再清缓存：broadcast 依赖 MEMBER_CACHE 找在线成员
        broadcast(guild.id(), Component.literal("[公会] " + guild.name() + " 已被会长解散").withStyle(ChatFormatting.RED));
        s.deleteGuild(guild.id());
        GUILD_CACHE.remove(guild.id());
        for (GuildMember m : members) {
            UUID id = parseUuid(m.playerUuid());
            if (id != null) MEMBER_CACHE.remove(id);
        }
        return 1;
    }

    private static int invite(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return fail(ctx, "你还没有加入公会");
        if (!RANK_LEADER.equals(member.rank()) && !RANK_OFFICER.equals(member.rank())) {
            return fail(ctx, "只有会长/副会长可以邀请");
        }
        ServerPlayer target = ctx.getSource().getServer().getPlayerList()
                .getPlayerByName(StringArgumentType.getString(ctx, "player"));
        if (target == null) return fail(ctx, "目标玩家必须在线");
        Store s = store;
        if (s == null) return fail(ctx, "公会存储不可用");
        if (s.member(target.getUUID().toString()) != null) return fail(ctx, "对方已经在公会里");
        s.invite(member.guildId(), target.getUUID().toString());
        Guild guild = guildOf(member.guildId());
        target.sendSystemMessage(Component.literal("[公会] " + player.getName().getString()
                + " 邀请你加入 " + (guild == null ? "公会" : guild.name())
                + "，使用 /playertitle guild join " + (guild == null ? "" : guild.name())).withStyle(ChatFormatting.AQUA));
        ok(ctx, "已邀请 " + target.getName().getString());
        return 1;
    }

    private static int join(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        Store s = readyStore(ctx);
        if (s == null) return 0;
        if (s.member(player.getUUID().toString()) != null) return fail(ctx, "你已经在一个公会里");
        Guild guild = s.guildByName(StringArgumentType.getString(ctx, "guild"));
        if (guild == null) return fail(ctx, "公会不存在");
        if (!s.hasInvite(guild.id(), player.getUUID().toString())) return fail(ctx, "你没有该公会的邀请");
        long now = System.currentTimeMillis();
        s.putMember(new GuildMember(guild.id(), player.getUUID().toString(), player.getName().getString(),
                RANK_MEMBER, 0L, now));
        s.clearInvite(player.getUUID().toString());
        refreshMember(player.getUUID());
        broadcast(guild.id(), Component.literal("[公会] " + player.getName().getString() + " 加入了公会")
                .withStyle(ChatFormatting.GREEN));
        return 1;
    }

    private static int leave(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return fail(ctx, "你还没有加入公会");
        if (RANK_LEADER.equals(member.rank())) return fail(ctx, "会长请先转让或解散公会");
        Store s = store;
        if (s == null) return fail(ctx, "公会存储不可用");
        s.removeMember(player.getUUID().toString());
        MEMBER_CACHE.remove(player.getUUID());
        broadcast(member.guildId(), Component.literal("[公会] " + player.getName().getString() + " 退出了公会")
                .withStyle(ChatFormatting.YELLOW));
        return 1;
    }

    private static int kick(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember actor = memberOf(player.getUUID());
        if (actor == null) return fail(ctx, "你还没有加入公会");
        if (!RANK_LEADER.equals(actor.rank()) && !RANK_OFFICER.equals(actor.rank())) return fail(ctx, "权限不足");
        ServerPlayer target = ctx.getSource().getServer().getPlayerList()
                .getPlayerByName(StringArgumentType.getString(ctx, "player"));
        if (target == null) return fail(ctx, "目标玩家必须在线");
        GuildMember victim = memberOf(target.getUUID());
        if (victim == null || victim.guildId() != actor.guildId()) return fail(ctx, "对方不在你的公会");
        if (RANK_LEADER.equals(victim.rank())) return fail(ctx, "不能踢出会长");
        if (RANK_OFFICER.equals(actor.rank()) && RANK_OFFICER.equals(victim.rank())) return fail(ctx, "副会长不能踢出副会长");
        Store s = store;
        if (s == null) return fail(ctx, "公会存储不可用");
        s.removeMember(target.getUUID().toString());
        MEMBER_CACHE.remove(target.getUUID());
        target.sendSystemMessage(Component.literal("[公会] 你已被移出公会").withStyle(ChatFormatting.RED));
        broadcast(actor.guildId(), Component.literal("[公会] " + target.getName().getString() + " 被踢出公会")
                .withStyle(ChatFormatting.YELLOW));
        return 1;
    }

    private static int promote(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember actor = memberOf(player.getUUID());
        if (actor == null) return fail(ctx, "你还没有加入公会");
        if (!RANK_LEADER.equals(actor.rank())) return fail(ctx, "只有会长可以晋升成员");
        GuildMember target = targetMember(ctx, actor.guildId());
        if (target == null) return fail(ctx, "目标玩家不在你的公会");
        if (!RANK_MEMBER.equals(target.rank())) return fail(ctx, "该成员已经是副会长");
        Store s = store;
        if (s == null) return fail(ctx, "公会存储不可用");
        s.setRank(target.playerUuid(), RANK_OFFICER);
        updateMemberCache(target, RANK_OFFICER);
        ok(ctx, "已晋升 " + target.playerName() + " 为副会长");
        return 1;
    }

    private static int demote(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember actor = memberOf(player.getUUID());
        if (actor == null) return fail(ctx, "你还没有加入公会");
        if (!RANK_LEADER.equals(actor.rank())) return fail(ctx, "只有会长可以降级副会长");
        GuildMember target = targetMember(ctx, actor.guildId());
        if (target == null) return fail(ctx, "目标玩家不在你的公会");
        if (!RANK_OFFICER.equals(target.rank())) return fail(ctx, "该成员不是副会长");
        Store s = store;
        if (s == null) return fail(ctx, "公会存储不可用");
        s.setRank(target.playerUuid(), RANK_MEMBER);
        updateMemberCache(target, RANK_MEMBER);
        ok(ctx, "已将 " + target.playerName() + " 降为成员");
        return 1;
    }

    private static int transfer(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember actor = memberOf(player.getUUID());
        if (actor == null) return fail(ctx, "你还没有加入公会");
        if (!RANK_LEADER.equals(actor.rank())) return fail(ctx, "只有会长可以转让");
        GuildMember target = targetMember(ctx, actor.guildId());
        if (target == null) return fail(ctx, "目标玩家不在你的公会");
        Store s = store;
        if (s == null) return fail(ctx, "公会存储不可用");
        s.setRank(target.playerUuid(), RANK_LEADER);
        s.setRank(actor.playerUuid(), RANK_OFFICER);
        updateMemberCache(target, RANK_LEADER);
        updateMemberCache(actor, RANK_OFFICER);
        ok(ctx, "已将会长转让给 " + target.playerName());
        return 1;
    }

    private static int info(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return fail(ctx, "你还没有加入公会");
        Guild guild = guildOf(member.guildId());
        if (guild == null) return fail(ctx, "公会不存在");
        Store s = store;
        List<GuildMember> members = s == null ? List.of() : s.members(guild.id());
        ctx.getSource().sendSuccess(() -> Component.literal(
                "[公会] " + guild.name() + " [" + guild.tag() + "] 等级 " + guild.level()
                        + " | 经验 " + guild.experience() + " | 成员 " + members.size()
                        + " | 银行 " + guild.bankRows() + " 行").withStyle(ChatFormatting.GOLD), false);
        ctx.getSource().sendSuccess(() -> Component.literal(
                "[公会] 会长 UUID: " + guild.leaderUuid() + " | 你的职位: " + rankLabel(member.rank())
                        + " | 贡献: " + member.contribution()), false);
        return 1;
    }

    private static int top(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return fail(ctx, "你还没有加入公会");
        Store s = store;
        if (s == null) return fail(ctx, "公会存储不可用");
        List<GuildMember> members = s.members(member.guildId());
        members.sort((a, b) -> Long.compare(b.contribution(), a.contribution()));
        Guild guild = guildOf(member.guildId());
        ctx.getSource().sendSuccess(() -> Component.literal(
                "[公会] " + (guild == null ? "本公会" : guild.name()) + " 贡献榜（共 " + members.size() + " 人）")
                .withStyle(ChatFormatting.GOLD), false);
        int shown = Math.min(10, members.size());
        for (int i = 0; i < shown; i++) {
            GuildMember m = members.get(i);
            final int rank = i + 1;
            ctx.getSource().sendSuccess(() -> Component.literal(
                    "[公会] " + rank + ". " + m.playerName() + " [" + rankLabel(m.rank()) + "] — " + m.contribution()), false);
        }
        return 1;
    }

    private static int gui(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        if (com.vanillawhitelist.ClientUi.openGuild(player)) return 1;
        if (GuildGui.open(player)) return 1;
        return fail(ctx, "公会 GUI 不可用");
    }

    private static int taskInfo(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return fail(ctx, "你还没有加入公会");
        Task task = taskOf(member.guildId(), player.getUUID());
        ctx.getSource().sendSuccess(() -> Component.literal(
                "[公会] 今日捐献任务: " + task.progress() + " / " + task.target()
                        + (task.claimed() ? "（已领取）" : (task.progress() >= task.target() ? "（可领取）" : "")))
                .withStyle(ChatFormatting.GOLD), false);
        return 1;
    }

    private static int taskClaim(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        String result = claimTask(player);
        if (result.startsWith("任务完成")) {
            ctx.getSource().sendSuccess(() -> Component.literal("[公会] " + result).withStyle(ChatFormatting.GREEN), false);
            return 1;
        }
        ctx.getSource().sendFailure(Component.literal("[公会] " + result));
        return 0;
    }

    private static int contribute(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return fail(ctx, "你还没有加入公会");
        ItemStack hand = player.getMainHandItem();
        if (hand.isEmpty()) return fail(ctx, "请把要捐献的物品拿在主手");
        Store s = store;
        if (s == null) return fail(ctx, "公会存储不可用");
        Guild guild = guildOf(member.guildId());
        if (guild == null) return fail(ctx, "公会不存在");
        String itemId = BuiltInRegistries.ITEM.getKey(hand.getItem()).toString();
        int count = hand.getCount();
        int capacity = guild.bankRows() * 9 * 64;
        int used = s.bankTotal(guild.id());
        if (used + count > capacity) return fail(ctx, "公会银行容量不足");
        s.addBank(guild.id(), itemId, count);
        hand.setCount(0);
        s.addTaskProgress(guild.id(), member.playerUuid(), today(), count, TASK_TARGET);
        Task task = s.task(guild.id(), member.playerUuid(), today());
        if (task.progress() >= task.target() && !task.claimed()) {
            player.sendSystemMessage(Component.literal("[公会] 今日捐献任务已完成，使用 /playertitle guild task claim 领取奖励")
                    .withStyle(ChatFormatting.GOLD));
        }
        Guild updated = s.addExperienceAndContribution(guild.id(), member.playerUuid(), count, count);
        if (updated != null) {
            GUILD_CACHE.put(guild.id(), updated);
            if (updated.level() > guild.level()) {
                broadcast(guild.id(), Component.literal("[公会] 公会升级到 " + updated.level()
                        + " 级，解锁新的公会 buff！").withStyle(ChatFormatting.LIGHT_PURPLE));
            }
        }
        ok(ctx, "已捐献 " + count + " 个物品，贡献 +" + count);
        return 1;
    }

    private static int chat(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return fail(ctx, "你还没有加入公会");
        String message = StringArgumentType.getString(ctx, "message");
        Guild guild = guildOf(member.guildId());
        String tag = guild == null ? "公会" : guild.tag();
        broadcast(member.guildId(), Component.literal("[" + tag + "] " + player.getName().getString()
                + ": " + message).withStyle(ChatFormatting.AQUA));
        return 1;
    }

    private static int bankList(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return fail(ctx, "你还没有加入公会");
        Store s = store;
        if (s == null) return fail(ctx, "公会存储不可用");
        Map<String, Long> bank = s.bank(member.guildId());
        Guild guild = guildOf(member.guildId());
        ctx.getSource().sendSuccess(() -> Component.literal(
                "[公会] 银行 " + (guild == null ? 0 : guild.bankRows()) + " 行，共 "
                        + bank.size() + " 种物品").withStyle(ChatFormatting.GOLD), false);
        bank.forEach((item, amount) -> ctx.getSource().sendSuccess(
                () -> Component.literal(" - ").append(itemComponent(item)).append(" × " + amount), false));
        return 1;
    }

    private static int deposit(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return fail(ctx, "你还没有加入公会");
        ItemStack hand = player.getMainHandItem();
        if (hand.isEmpty()) return fail(ctx, "请把要存入的物品拿在主手");
        Store s = store;
        Guild guild = guildOf(member.guildId());
        if (s == null || guild == null) return fail(ctx, "公会存储不可用");
        String itemId = BuiltInRegistries.ITEM.getKey(hand.getItem()).toString();
        int count = hand.getCount();
        if (s.bankTotal(guild.id()) + count > guild.bankRows() * 9 * 64) return fail(ctx, "公会银行容量不足");
        s.addBank(guild.id(), itemId, count);
        hand.setCount(0);
        ok(ctx, "已存入 " + count + " 个物品");
        return 1;
    }

    private static int withdraw(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return fail(ctx, "你还没有加入公会");
        if (RANK_MEMBER.equals(member.rank())) return fail(ctx, "只有会长/副会长可以取出银行物品");
        Store s = store;
        if (s == null) return fail(ctx, "公会存储不可用");
        String itemId = StringArgumentType.getString(ctx, "item").trim();
        int amount = IntegerArgumentType.getInteger(ctx, "amount");
        Identifier id = Identifier.tryParse(itemId);
        Item item = id == null ? null : BuiltInRegistries.ITEM.getValue(id);
        if (item == null || item == Items.AIR) {
            return fail(ctx, "未知物品: " + itemId);
        }
        if (s.takeBank(member.guildId(), itemId, amount)) {
            int remaining = amount;
            while (remaining > 0) {
                int n = Math.min(64, remaining);
                ItemStack stack = new ItemStack(item, n);
                if (!player.getInventory().add(stack)) {
                    player.drop(stack, false);
                }
                remaining -= n;
            }
            ok(ctx, "已从银行取出 " + amount + " 个物品");
            return 1;
        }
        return fail(ctx, "银行里没有足够的 " + itemId);
    }

    private static int buffInfo(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = player(ctx.getSource());
        if (player == null) return fail(ctx, "该命令只能由玩家执行");
        GuildMember member = memberOf(player.getUUID());
        if (member == null) return fail(ctx, "你还没有加入公会");
        Guild guild = guildOf(member.guildId());
        if (guild == null) return fail(ctx, "公会不存在");
        ctx.getSource().sendSuccess(() -> Component.literal(
                "[公会] 等级 " + guild.level() + " 级：2 级速度 I，3 级急迫 I，5 级抗性 I（每 30 秒续期）")
                .withStyle(ChatFormatting.AQUA), false);
        return 1;
    }

    // ---------------------------------------------------------------- 工具

    private static Store readyStore(CommandContext<CommandSourceStack> ctx) {
        Store s = store;
        if (s == null || !s.ready()) {
            fail(ctx, "公会存储不可用");
            return null;
        }
        return s;
    }

    private static ServerPlayer player(CommandSourceStack src) {
        try {
            return src.getPlayerOrException();
        } catch (Exception e) {
            return null;
        }
    }

    private static GuildMember targetMember(CommandContext<CommandSourceStack> ctx, long guildId) {
        ServerPlayer target = ctx.getSource().getServer().getPlayerList()
                .getPlayerByName(StringArgumentType.getString(ctx, "player"));
        if (target == null) return null;
        GuildMember member = memberOf(target.getUUID());
        return member != null && member.guildId() == guildId ? member : null;
    }

    private static void updateMemberCache(GuildMember member, String rank) {
        MEMBER_CACHE.put(parseUuid(member.playerUuid()),
                new GuildMember(member.guildId(), member.playerUuid(), member.playerName(), rank,
                        member.contribution(), member.joinedAt()));
    }

    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (Exception e) {
            return null;
        }
    }

    private static void broadcast(long guildId, Component message) {
        MinecraftServer server = VanillaWhitelistMod.server();
        if (server == null) return;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            GuildMember member = MEMBER_CACHE.get(player.getUUID());
            if (member != null && member.guildId() == guildId) {
                player.sendSystemMessage(message);
            }
        }
    }

    private static boolean validName(String name) {
        return name != null && name.matches("[\\p{L}\\p{N}_]{2,16}");
    }


    private static boolean validTag(String tag) {
        return tag != null && tag.matches("[\\p{L}\\p{N}_]{2,8}");
    }

    private static void ok(CommandContext<CommandSourceStack> ctx, String message) {
        ctx.getSource().sendSuccess(() -> Component.literal("[公会] " + message).withStyle(ChatFormatting.GREEN), true);
    }

    private static int fail(CommandContext<CommandSourceStack> ctx, String message) {
        ctx.getSource().sendFailure(Component.literal("[公会] " + message));
        return 0;
    }

    // ---------------------------------------------------------------- 存储

    private static final class Store {
        private final Path file;
        private final Object lock = new Object();
        private Connection conn;

        private Store(Path file) {
            this.file = file;
        }

        private boolean open() {
            synchronized (lock) {
                try {
                    if (file.getParent() != null) Files.createDirectories(file.getParent());
                    Class.forName("org.sqlite.JDBC");
                    conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
                    try (Statement st = conn.createStatement()) {
                        st.execute("PRAGMA journal_mode=WAL");
                        st.execute("PRAGMA busy_timeout=5000");
                        st.executeUpdate("CREATE TABLE IF NOT EXISTS guilds ("
                                + "id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE,"
                                + "tag TEXT NOT NULL UNIQUE, description TEXT NOT NULL DEFAULT '',"
                                + "leader_uuid TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1,"
                                + "experience INTEGER NOT NULL DEFAULT 0, bank_rows INTEGER NOT NULL DEFAULT 1,"
                                + "created_at INTEGER NOT NULL)");
                        st.executeUpdate("CREATE TABLE IF NOT EXISTS guild_members ("
                                + "guild_id INTEGER NOT NULL, player_uuid TEXT NOT NULL PRIMARY KEY,"
                                + "player_name TEXT NOT NULL, rank TEXT NOT NULL,"
                                + "contribution INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL)");
                        st.executeUpdate("CREATE TABLE IF NOT EXISTS guild_bank ("
                                + "guild_id INTEGER NOT NULL, item_id TEXT NOT NULL, amount INTEGER NOT NULL,"
                                + "PRIMARY KEY (guild_id, item_id))");
                        st.executeUpdate("CREATE TABLE IF NOT EXISTS guild_invites ("
                                + "guild_id INTEGER NOT NULL, player_uuid TEXT NOT NULL PRIMARY KEY,"
                                + "invited_at INTEGER NOT NULL)");
                        st.executeUpdate("CREATE TABLE IF NOT EXISTS guild_tasks ("
                                + "guild_id INTEGER NOT NULL, player_uuid TEXT NOT NULL, day TEXT NOT NULL,"
                                + "progress INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
                                + "PRIMARY KEY (guild_id, player_uuid, day))");
                    }
                    return true;
                } catch (Throwable t) {
                    LOGGER.error("[guild] 公会库打开失败", t);
                    close();
                    return false;
                }
            }
        }

        private boolean ready() {
            synchronized (lock) {
                return conn != null;
            }
        }

        private void close() {
            synchronized (lock) {
                try {
                    if (conn != null) conn.close();
                } catch (Exception ignored) {
                }
                conn = null;
            }
        }

        private GuildMember member(String uuid) {
            synchronized (lock) {
                if (conn == null) return null;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT guild_id, player_name, rank, contribution, joined_at FROM guild_members WHERE player_uuid = ?")) {
                    ps.setString(1, uuid);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            return new GuildMember(rs.getLong(1), uuid, rs.getString(2), rs.getString(3),
                                    rs.getLong(4), rs.getLong(5));
                        }
                    }
                } catch (Exception e) {
                    LOGGER.debug("[guild] 读取成员失败: {}", e.toString());
                }
                return null;
            }
        }

        private Guild guild(long id) {
            synchronized (lock) {
                if (conn == null) return null;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT name, tag, description, leader_uuid, level, experience, bank_rows, created_at FROM guilds WHERE id = ?")) {
                    ps.setLong(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) return readGuild(id, rs);
                    }
                } catch (Exception e) {
                    LOGGER.debug("[guild] 读取公会失败: {}", e.toString());
                }
                return null;
            }
        }

        private Guild guildByName(String name) {
            synchronized (lock) {
                if (conn == null) return null;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id, name, tag, description, leader_uuid, level, experience, bank_rows, created_at"
                                + " FROM guilds WHERE lower(name) = lower(?)")) {
                    ps.setString(1, name);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            return new Guild(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                                    rs.getString(5), rs.getInt(6), rs.getLong(7), rs.getInt(8), rs.getLong(9));
                        }
                    }
                } catch (Exception e) {
                    LOGGER.debug("[guild] 按名读取公会失败: {}", e.toString());
                }
                return null;
            }
        }

        private Guild guildByTag(String tag) {
            synchronized (lock) {
                if (conn == null) return null;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id, name, tag, description, leader_uuid, level, experience, bank_rows, created_at"
                                + " FROM guilds WHERE lower(tag) = lower(?)")) {
                    ps.setString(1, tag);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            return new Guild(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                                    rs.getString(5), rs.getInt(6), rs.getLong(7), rs.getInt(8), rs.getLong(9));
                        }
                    }
                } catch (Exception e) {
                    LOGGER.debug("[guild] 按标签读取公会失败: {}", e.toString());
                }
                return null;
            }
        }

        private Guild readGuild(long id, ResultSet rs) throws Exception {
            return new Guild(id, rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                    rs.getInt(5), rs.getLong(6), rs.getInt(7), rs.getLong(8));
        }

        private long createGuild(String name, String tag, String description, String leaderUuid, long now) {
            synchronized (lock) {
                if (conn == null) return -1L;
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO guilds(name, tag, description, leader_uuid, level, experience, bank_rows, created_at)"
                                + " VALUES(?, ?, ?, ?, 1, 0, 1, ?)", Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, name);
                    ps.setString(2, tag);
                    ps.setString(3, description);
                    ps.setString(4, leaderUuid);
                    ps.setLong(5, now);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        return keys.next() ? keys.getLong(1) : -1L;
                    }
                } catch (Exception e) {
                    LOGGER.debug("[guild] 创建公会失败: {}", e.toString());
                    return -1L;
                }
            }
        }

        private void deleteGuild(long id) {
            synchronized (lock) {
                if (conn == null) return;
                try (Statement st = conn.createStatement()) {
                    st.executeUpdate("DELETE FROM guild_bank WHERE guild_id = " + id);
                    st.executeUpdate("DELETE FROM guild_invites WHERE guild_id = " + id);
                    st.executeUpdate("DELETE FROM guild_tasks WHERE guild_id = " + id);
                    st.executeUpdate("DELETE FROM guild_members WHERE guild_id = " + id);
                    st.executeUpdate("DELETE FROM guilds WHERE id = " + id);
                } catch (Exception e) {
                    LOGGER.debug("[guild] 解散公会失败: {}", e.toString());
                }
            }
        }

        private void putMember(GuildMember member) {
            synchronized (lock) {
                if (conn == null) return;
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT OR REPLACE INTO guild_members(guild_id, player_uuid, player_name, rank, contribution, joined_at)"
                                + " VALUES(?, ?, ?, ?, ?, ?)")) {
                    ps.setLong(1, member.guildId());
                    ps.setString(2, member.playerUuid());
                    ps.setString(3, member.playerName());
                    ps.setString(4, member.rank());
                    ps.setLong(5, member.contribution());
                    ps.setLong(6, member.joinedAt());
                    ps.executeUpdate();
                } catch (Exception e) {
                    LOGGER.debug("[guild] 写入成员失败: {}", e.toString());
                }
            }
        }

        private void removeMember(String uuid) {
            synchronized (lock) {
                if (conn == null) return;
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM guild_members WHERE player_uuid = ?")) {
                    ps.setString(1, uuid);
                    ps.executeUpdate();
                } catch (Exception e) {
                    LOGGER.debug("[guild] 移除成员失败: {}", e.toString());
                }
            }
        }

        private void setRank(String uuid, String rank) {
            synchronized (lock) {
                if (conn == null) return;
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE guild_members SET rank = ? WHERE player_uuid = ?")) {
                    ps.setString(1, rank);
                    ps.setString(2, uuid);
                    ps.executeUpdate();
                } catch (Exception e) {
                    LOGGER.debug("[guild] 更新职位失败: {}", e.toString());
                }
            }
        }

        private List<GuildMember> members(long guildId) {
            List<GuildMember> out = new ArrayList<>();
            synchronized (lock) {
                if (conn == null) return out;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT player_uuid, player_name, rank, contribution, joined_at FROM guild_members WHERE guild_id = ?")) {
                    ps.setLong(1, guildId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            out.add(new GuildMember(guildId, rs.getString(1), rs.getString(2), rs.getString(3),
                                    rs.getLong(4), rs.getLong(5)));
                        }
                    }
                } catch (Exception e) {
                    LOGGER.debug("[guild] 读取成员列表失败: {}", e.toString());
                }
            }
            return out;
        }

        private void invite(long guildId, String uuid) {
            synchronized (lock) {
                if (conn == null) return;
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT OR REPLACE INTO guild_invites(guild_id, player_uuid, invited_at) VALUES(?, ?, ?)")) {
                    ps.setLong(1, guildId);
                    ps.setString(2, uuid);
                    ps.setLong(3, System.currentTimeMillis());
                    ps.executeUpdate();
                } catch (Exception e) {
                    LOGGER.debug("[guild] 写入邀请失败: {}", e.toString());
                }
            }
        }

        private boolean hasInvite(long guildId, String uuid) {
            synchronized (lock) {
                if (conn == null) return false;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT 1 FROM guild_invites WHERE guild_id = ? AND player_uuid = ?")) {
                    ps.setLong(1, guildId);
                    ps.setString(2, uuid);
                    try (ResultSet rs = ps.executeQuery()) {
                        return rs.next();
                    }
                } catch (Exception e) {
                    return false;
                }
            }
        }

        private void clearInvite(String uuid) {
            synchronized (lock) {
                if (conn == null) return;
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM guild_invites WHERE player_uuid = ?")) {
                    ps.setString(1, uuid);
                    ps.executeUpdate();
                } catch (Exception e) {
                    LOGGER.debug("[guild] 清理邀请失败: {}", e.toString());
                }
            }
        }

        private void addBank(long guildId, String itemId, int amount) {
            synchronized (lock) {
                if (conn == null) return;
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO guild_bank(guild_id, item_id, amount) VALUES(?, ?, ?)"
                                + " ON CONFLICT(guild_id, item_id) DO UPDATE SET amount = amount + excluded.amount")) {
                    ps.setLong(1, guildId);
                    ps.setString(2, itemId);
                    ps.setInt(3, amount);
                    ps.executeUpdate();
                } catch (Exception e) {
                    LOGGER.debug("[guild] 银行存入失败: {}", e.toString());
                }
            }
        }

        private boolean takeBank(long guildId, String itemId, int amount) {
            synchronized (lock) {
                if (conn == null) return false;
                try {
                    int have;
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT amount FROM guild_bank WHERE guild_id = ? AND item_id = ?")) {
                        ps.setLong(1, guildId);
                        ps.setString(2, itemId);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (!rs.next()) return false;
                            have = rs.getInt(1);
                        }
                    }
                    if (have < amount) return false;
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE guild_bank SET amount = amount - ? WHERE guild_id = ? AND item_id = ?")) {
                        ps.setInt(1, amount);
                        ps.setLong(2, guildId);
                        ps.setString(3, itemId);
                        ps.executeUpdate();
                    }
                    return true;
                } catch (Exception e) {
                    return false;
                }
            }
        }

        private int bankTotal(long guildId) {
            synchronized (lock) {
                if (conn == null) return 0;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COALESCE(SUM(amount), 0) FROM guild_bank WHERE guild_id = ?")) {
                    ps.setLong(1, guildId);
                    try (ResultSet rs = ps.executeQuery()) {
                        return rs.next() ? rs.getInt(1) : 0;
                    }
                } catch (Exception e) {
                    return 0;
                }
            }
        }

        private Map<String, Long> bank(long guildId) {
            Map<String, Long> out = new java.util.LinkedHashMap<>();
            synchronized (lock) {
                if (conn == null) return out;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT item_id, amount FROM guild_bank WHERE guild_id = ? ORDER BY item_id")) {
                    ps.setLong(1, guildId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) out.put(rs.getString(1), rs.getLong(2));
                    }
                } catch (Exception e) {
                    LOGGER.debug("[guild] 读取银行失败: {}", e.toString());
                }
            }
            return out;
        }

        private Task task(long guildId, String uuid, String day) {
            synchronized (lock) {
                if (conn == null) return new Task(0, TASK_TARGET, false, day);
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT progress, claimed FROM guild_tasks WHERE guild_id = ? AND player_uuid = ? AND day = ?")) {
                    ps.setLong(1, guildId);
                    ps.setString(2, uuid);
                    ps.setString(3, day);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            return new Task(rs.getInt(1), TASK_TARGET, rs.getInt(2) != 0, day);
                        }
                    }
                } catch (Exception e) {
                    LOGGER.debug("[guild] 读取任务失败: {}", e.toString());
                }
            }
            return new Task(0, TASK_TARGET, false, day);
        }

        private void addTaskProgress(long guildId, String uuid, String day, int delta, int target) {
            if (delta <= 0) return;
            synchronized (lock) {
                if (conn == null) return;
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO guild_tasks(guild_id, player_uuid, day, progress, claimed) VALUES(?, ?, ?, ?, 0)"
                                + " ON CONFLICT(guild_id, player_uuid, day) DO UPDATE SET progress = MIN(?, progress + ?)")) {
                    ps.setLong(1, guildId);
                    ps.setString(2, uuid);
                    ps.setString(3, day);
                    ps.setInt(4, Math.min(target, delta));
                    ps.setInt(5, target);
                    ps.setInt(6, delta);
                    ps.executeUpdate();
                } catch (Exception e) {
                    LOGGER.debug("[guild] 更新任务失败: {}", e.toString());
                }
            }
        }

        private boolean markTaskClaimed(long guildId, String uuid, String day, int target) {
            synchronized (lock) {
                if (conn == null) return false;
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE guild_tasks SET claimed = 1 WHERE guild_id = ? AND player_uuid = ?"
                                + " AND day = ? AND claimed = 0 AND progress >= ?")) {
                    ps.setLong(1, guildId);
                    ps.setString(2, uuid);
                    ps.setString(3, day);
                    ps.setInt(4, target);
                    return ps.executeUpdate() > 0;
                } catch (Exception e) {
                    LOGGER.debug("[guild] 领取任务失败: {}", e.toString());
                    return false;
                }
            }
        }

        private Guild addExperienceAndContribution(long guildId, String uuid, long exp, long contribution) {
            synchronized (lock) {
                if (conn == null) return null;
                try {
                    long totalExp;
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT experience FROM guilds WHERE id = ?")) {
                        ps.setLong(1, guildId);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (!rs.next()) return null;
                            totalExp = rs.getLong(1) + exp;
                        }
                    }
                    int level = levelFor(totalExp);
                    int bankRows = bankRowsFor(level);
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE guilds SET experience = ?, level = ?, bank_rows = ? WHERE id = ?")) {
                        ps.setLong(1, totalExp);
                        ps.setInt(2, level);
                        ps.setInt(3, bankRows);
                        ps.setLong(4, guildId);
                        ps.executeUpdate();
                    }
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE guild_members SET contribution = contribution + ? WHERE player_uuid = ?")) {
                        ps.setLong(1, contribution);
                        ps.setString(2, uuid);
                        ps.executeUpdate();
                    }
                    GuildMember member = member(uuid);
                    if (member != null) MEMBER_CACHE.put(parseUuid(uuid), member);
                    return guild(guildId);
                } catch (Exception e) {
                    LOGGER.debug("[guild] 增加经验失败: {}", e.toString());
                    return null;
                }
            }
        }

        private static int levelFor(long experience) {
            return GuildService.levelFor(experience);
        }

        private static int bankRowsFor(int level) {
            return Math.min(6, 1 + (level - 1) / 2);
        }
    }
}
