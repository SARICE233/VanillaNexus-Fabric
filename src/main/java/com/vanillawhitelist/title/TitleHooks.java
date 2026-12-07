package com.vanillawhitelist.title;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.vanillawhitelist.VanillaWhitelistMod;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * 称号系统的扩展点与子系统子命令注册表。
 *
 * <p>T3（核心层）只负责把「壳」搭好：显示名刷新、buff 续期、组织前缀、GUI 打开、
 * 子系统子命令，全部走这里的钩子。T4-T7 各自改写自己的桩类，在桩的 {@code install()}
 * 里通过本类注册，因此核心层不需要知道任何子系统的实现类，也不会产生并发改同一文件的冲突。</p>
 *
 * <p>所有钩子都是 volatile + 有默认值（空实现），未安装的子系统不会让核心层 NPE；
 * 子命令注册表用 {@link LinkedHashMap} 包在 synchronized 里，保证注册顺序稳定、线程安全。</p>
 */
public final class TitleHooks {

    /** 内置子命令名：子系统不得再用这些名字注册，避免与核心层冲突。 */
    public static final Set<String> RESERVED_SUBCOMMANDS =
            Collections.unmodifiableSet(new java.util.LinkedHashSet<>(java.util.Arrays.asList(
                    "gui", "list", "equip", "unlock", "reload")));

    /** 内置 GUI 子命令名（T5 通过 {@link #setGuiOpener} 接管实际开屏）。 */
    public static final String SUB_GUI = "gui";
    /** 内置列表子命令名。 */
    public static final String SUB_LIST = "list";
    /** 内置装备子命令名。 */
    public static final String SUB_EQUIP = "equip";
    /** 内置解锁子命令名。 */
    public static final String SUB_UNLOCK = "unlock";
    /** 内置重载子命令名。 */
    public static final String SUB_RELOAD = "reload";

    /** 子命令名最大长度。 */
    public static final int MAX_SUBCOMMAND_NAME_LENGTH = 32;

    /** 显示名刷新钩子：把算好的前缀字符串交给渲染实现（T4）。 */
    public interface DisplayApplier {
        void apply(ServerPlayer player, String prefix);
    }

    /** buff 续期钩子：核心层已经把原版效果续上，这里给子系统补充自定义效果（T4/T6）。 */
    public interface BuffApplier {
        void apply(ServerPlayer player);
    }

    /** GUI 打开钩子：返回 true 表示已成功打开（T5）。 */
    public interface GuiOpener {
        boolean open(ServerPlayer player);
    }

    /** 子系统子命令执行体。 */
    public interface Subcommand {
        int run(CommandContext<CommandSourceStack> ctx);
    }

    /** 带参数/子树的子命令构造器；参数 name 为归一化后的子命令名。 */
    public interface SubcommandTree {
        LiteralArgumentBuilder<CommandSourceStack> build(String name);
    }

    /** 一条已注册的子命令。 */
    public static final class SubcommandEntry {
        private final String name;
        private final String description;
        private final boolean adminOnly;
        private final Subcommand executor;
        private final SubcommandTree tree;

        SubcommandEntry(String name, String description, boolean adminOnly, Subcommand executor, SubcommandTree tree) {
            this.name = name;
            this.description = description;
            this.adminOnly = adminOnly;
            this.executor = executor;
            this.tree = tree;
        }

        public String name() {
            return name;
        }

        public String description() {
            return description;
        }

        public boolean adminOnly() {
            return adminOnly;
        }

        public Subcommand executor() {
            return executor;
        }

        public SubcommandTree tree() {
            return tree;
        }
    }

    // ---------------------------------------------------------------- 扩展点

    /** 组织前缀解析：uuid -> 组织名（null/空表示没有组织）。 */
    private static volatile Function<UUID, String> orgTagResolver = uuid -> null;
    /** 显示名刷新实现。 */
    private static volatile DisplayApplier displayApplier = (player, prefix) -> {
    };
    /** 显示批次刷新（把本 tick 变更的玩家合成一个包发出）。 */
    private static volatile Runnable displayFlusher = () -> {
    };
    /** 额外 buff 实现（称号、公会等可以各自注册一份）。 */
    private static final List<BuffApplier> BUFF_APPLIERS = new CopyOnWriteArrayList<>();
    /** GUI 打开实现。 */
    private static volatile GuiOpener guiOpener = player -> false;
    /** 子系统子命令表。 */
    private static final Map<String, SubcommandEntry> SUBCOMMANDS = new LinkedHashMap<>();

    private TitleHooks() {
    }

    /**
     * 设置组织前缀解析器（T6 GuildService 用）。
     *
     * @param resolver 解析器；null 表示「没有组织」，等价于恒返回 null
     */
    public static void setOrgTagResolver(Function<UUID, String> resolver) {
        orgTagResolver = resolver == null ? uuid -> null : resolver;
    }

    /** 当前的组织前缀解析器（永不为 null）。 */
    public static Function<UUID, String> orgTagResolver() {
        return orgTagResolver;
    }

    /**
     * 解析玩家组织名；任何异常都降级成 null，避免第三方实现把 tick 拖崩。
     *
     * @param uuid 玩家 uuid；null 直接返回 null
     */
    public static String orgTagOf(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        try {
            return orgTagResolver.apply(uuid);
        } catch (RuntimeException e) {
            VanillaWhitelistMod.LOGGER.debug("[title] 组织前缀解析失败: {}", e.toString());
            return null;
        }
    }

    /** 设置显示名刷新实现（T4 TitleDisplay 用）。null 恢复为空实现。 */
    public static void setDisplayApplier(DisplayApplier applier) {
        displayApplier = applier == null ? (player, prefix) -> {
        } : applier;
    }

