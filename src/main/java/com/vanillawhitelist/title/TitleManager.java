package com.vanillawhitelist.title;

import com.vanillawhitelist.title.logic.BuffSpec;
import com.vanillawhitelist.title.logic.ItemRequirement;
import com.vanillawhitelist.title.logic.OrgTag;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 称号系统核心：配置、存储、在线状态、显示刷新与贡献累计的唯一入口。
 *
 * <p>线程模型：{@link #get()} 返回的实例在服务器生命周期内唯一；配置与存储字段都是
 * volatile / 内部同步的，{@link #tick(MinecraftServer)} 只在服务端线程被调用，
 * 其余方法（命令、GUI、贡献事件）可以在任意线程调用，且任何失败都降级为
 * 「没有称号」，不会把异常冒泡到 tick 或命令分发器。</p>
 */
public final class TitleManager {

    private static final Logger LOGGER = LoggerFactory.getLogger("vanillawhitelist");

    /** 显示名与 buff 的刷新间隔（tick）。 */
    public static final long REFRESH_INTERVAL_TICKS = 20L;

    /** 单次 tick 最多处理的在线玩家数（防御性上限，防止异常服务器实例拖垮 tick）。 */
    public static final int MAX_PLAYERS_PER_TICK = 512;

    /** 单个玩家贡献累计的硬上限，与 {@link TitleStorage#MAX_CONTRIBUTION} 对齐。 */
    public static final long MAX_CONTRIBUTION = TitleStorage.MAX_CONTRIBUTION;

    private static volatile TitleManager instance;

    private final Path configDir;
    private final TitleStorage storage;
    private volatile TitleConfig config = TitleConfig.empty();
    private final Set<UUID> online = ConcurrentHashMap.newKeySet();
    /** 已选称号缓存：refresh 每 20 tick 跑一次，不能每次都查 titles.db */
    private final Map<UUID, Optional<String>> selectedCache = new ConcurrentHashMap<>();
    private long ticks;
    private long refreshes;

    private TitleManager(Path configDir) {
        this.configDir = configDir;
        this.storage = new TitleStorage(configDir);
    }

    /**
     * 初始化全局实例：读配置 + 打开存储。重复调用会替换旧实例（旧实例会被关闭）。
     *
     * @param configDir 配置目录（同时用于存放 titles.db）；null 时退化为 {@code config}
     * @return 永不为 null 的实例
     */
    public static TitleManager init(Path configDir) {
        Path dir = configDir == null ? Path.of("config") : configDir;
        TitleManager previous = instance;
        TitleManager fresh = new TitleManager(dir);
        fresh.loadConfig();
        if (!fresh.storage.open()) {
            LOGGER.warn("[title] 称号存储打开失败，称号数据将不会被持久化");
        }
        instance = fresh;
        if (previous != null && previous != fresh) {
            previous.close();
        }
        return fresh;
    }

    /** 当前实例；尚未初始化时为 null。 */
    public static TitleManager get() {
        return instance;
    }

    /** 关闭并摘掉全局实例（服务器停止时调用）；重复调用安全。 */
    public static void shutdown() {
        TitleManager current = instance;
        instance = null;
        if (current != null) {
            current.close();
        }
    }

    private void close() {
        online.clear();
        selectedCache.clear();
        try {
            storage.close();
        } catch (RuntimeException e) {
            LOGGER.debug("[title] 关闭存储失败: {}", e.toString());
        }
    }

    /** 配置目录。 */
    public Path configDir() {
        return configDir;
    }

    /** 当前配置；永不为 null。 */
    public TitleConfig config() {
        return config;
    }

    /** 存储层；永不为 null（可能处于未就绪状态）。 */
    public TitleStorage storage() {
        return storage;
    }

    /** 已处理的 tick 数。 */
    public long ticks() {
        return ticks;
    }

    /** 已执行的显示刷新次数（含 tick 与登录触发的刷新）。 */
    public long refreshes() {
        return refreshes;
    }

    /** 在线且被称号系统跟踪的玩家数。 */
    public int onlineCount() {
        return online.size();
    }

    /**
     * 重新读配置（文件缺失/损坏时回落到出厂默认，绝不抛异常）。
     *
     * @return 永不为 null 的新配置
     */
    public TitleConfig loadConfig() {
        TitleConfig loaded;
        try {
            loaded = TitleConfigLoader.load(configDir);
        } catch (RuntimeException e) {
            LOGGER.warn("[title] 读取称号配置失败，使用空配置: {}", e.toString());
            loaded = TitleConfig.empty();
        }
        if (loaded == null) {
            loaded = TitleConfig.empty();
        }
        config = loaded;
        return loaded;
    }

    /** {@code /playertitle reload} 用：重读配置并立刻刷新所有在线玩家。 */
    public TitleConfig reload() {
        TitleConfig fresh = loadConfig();
        selectedCache.clear();
        LOGGER.info("[title] 称号配置已重载：{} 个称号", fresh.titles().size());
        for (ServerPlayer player : snapshotOnlinePlayers()) {
            refresh(player);
        }
        return fresh;
    }

    /**
     * 每 tick 由主类调用；内部按 {@link #REFRESH_INTERVAL_TICKS} 节流。
     *
     * <p>刷新内容：显示名（交给 {@link TitleHooks#applyDisplayName}）+ 额外 buff
     * （交给 {@link TitleHooks#applyBuffs}）。子系统未安装时两个钩子都是空实现。</p>
     *
     * @param server 当前服务器实例；null 时只累加 tick 计数
     */
    public void tick(MinecraftServer server) {
        ticks++;
        if (server == null || ticks % REFRESH_INTERVAL_TICKS != 0L) {
            return;
        }
        // 子系统可能在运行期注册子命令（T6/T7），每个刷新周期同步一次命令树
        try {
            TitleCommands.syncHooks();
        } catch (RuntimeException e) {
            LOGGER.debug("[title] 子命令同步失败: {}", e.toString());
        }
        List<ServerPlayer> players;
        try {
            players = server.getPlayerList().getPlayers();
        } catch (RuntimeException e) {
            return;
        }
        if (players == null) {
            return;
        }
        int handled = 0;
        for (ServerPlayer player : players) {
            if (player == null) {
                continue;
            }
            if (++handled > MAX_PLAYERS_PER_TICK) {
                LOGGER.debug("[title] 在线玩家超过 {}，本 tick 只刷新前 {} 名", MAX_PLAYERS_PER_TICK, MAX_PLAYERS_PER_TICK);
                break;
            }
            refresh(player);
        }
        // 显示变更合并成一个 PlayerInfoUpdate 包，避免每个玩家各发一次
        TitleHooks.flushDisplay();
    }

    /** 立刻刷新一名玩家的显示名与 buff（登录、佩戴、重载时调用）。 */
    public void refresh(ServerPlayer player) {
        if (player == null) {
            return;
        }
        refreshes++;
        String prefix;
        try {
            prefix = prefixFor(player);
        } catch (RuntimeException e) {
            LOGGER.debug("[title] 计算前缀失败: {}", e.toString());
            prefix = "";
        }
        TitleHooks.applyDisplayName(player, prefix);
        applyTitleBuffs(player);
        TitleHooks.applyBuffs(player);
    }

    /** 把佩戴称号自带的药水效果续上；效果 id 无效时跳过该条。 */
    private void applyTitleBuffs(ServerPlayer player) {
        for (BuffSpec buff : buffsFor(player.getUUID())) {
            try {
                Identifier id = Identifier.tryParse(buff.effectId());
                if (id == null) continue;
                BuiltInRegistries.MOB_EFFECT.get(id).ifPresent(holder ->
                        player.addEffect(new MobEffectInstance(holder, buff.durationTicks(),
                                buff.amplifier(), false, false, true)));
            } catch (RuntimeException e) {
                LOGGER.debug("[title] 应用称号 buff 失败: {}", e.toString());
            }
        }
    }

    /**
     * 计算玩家的称号前缀：{@code 组织标记 + 称号展示名}。
     *
     * <p>没有佩戴称号、没有组织或子系统未安装时返回空串（调用方按「无前缀」处理）。</p>
     */
    public String prefixFor(ServerPlayer player) {
        if (player == null) {
            return "";
        }
        String org = orgTagFor(player.getUUID(), player.getName().getString());
        String title = selectedDisplayName(player.getUUID());
        if (org.isEmpty()) {
            return title;
        }
        if (title.isEmpty()) {
            return org;
        }
        return org + " " + title;
    }

    /** 组织标记（含配置里的格式）；没有组织时返回空串。 */
    public String orgTagFor(UUID uuid, String playerName) {
        if (uuid == null) {
            return "";
        }
        TitleConfig current = config;
        if (current == null || !current.orgEnabled()) {
            return "";
        }
        String org = TitleHooks.orgTagOf(uuid);
        if (org == null || org.isBlank()) {
            return "";
        }
        String name = playerName == null ? "" : playerName;
        String text = current.orgFormat()
                .replace(TitleConfig.ORG_PLACEHOLDER, org.trim())
                .replace(TitleConfig.PLAYER_PLACEHOLDER, name);
        try {
            return OrgTag.parse(text).text();
        } catch (IllegalArgumentException e) {
            try {
                return OrgTag.compose(org, name).text();
            } catch (IllegalArgumentException ignored) {
                return "";
            }
        }
    }

    /** 已佩戴称号的展示名；未佩戴或称号已被删除时返回空串。 */
    public String selectedDisplayName(UUID uuid) {
        Optional<String> selected = getSelected(uuid);
        if (selected.isEmpty()) {
            return "";
        }
        TitleConfig current = config;
        TitleConfig.Entry entry = current == null ? null : current.findTitle(selected.get()).orElse(null);
        if (entry == null || !entry.enabled()) {
            return "";
        }
        return entry.displayName();
    }

    /** 已佩戴称号的 buff 列表（供显示层应用）；未佩戴时为空列表。 */
    public List<BuffSpec> buffsFor(UUID uuid) {
        Optional<String> selected = getSelected(uuid);
        if (selected.isEmpty()) {
            return Collections.emptyList();
        }
        TitleConfig current = config;
        TitleConfig.Entry entry = current == null ? null : current.findTitle(selected.get()).orElse(null);
        if (entry == null || !entry.enabled()) {
            return Collections.emptyList();
        }
        List<BuffSpec> buffs = entry.buffs();
        return buffs == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(buffs));
    }

    // ---------------------------------------------------------------- 查询

    /** 已解锁称号 id 集合（按解锁时间升序）；存储不可用时为空集合。 */
    public Set<String> getOwned(UUID uuid) {
        if (uuid == null) {
            return Collections.emptySet();
        }
        try {
            Set<String> owned = storage.owned(uuid);
            return owned == null ? Collections.emptySet() : owned;
        } catch (RuntimeException e) {
            LOGGER.debug("[title] 读取已解锁称号失败: {}", e.toString());
            return Collections.emptySet();
        }
    }

    /** 是否已解锁某个称号。 */
    public boolean isOwned(UUID uuid, String titleId) {
        if (uuid == null || titleId == null) {
            return false;
        }
        try {
            return storage.isOwned(uuid, titleId);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 当前佩戴的称号 id。 */
    public Optional<String> getSelected(UUID uuid) {
        if (uuid == null) {
            return Optional.empty();
        }
        Optional<String> cached = selectedCache.get(uuid);
        if (cached != null) {
            return cached;
        }
        try {
            Optional<String> selected = storage.selected(uuid);
            Optional<String> value = selected == null ? Optional.empty() : selected;
            selectedCache.put(uuid, value);
            return value;
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    // ---------------------------------------------------------------- 佩戴 / 解锁

    /**
     * 佩戴前的校验。
     *
     * @return null 表示可以佩戴；否则是给玩家看的中文原因
     */
    public String equipError(UUID uuid, String titleId) {
        if (uuid == null) {
            return "缺少玩家信息";
        }
        if (titleId == null || titleId.isBlank()) {
            return "称号 id 不能为空";
        }
        TitleConfig current = config;
        TitleConfig.Entry entry = current == null ? null : current.findTitle(titleId.trim()).orElse(null);
        if (entry == null) {
            return "称号不存在: " + titleId;
        }
        if (!entry.enabled()) {
            return "称号已被禁用: " + entry.id();
        }
        if (!isOwned(uuid, entry.id())) {
            return "尚未解锁该称号: " + entry.displayName();
        }
        return null;
    }

    /** 佩戴称号（需已解锁）。返回是否真的写入了存储。 */
    public boolean equip(UUID uuid, String titleId) {
        if (equipError(uuid, titleId) != null) {
            return false;
        }
        try {
            if (!storage.equip(uuid, titleId.trim())) {
                return false;
            }
            selectedCache.put(uuid, Optional.of(titleId.trim().toLowerCase(java.util.Locale.ROOT)));
        } catch (RuntimeException e) {
            LOGGER.debug("[title] 佩戴称号失败: {}", e.toString());
            return false;
        }
        ServerPlayer player = findOnline(uuid);
        if (player != null) {
            refresh(player);
        }
        return true;
    }

    /** 取消佩戴。 */
    public boolean unequip(UUID uuid) {
        if (uuid == null) {
            return false;
        }
        try {
            if (!storage.clearSelected(uuid)) {
                return false;
            }
            selectedCache.put(uuid, Optional.empty());
        } catch (RuntimeException e) {
            return false;
        }
        ServerPlayer player = findOnline(uuid);
        if (player != null) {
            refresh(player);
        }
        return true;
    }

    /** 解锁称号（管理员或贡献达标时调用）。称号必须在配置里存在。 */
    public boolean unlock(UUID uuid, String titleId) {
        if (uuid == null || titleId == null || titleId.isBlank()) {
            return false;
        }
        TitleConfig current = config;
        TitleConfig.Entry entry = current == null ? null : current.findTitle(titleId.trim()).orElse(null);
        if (entry == null) {
            return false;
        }
        try {
            boolean granted = storage.unlock(uuid, entry.id());
            if (granted) {
                LOGGER.info("[title] {} 解锁称号 {}", uuid, entry.id());
            }
            return granted;
        } catch (RuntimeException e) {
            LOGGER.debug("[title] 解锁称号失败: {}", e.toString());
            return false;
        }
    }

    /** 收回称号（同时清掉佩戴状态）。 */
    public boolean revoke(UUID uuid, String titleId) {
        if (uuid == null || titleId == null || titleId.isBlank()) {
            return false;
        }
        try {
            boolean changed = storage.revoke(uuid, titleId.trim());
            if (changed) {
                selectedCache.remove(uuid);
                ServerPlayer player = findOnline(uuid);
                if (player != null) {
                    refresh(player);
                }
            }
            return changed;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- 贡献 / 锁

    /** 单种物品的累计贡献。 */
    public long contribution(UUID uuid, String itemId) {
        if (uuid == null || itemId == null) {
            return 0L;
        }
        try {
            return storage.contribution(uuid, itemId);
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /** 全部物品的累计贡献。 */
    public Map<String, Long> contributions(UUID uuid) {
        if (uuid == null) {
            return Collections.emptyMap();
        }
        try {
            Map<String, Long> all = storage.contributions(uuid);
            return all == null ? Collections.emptyMap() : all;
        } catch (RuntimeException e) {
            return Collections.emptyMap();
        }
    }

    /**
     * 累计玩家贡献，并在达到某个称号阈值时自动解锁。
     *
     * @param count 本次贡献数量；非正数视为无效，直接返回当前累计
     * @return 累计后的总量（存储不可用时返回 0）
     */
    public long onContribute(UUID uuid, String itemId, int count) {
        if (uuid == null || itemId == null || itemId.isBlank() || count <= 0) {
            return contribution(uuid, itemId);
        }
        long total;
        try {
            total = storage.addContribution(uuid, itemId.trim(), count);
        } catch (RuntimeException e) {
            LOGGER.debug("[title] 累计贡献失败: {}", e.toString());
            return contribution(uuid, itemId);
        }
        checkRequirementUnlocks(uuid, itemId.trim(), total);
        return total;
    }

    /**
     * 成就商店：按玩家当前可见成就数自动解锁 source=achievement 的称号。
     * 由登录与成就事件调用；total 小于 0 表示尚未统计。
     */
    public void checkAchievementUnlocks(ServerPlayer player, long total) {
        if (player == null || total < 0L) {
            return;
        }
        TitleConfig current = config;
        if (current == null) {
            return;
        }
        boolean changed = false;
        for (TitleConfig.Entry entry : current.titles()) {
            if (entry == null || !entry.enabled()) {
                continue;
            }
            if (!TitleDefaults.SOURCE_ACHIEVEMENT.equalsIgnoreCase(entry.source())) {
                continue;
            }
            ItemRequirement requirement = entry.requirement();
            if (requirement == null || total < requirement.count()) {
                continue;
            }
            if (isOwned(player.getUUID(), entry.id())) {
                continue;
            }
            if (unlock(player.getUUID(), entry.id())) {
                changed = true;
                LOGGER.info("[title] {} 的成就数达到 {}，自动解锁 {}", player.getName().getString(),
                        total, entry.id());
            }
        }
        if (changed) {
            refresh(player);
        }
    }

    /** 阈值解锁：凡是需求物品与本次贡献物品相同、且累计量达标的称号，自动解锁。 */
    private void checkRequirementUnlocks(UUID uuid, String itemId, long total) {        TitleConfig current = config;
        if (current == null || total <= 0L) {
            return;
        }
        for (TitleConfig.Entry entry : current.titles()) {
            if (entry == null || !entry.enabled()) {
                continue;
            }
            ItemRequirement requirement = entry.requirement();
            if (requirement == null || requirement.itemId() == null) {
                continue;
            }
            if (!requirement.itemId().equalsIgnoreCase(itemId)) {
                continue;
            }
            if (total < requirement.count()) {
                continue;
            }
            if (isOwned(uuid, entry.id())) {
                continue;
            }
            unlock(uuid, entry.id());
        }
    }

    /** 是否持有某种控制台锁。 */
    public boolean hasLock(UUID uuid, String role) {
        if (uuid == null || role == null) {
            return false;
        }
        try {
            return storage.hasLock(uuid, role.trim().toLowerCase(java.util.Locale.ROOT));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 玩家持有的全部锁角色。 */
    public Set<String> locks(UUID uuid) {
        if (uuid == null) {
            return Collections.emptySet();
        }
        try {
            Set<String> roles = storage.locks(uuid);
            return roles == null ? Collections.emptySet() : roles;
        } catch (RuntimeException e) {
            return Collections.emptySet();
        }
    }

    /** 授予锁（只允许 fuzhu / pain）。 */
    public boolean grantLock(UUID uuid, String role) {
        if (uuid == null || role == null) {
            return false;
        }
        try {
            boolean granted = storage.grantLock(uuid, role.trim().toLowerCase(java.util.Locale.ROOT));
            ServerPlayer player = findOnline(uuid);
            if (player != null) {
                refresh(player);
            }
            return granted;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 撤销锁。 */
    public boolean revokeLock(UUID uuid, String role) {
        if (uuid == null || role == null) {
            return false;
        }
        try {
            return storage.revokeLock(uuid, role.trim().toLowerCase(java.util.Locale.ROOT));
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- 在线跟踪

    /** 玩家登录：登记在线状态并立刻刷新一次显示名/buff。 */
    public void onJoin(ServerPlayer player) {
        if (player == null) {
            return;
        }
        online.add(player.getUUID());
        refresh(player);
    }

    /** 玩家离线：清掉在线状态与显示名（避免 tab 列表残留）。 */
    public void onLeave(ServerPlayer player) {
        if (player == null) {
            return;
        }
        online.remove(player.getUUID());
        selectedCache.remove(player.getUUID());
        try {
            TitleHooks.applyDisplayName(player, "");
        } catch (RuntimeException e) {
            LOGGER.debug("[title] 清理显示名失败: {}", e.toString());
        }
    }

    /** 当前在线的玩家快照（只读）。 */
    public List<ServerPlayer> snapshotOnlinePlayers() {
        List<ServerPlayer> players = new ArrayList<>();
        MinecraftServer server = com.vanillawhitelist.VanillaWhitelistMod.server();
        if (server == null) {
            return players;
        }
        try {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player != null && online.contains(player.getUUID())) {
                    players.add(player);
                }
            }
        } catch (RuntimeException e) {
            LOGGER.debug("[title] 读取在线玩家失败: {}", e.toString());
        }
        return players;
    }

    private ServerPlayer findOnline(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        for (ServerPlayer player : snapshotOnlinePlayers()) {
            if (uuid.equals(player.getUUID())) {
                return player;
            }
        }
        return null;
    }

    /** 已解锁称号的展示名列表（按配置顺序，供 GUI/列表使用）。 */
    public List<String> ownedDisplayNames(UUID uuid) {
        Set<String> owned = new LinkedHashSet<>(getOwned(uuid));
        List<String> names = new ArrayList<>();
        TitleConfig current = config;
        if (current == null) {
            return names;
        }
        for (String id : owned) {
            TitleConfig.Entry entry = current.findTitle(id).orElse(null);
            if (entry != null) {
                names.add(entry.displayName());
            }
        }
        return names;
    }

    @Override
    public String toString() {
        TitleConfig current = config;
        return "TitleManager(titles=" + (current == null ? 0 : current.titles().size())
                + ",online=" + online.size() + ",ticks=" + ticks + ")";
    }
}
