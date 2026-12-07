package com.vanillawhitelist.title;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.vanillawhitelist.ClientUi;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * {@code /playertitle} 命令树：内置 gui / list / equip / unlock / reload，
 * 并把 {@link TitleHooks#subcommands()} 里的子系统子命令挂到同一棵树上。
 *
 * <p>命令体永远不抛异常：任何失败都转成 {@code sendFailure} 中文提示 + 返回 0，
 * 这样边界输入（不存在的 id、超长 id、空参数、控制台执行玩家专属子命令）都不会
 * 让命令分发器崩掉。</p>
 */
public final class TitleCommands {

    private static final Logger LOGGER = LoggerFactory.getLogger("vanillawhitelist");

    /** 根命令名。 */
    public static final String ROOT = "playertitle";

    /** 别名（与根命令等价）。 */
    public static final String ALIAS = "ptitle";

    /** 帮助里列出的子命令名。 */
    public static final String SUB_GUI = TitleHooks.SUB_GUI;
    public static final String SUB_LIST = TitleHooks.SUB_LIST;
    public static final String SUB_EQUIP = TitleHooks.SUB_EQUIP;
    public static final String SUB_UNLOCK = TitleHooks.SUB_UNLOCK;
    public static final String SUB_RELOAD = TitleHooks.SUB_RELOAD;

    /** 参数名。 */
    public static final String ARG_TITLE = "title";

    /** list 一次最多展示的称号数（超出提示用 gui 翻页）。 */
    public static final int MAX_LIST_LINES = 20;

    private static volatile boolean registered;
    private static volatile CommandDispatcher<CommandSourceStack> dispatcherRef;
    private static volatile Map<String, String> hookSignature = Map.of();

    private TitleCommands() {
    }

    /** 是否已经注册过命令树。 */
    public static boolean isRegistered() {
        return registered;
    }

    /**
     * 注册（或增量合并）命令树；可重复调用，已存在的节点会被合并而不是报错。
     *
     * @return 注册成功返回 true；dispatcher 为 null 或 brigadier 抛错时返回 false
     */
    public static boolean register(CommandDispatcher<CommandSourceStack> dispatcher) {
        if (dispatcher == null) {
            return false;
        }
        dispatcherRef = dispatcher;
        try {
            dispatcher.register(buildRoot());
        } catch (RuntimeException e) {
            LOGGER.warn("[title] 注册 /{} 命令失败: {}", ROOT, e.toString());
            return false;
        }
        registered = true;
        hookSignature = signature();
        // 别名是可选糖：注册失败（例如根节点被别的模组占掉）不能连累根命令本身
        try {
            dispatcher.register(Commands.literal(ALIAS).redirect(dispatcher.getRoot().getChild(ROOT)));
        } catch (RuntimeException e) {
            LOGGER.warn("[title] 注册别名 /{} 失败（根命令仍可用）: {}", ALIAS, e.toString());
        }
        LOGGER.info("[title] 已注册 /{} 命令树（子系统子命令 {} 个）", ROOT, TitleHooks.subcommands().size());
        return true;
    }

    /** 构建根节点（内置子命令 + 当前已注册的子系统子命令）。 */
    static LiteralArgumentBuilder<CommandSourceStack> buildRoot() {
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal(ROOT)
                .executes(TitleCommands::help)
                .then(Commands.literal(SUB_GUI).executes(TitleCommands::gui))
                .then(Commands.literal(SUB_LIST).executes(TitleCommands::list))
                .then(Commands.literal("random").executes(TitleCommands::random))
                .then(Commands.literal(SUB_EQUIP)
                        .then(Commands.argument(ARG_TITLE, StringArgumentType.word())
                                .executes(TitleCommands::equip)))
                .then(Commands.literal(SUB_UNLOCK)
                        .requires(TitleCommands::isAdmin)
                        .then(Commands.argument(ARG_TITLE, StringArgumentType.word())
                                .executes(TitleCommands::unlock))
                        .then(Commands.literal("for")
                                .then(Commands.argument("player", StringArgumentType.word())
                                        .then(Commands.argument(ARG_TITLE, StringArgumentType.word())
                                                .executes(TitleCommands::unlockForOther)))))
                .then(Commands.literal(SUB_RELOAD)
                        .requires(TitleCommands::isAdmin)
                        .executes(TitleCommands::reload));
        for (TitleHooks.SubcommandEntry entry : TitleHooks.subcommands()) {
            if (entry == null) {
                continue;
            }
            if (entry.tree() != null) {
                LiteralArgumentBuilder<CommandSourceStack> node = entry.tree().build(entry.name());
                node.requires(src -> !entry.adminOnly() || isAdmin(src));
                root.then(node);
            } else {
                root.then(Commands.literal(entry.name())
                        .requires(src -> !entry.adminOnly() || isAdmin(src))
                        .executes(ctx -> entry.executor().run(ctx)));
            }
        }
        return root;
    }

    /**
     * 把运行期新注册的子系统子命令同步进命令树（{@link TitleManager#tick} 每 20 tick 调一次）。
     * 只有子命令集合真的变了才会重新合并节点。
     */
    public static void syncHooks() {
        CommandDispatcher<CommandSourceStack> dispatcher = dispatcherRef;
        if (dispatcher == null || !registered) {
            return;
        }
        Map<String, String> current = signature();
        if (current.equals(hookSignature)) {
            return;
        }
        try {
            dispatcher.register(buildRoot());
            hookSignature = current;
            LOGGER.info("[title] 子系统子命令已同步：{}", current.keySet());
        } catch (RuntimeException e) {
            LOGGER.debug("[title] 同步子系统子命令失败: {}", e.toString());
        }
    }

    private static Map<String, String> signature() {
        Map<String, String> sig = new LinkedHashMap<>();
        for (TitleHooks.SubcommandEntry entry : TitleHooks.subcommands()) {
            if (entry == null) continue;
            String impl = entry.tree() != null
                    ? entry.tree().getClass().getName()
                    : entry.executor().getClass().getName();
            sig.put(entry.name(), entry.adminOnly() + ":" + impl);
        }
        return sig;
    }

    // ---------------------------------------------------------------- 内置子命令

    /** 无参时打印用法。 */
    static int help(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        StringBuilder sb = new StringBuilder("[称号] 用法: /" + ROOT + " <");
        List<String> names = new ArrayList<>();
        names.add(SUB_GUI);
        names.add(SUB_LIST);
        names.add("random");
        names.add(SUB_EQUIP + " <id>");
        names.add(SUB_UNLOCK + " <id>");
        names.add(SUB_RELOAD);
        for (TitleHooks.SubcommandEntry entry : TitleHooks.subcommands()) {
            names.add(entry.name());
        }
        sb.append(String.join("|", names)).append(">");
        src.sendSuccess(() -> Component.literal(sb.toString()), false);
        TitleManager manager = TitleManager.get();
        if (manager == null) {
            src.sendSuccess(() -> Component.literal("[称号] 称号系统尚未初始化"), false);
            return 1;
        }
        src.sendSuccess(() -> Component.literal("[称号] 已加载称号 " + manager.config().titles().size() + " 个"), false);
        return 1;
    }

    /** 打开称号 GUI；T5 未安装时给出列表兜底。 */
    static int gui(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        ServerPlayer player = player(src);
        if (player == null) {
            src.sendFailure(Component.literal("[称号] 该子命令只能由玩家执行"));
            return 0;
        }
        if (ClientUi.openTitles(player)) {
            return 1;
        }
        if (TitleHooks.openGui(player)) {
            return 1;
        }
        src.sendSuccess(() -> Component.literal("[称号] 图形界面不可用，改用文本列表：/" + ROOT + " " + SUB_LIST), false);
        return list(ctx);
    }

    /** 列出自己已解锁的称号与当前佩戴。 */
    static int list(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        ServerPlayer player = player(src);
        UUID uuid = player != null ? player.getUUID() : null;
        TitleManager manager = TitleManager.get();
        if (manager == null) {
            src.sendFailure(Component.literal("[称号] 称号系统尚未初始化"));
            return 0;
        }
        if (uuid == null) {
            src.sendFailure(Component.literal("[称号] 该子命令只能由玩家执行"));
            return 0;
        }
        Set<String> owned = manager.getOwned(uuid);
        Optional<String> selected = manager.getSelected(uuid);
        if (owned.isEmpty()) {
            src.sendSuccess(() -> Component.literal("[称号] 你还没有解锁任何称号（共 " + manager.config().titles().size() + " 个可解锁）"), false);
            return 1;
        }
        src.sendSuccess(() -> Component.literal("[称号] 已解锁 " + owned.size() + " 个，当前佩戴: "
                + selected.map(id -> manager.config().findTitle(id).map(TitleConfig.Entry::displayName).orElse(id)).orElse("无")), false);
        int shown = 0;
        for (String id : owned) {
            if (shown >= MAX_LIST_LINES) {
                break;
            }
            TitleConfig.Entry entry = manager.config().findTitle(id).orElse(null);
            String name = entry == null ? id : entry.displayName();
            boolean equipped = selected.isPresent() && selected.get().equals(id);
            src.sendSuccess(() -> Component.literal((equipped ? " * " : " - ") + name + " (" + id + ")"), false);
            shown++;
        }
        final int shownCount = shown;
        final int total = owned.size();
        if (total > shownCount) {
            src.sendSuccess(() -> Component.literal("[称号] 还有 " + (total - shownCount) + " 个未展示，请用 GUI 查看"), false);
        }
        return 1;
    }

    /** 从已解锁且在配置中启用的称号里随机佩戴一个。 */
    static int random(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        ServerPlayer player = player(src);
        if (player == null) {
            src.sendFailure(Component.literal("[称号] 该子命令只能由玩家执行"));
            return 0;
        }
        TitleManager manager = TitleManager.get();
        if (manager == null) {
            src.sendFailure(Component.literal("[称号] 称号系统尚未初始化"));
            return 0;
        }
        List<String> candidates = new ArrayList<>();
        for (String id : manager.getOwned(player.getUUID())) {
            TitleConfig.Entry entry = manager.config().findTitle(id).orElse(null);
            if (entry != null && entry.enabled()) {
                candidates.add(entry.id());
            }
        }
        if (candidates.isEmpty()) {
            src.sendFailure(Component.literal("[称号] 没有可佩戴的称号"));
            return 0;
        }
        String pick = candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
        if (!manager.equip(player.getUUID(), pick)) {
            src.sendFailure(Component.literal("[称号] 佩戴失败，请稍后再试"));
            return 0;
        }
        String name = manager.config().findTitle(pick).map(TitleConfig.Entry::displayName).orElse(pick);
        src.sendSuccess(() -> Component.literal("[称号] 随机佩戴: " + name), true);
        return 1;
    }

    /** 佩戴称号。 */
    static int equip(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        ServerPlayer player = player(src);
        if (player == null) {
            src.sendFailure(Component.literal("[称号] 该子命令只能由玩家执行"));
            return 0;
        }
        String id = arg(ctx);
        TitleManager manager = TitleManager.get();
        if (manager == null) {
            src.sendFailure(Component.literal("[称号] 称号系统尚未初始化"));
            return 0;
        }
        if (id.isEmpty()) {
            src.sendFailure(Component.literal("[称号] 用法: /" + ROOT + " " + SUB_EQUIP + " <称号id>"));
            return 0;
        }
        String error = manager.equipError(player.getUUID(), id);
        if (error != null) {
            src.sendFailure(Component.literal("[称号] " + error));
            return 0;
        }
        if (!manager.equip(player.getUUID(), id)) {
            src.sendFailure(Component.literal("[称号] 佩戴失败，请稍后再试"));
            return 0;
        }
        String name = manager.config().findTitle(id).map(TitleConfig.Entry::displayName).orElse(id);
        src.sendSuccess(() -> Component.literal("[称号] 已佩戴: " + name), true);
        return 1;
    }

    /** 管理员解锁称号（给执行者自己）。 */
    static int unlock(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        ServerPlayer player = player(src);
        if (player == null) {
            src.sendFailure(Component.literal("[称号] 该子命令只能由玩家执行（控制台请用 /" + ROOT + " unlock for <玩家> <称号id>）"));
            return 0;
        }
        return unlockFor(ctx, player);
    }

    /** 管理员为在线玩家解锁（/playertitle unlock for <玩家> <称号id>）。 */
    static int unlockForOther(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        ServerPlayer target;
        try {
            target = src.getServer().getPlayerList().getPlayerByName(StringArgumentType.getString(ctx, "player"));
        } catch (RuntimeException e) {
            target = null;
        }
        if (target == null) {
            src.sendFailure(Component.literal("[称号] 目标玩家必须在线"));
            return 0;
        }
        return unlockFor(ctx, target);
    }

    /** 给指定玩家解锁（内部复用；参数缺失时返回 0 而不是抛异常）。 */
    static int unlockFor(CommandContext<CommandSourceStack> ctx, ServerPlayer target) {
        CommandSourceStack src = ctx.getSource();
        String id = arg(ctx);
        TitleManager manager = TitleManager.get();
        if (manager == null) {
            src.sendFailure(Component.literal("[称号] 称号系统尚未初始化"));
            return 0;
        }
        if (id.isEmpty()) {
            src.sendFailure(Component.literal("[称号] 用法: /" + ROOT + " " + SUB_UNLOCK + " <称号id>"));
            return 0;
        }
        TitleConfig.Entry entry = manager.config().findTitle(id).orElse(null);
        if (entry == null) {
            src.sendFailure(Component.literal("[称号] 称号不存在: " + id));
            return 0;
        }
        if (manager.isOwned(target.getUUID(), entry.id())) {
            src.sendSuccess(() -> Component.literal("[称号] " + entry.displayName() + " 已经是解锁状态"), false);
            return 1;
        }
        if (!manager.unlock(target.getUUID(), entry.id())) {
            src.sendFailure(Component.literal("[称号] 解锁失败: " + entry.displayName()));
            return 0;
        }
        src.sendSuccess(() -> Component.literal("[称号] 已为 " + target.getName().getString() + " 解锁: " + entry.displayName()), true);
        return 1;
    }

    /** 管理员重载配置。 */
    static int reload(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        TitleManager manager = TitleManager.get();
        if (manager == null) {
            src.sendFailure(Component.literal("[称号] 称号系统尚未初始化"));
            return 0;
        }
        TitleConfig fresh = manager.reload();
        src.sendSuccess(() -> Component.literal("[称号] 配置已重载: " + fresh.titles().size() + " 个称号，"
                + fresh.thresholds().size() + " 条贡献阈值"), true);
        return 1;
    }

    // ---------------------------------------------------------------- 工具

    /** 从参数里取称号 id（已去空白）；参数缺失时返回空串而不是抛异常。 */
    static String arg(CommandContext<CommandSourceStack> ctx) {
        try {
            String raw = StringArgumentType.getString(ctx, ARG_TITLE);
            return raw == null ? "" : raw.trim();
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /** 取玩家执行者；控制台/命令方块返回 null。 */
    static ServerPlayer player(CommandSourceStack src) {
        if (src == null) {
            return null;
        }
        try {
            return src.getPlayerOrException();
        } catch (CommandSyntaxException e) {
            return null;
        }
    }

    /** 管理员判定：命令方块以上权限（与 /vwl 一致）。 */
    static boolean isAdmin(CommandSourceStack src) {
        if (src == null) {
            return false;
        }
        try {
            return src.permissions().hasPermission(Permissions.COMMANDS_ADMIN);
        } catch (RuntimeException e) {
            return false;
        }
    }
}