    /** 把算好的前缀交给显示实现；异常只记日志，绝不冒泡到 tick。 */
    public static void applyDisplayName(ServerPlayer player, String prefix) {
        if (player == null) {
            return;
        }
        try {
            displayApplier.apply(player, prefix == null ? "" : prefix);
        } catch (RuntimeException e) {
            VanillaWhitelistMod.LOGGER.debug("[title] 显示名刷新失败: {}", e.toString());
        }
    }

    /** 设置额外 buff 实现（覆盖式；会清空之前注册的实现）。null 清空。 */
    public static void setBuffApplier(BuffApplier applier) {
        BUFF_APPLIERS.clear();
        if (applier != null) BUFF_APPLIERS.add(applier);
    }

    /** 追加一个 buff 实现（称号、公会等多个子系统可并存）。 */
    public static void addBuffApplier(BuffApplier applier) {
        if (applier != null) BUFF_APPLIERS.add(applier);
    }

    /** 应用额外 buff；单个实现异常不连累其余实现。 */
    public static void applyBuffs(ServerPlayer player) {
        if (player == null) {
            return;
        }
        for (BuffApplier applier : BUFF_APPLIERS) {
            try {
                applier.apply(player);
            } catch (RuntimeException e) {
                VanillaWhitelistMod.LOGGER.debug("[title] buff 应用失败: {}", e.toString());
            }
        }
    }

    /** 设置显示批次刷新实现。null 恢复为空实现。 */
    public static void setDisplayFlusher(Runnable flusher) {
        displayFlusher = flusher == null ? () -> {
        } : flusher;
    }

    /** 本 tick 的显示变更统一广播；异常只记日志。 */
    public static void flushDisplay() {
        try {
            displayFlusher.run();
        } catch (RuntimeException e) {
            VanillaWhitelistMod.LOGGER.debug("[title] 显示批次刷新失败: {}", e.toString());
        }
    }

    /** 设置 GUI 打开实现（T5 TitleGui 用）。null 恢复为「打不开」。 */
    public static void setGuiOpener(GuiOpener opener) {
        guiOpener = opener == null ? player -> false : opener;
    }

    /**
     * 打开称号 GUI。
     *
     * @return true 表示已成功开屏；未安装 T5 时返回 false
     */
    public static boolean openGui(ServerPlayer player) {
        if (player == null) {
            return false;
        }
        try {
            return guiOpener.open(player);
        } catch (RuntimeException e) {
            VanillaWhitelistMod.LOGGER.debug("[title] GUI 打开失败: {}", e.toString());
            return false;
        }
    }

    // ---------------------------------------------------------------- 子命令注册表

    /**
     * 注册一条子系统子命令（如 T6 的 guild、T7 的 lock）。
     *
     * @param name        子命令名（小写，1..{@link #MAX_SUBCOMMAND_NAME_LENGTH}）
     * @param description 中文说明，仅用于帮助输出
     * @param adminOnly   是否要求管理员权限
     * @param executor    执行体
     * @return 是否注册成功；重名、保留名或参数非法返回 false（不抛异常）
     */
    public static boolean registerSubcommand(String name, String description, boolean adminOnly, Subcommand executor) {
        String key = normalizeName(name);
        if (key == null || executor == null) {
            return false;
        }
        return putSubcommand(key, new SubcommandEntry(key,
                description == null ? "" : description.trim(), adminOnly, executor, null));
    }

    /**
     * 注册一条带参数/子树的子系统子命令。
     *
     * @param tree 负责构建完整节点（返回的节点名会被忽略，统一用 name）
     */
    public static boolean registerSubcommand(String name, String description, boolean adminOnly, SubcommandTree tree) {
        String key = normalizeName(name);
        if (key == null || tree == null) {
            return false;
        }
        return putSubcommand(key, new SubcommandEntry(key,
                description == null ? "" : description.trim(), adminOnly, null, tree));
    }

    private static boolean putSubcommand(String key, SubcommandEntry entry) {
        if (RESERVED_SUBCOMMANDS.contains(key)) {
            VanillaWhitelistMod.LOGGER.warn("[title] 子命令 '{}' 与内置子命令重名，已忽略", key);
            return false;
        }
        synchronized (SUBCOMMANDS) {
            if (SUBCOMMANDS.containsKey(key)) {
                VanillaWhitelistMod.LOGGER.warn("[title] 子命令 '{}' 已注册，后注册的覆盖先前的", key);
            }
            SUBCOMMANDS.put(key, entry);
        }
        return true;
    }

    /** 当前已注册的子系统子命令（只读快照，按注册顺序）。 */
    public static Collection<SubcommandEntry> subcommands() {
        synchronized (SUBCOMMANDS) {
            return Collections.unmodifiableList(new java.util.ArrayList<>(SUBCOMMANDS.values()));
        }
    }

    /** 清空所有扩展点与子命令（服务器启动时调用，保证 reload 不会残留旧实现）。 */
    public static void reset() {
        orgTagResolver = uuid -> null;
        displayApplier = (player, prefix) -> {
        };
        displayFlusher = () -> {
        };
        BUFF_APPLIERS.clear();
        guiOpener = player -> false;
        synchronized (SUBCOMMANDS) {
            SUBCOMMANDS.clear();
        }
    }

    /**
     * 归一化子命令名：去空白、转小写、只允许 {@code [a-z0-9_-]}。
     *
     * @return 合法名；非法返回 null
     */
    static String normalizeName(String name) {
        if (name == null) {
            return null;
        }
        String key = name.trim().toLowerCase(Locale.ROOT);
        if (key.isEmpty() || key.length() > MAX_SUBCOMMAND_NAME_LENGTH) {
            return null;
        }
        if (!key.matches("[a-z0-9_-]+")) {
            return null;
        }
        return key;
    }
}
