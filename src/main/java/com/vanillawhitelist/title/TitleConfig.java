package com.vanillawhitelist.title;

import com.vanillawhitelist.title.logic.BuffSpec;
import com.vanillawhitelist.title.logic.ItemRequirement;
import com.vanillawhitelist.title.logic.OrgTag;
import com.vanillawhitelist.title.logic.TitleSpec;
import com.vanillawhitelist.title.logic.TitleStyle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 称号系统的运行期配置（config/vanillawhitelist-titles.json 的内存形态）。
 *
 * <p>本类只做数据承载与自洽性兜底，不做文件 IO；读写由 {@link TitleConfigLoader} 负责，
 * 出厂内容由 {@link TitleDefaults} 提供。构造一律走 {@link #builder()}，所有字段在
 * {@link Builder#build()} 里做范围钳制，保证运行期拿到的对象永远处于合法区间
 * （配置被手改成负数/超大值时不会把渲染或 GUI 拖垮）。</p>
 *
 * <p>结构：titles（称号列表，含矿物商店的 5 条）、thresholds（称号 id -> 物品需求）、
 * org（组织前缀开关/格式/最大长度）、shop（仓库/矿物商店/成就商店）、
 * lock（fuzhu/pain 控制台特权开关与描述）。</p>
 */
public final class TitleConfig {

    /** 当前配置结构版本。 */
    public static final int CURRENT_VERSION = 1;
    /** 配置里最多允许的称号条数，防止手写文件无限膨胀。 */
    public static final int MAX_TITLES = 256;

    /** 组织前缀默认格式。 */
    public static final String DEFAULT_ORG_FORMAT = "[{org}-{player}]";
    /** 格式里的组织占位符。 */
    public static final String ORG_PLACEHOLDER = "{org}";
    /** 格式里的玩家占位符。 */
    public static final String PLAYER_PLACEHOLDER = "{player}";
    /** 组织前缀格式最大长度，与 {@link OrgTag#MAX_LENGTH} 对齐。 */
    public static final int MAX_ORG_FORMAT_LENGTH = OrgTag.MAX_LENGTH;
    /** 组织名/前缀最大长度下限（太短会让任何组织名都被拒）。 */
    public static final int MIN_ORG_MAX_LENGTH = 4;
    /** 组织名/前缀最大长度上限。 */
    public static final int MAX_ORG_MAX_LENGTH = OrgTag.MAX_LENGTH;

    /** 仓库页签标题默认值。 */
    public static final String DEFAULT_WAREHOUSE_TITLE = "仓库";
    /** 矿物商店页签标题默认值。 */
    public static final String DEFAULT_MINERAL_SHOP_TITLE = "矿物商店";
    /** 成就商店页签标题默认值。 */
    public static final String DEFAULT_ACHIEVEMENT_SHOP_TITLE = "成就商店";
    /** GUI 每页格子数默认值（3 行）。 */
    public static final int DEFAULT_SHOP_PAGE_SIZE = 27;
    /** GUI 每页格子数上限（6 行）。 */
    public static final int MAX_SHOP_PAGE_SIZE = 54;
    /** GUI 每页格子数下限。 */
    public static final int MIN_SHOP_PAGE_SIZE = 1;
    /** GUI 刷新间隔默认值（tick）。 */
    public static final int DEFAULT_SHOP_REFRESH_TICKS = 20;
    /** GUI 刷新间隔上限（tick），避免刷屏式重绘。 */
    public static final int MAX_SHOP_REFRESH_TICKS = 200;
    /** GUI 刷新间隔下限（tick）。 */
    public static final int MIN_SHOP_REFRESH_TICKS = 1;

    /** fuzhu/pain 描述最大长度。 */
    public static final int MAX_LOCK_DESCRIPTION_LENGTH = 128;
    /** fuzhu 锁默认描述。 */
    public static final String DEFAULT_FUZHU_DESCRIPTION = "辅助锁：控制台下发的辅助特权（飞行/建造辅助等），仅控制台可授予与撤销";
    /** pain 锁默认描述。 */
    public static final String DEFAULT_PAIN_DESCRIPTION = "痛苦锁：控制台下发的惩罚特权（黑暗/减速等），仅控制台可授予与撤销";

    /** glitch 称号未显式写 glitchGlyphs 时的默认乱码个数。 */
    public static final int DEFAULT_GLITCH_GLYPHS = 3;
    /** 调色板非法时的兜底双色（紫/青），保证 palette 永远 >= 2 色。 */
    public static final int[] FALLBACK_PALETTE = {0xFF7C4DFF, 0xFF00E5FF};
    /** 风格非法时的兜底风格。 */
    public static final TitleStyle FALLBACK_STYLE = TitleStyle.GRADIENT;

    private final int version;
    private final List<Entry> titles;
    private final Map<String, ItemRequirement> thresholds;
    private final boolean orgEnabled;
    private final String orgFormat;
    private final int orgMaxLength;
    private final boolean shopEnabled;
    private final String warehouseTitle;
    private final String mineralShopTitle;
    private final String achievementShopTitle;
    private final int shopPageSize;
    private final int shopRefreshTicks;
    private final boolean lockConsoleOnly;
    private final boolean fuzhuEnabled;
    private final String fuzhuDescription;
    private final boolean painEnabled;
    private final String painDescription;

    private TitleConfig(Builder b) {
        this.version = b.version <= 0 ? CURRENT_VERSION : b.version;
        this.titles = Collections.unmodifiableList(new ArrayList<>(b.titles));
        this.thresholds = Collections.unmodifiableMap(new LinkedHashMap<>(b.thresholds));
        this.orgEnabled = b.orgEnabled;
        this.orgFormat = sanitizeOrgFormat(b.orgFormat);
        this.orgMaxLength = clamp(b.orgMaxLength, MIN_ORG_MAX_LENGTH, MAX_ORG_MAX_LENGTH);
        this.shopEnabled = b.shopEnabled;
        this.warehouseTitle = sanitizeLabel(b.warehouseTitle, DEFAULT_WAREHOUSE_TITLE);
        this.mineralShopTitle = sanitizeLabel(b.mineralShopTitle, DEFAULT_MINERAL_SHOP_TITLE);
        this.achievementShopTitle = sanitizeLabel(b.achievementShopTitle, DEFAULT_ACHIEVEMENT_SHOP_TITLE);
        this.shopPageSize = clamp(b.shopPageSize, MIN_SHOP_PAGE_SIZE, MAX_SHOP_PAGE_SIZE);
        this.shopRefreshTicks = clamp(b.shopRefreshTicks, MIN_SHOP_REFRESH_TICKS, MAX_SHOP_REFRESH_TICKS);
        this.lockConsoleOnly = true;
        this.fuzhuEnabled = b.fuzhuEnabled;
        this.fuzhuDescription = sanitizeDescription(b.fuzhuDescription, DEFAULT_FUZHU_DESCRIPTION);
        this.painEnabled = b.painEnabled;
        this.painDescription = sanitizeDescription(b.painDescription, DEFAULT_PAIN_DESCRIPTION);
    }

    /** 空配置（只有段默认值，没有称号），仅在默认配置都读不出来时兜底。 */
    public static TitleConfig empty() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public int version() {
        return version;
    }

    /** 全部称号（只读，顺序与配置一致）。 */
    public List<Entry> titles() {
        return titles;
    }

    /** 全部称号 id（顺序与配置一致）。 */
    public List<String> titleIds() {
        List<String> ids = new ArrayList<>(titles.size());
        for (Entry entry : titles) {
            ids.add(entry.id());
        }
        return ids;
    }

    public Optional<Entry> findTitle(String id) {
        if (id == null) {
            return Optional.empty();
        }
        String key = id.trim().toLowerCase(Locale.ROOT);
        for (Entry entry : titles) {
            if (entry.id().equals(key)) {
                return Optional.of(entry);
            }
        }
        return Optional.empty();
    }

    public boolean hasTitle(String id) {
        return findTitle(id).isPresent();
    }

    /** 按来源过滤（例如 "mineral_shop" 取出 5 个矿物商店称号）。 */
    public List<Entry> titlesForSource(String source) {
        List<Entry> out = new ArrayList<>();
        if (source == null) {
            return out;
        }
        for (Entry entry : titles) {
            if (source.equals(entry.source())) {
                out.add(entry);
            }
        }
        return out;
    }

    /** 称号对应的物品需求（阈值）。 */
    public Optional<ItemRequirement> threshold(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(thresholds.get(id.trim().toLowerCase(Locale.ROOT)));
    }

    /** 阈值表（只读，key 为称号 id）。 */
    public Map<String, ItemRequirement> thresholds() {
        return thresholds;
    }

    public boolean orgEnabled() {
        return orgEnabled;
    }

    public String orgFormat() {
        return orgFormat;
    }

    public int orgMaxLength() {
        return orgMaxLength;
    }

    public boolean shopEnabled() {
        return shopEnabled;
    }

    public String warehouseTitle() {
        return warehouseTitle;
    }

    public String mineralShopTitle() {
        return mineralShopTitle;
    }

    public String achievementShopTitle() {
        return achievementShopTitle;
    }

    public int shopPageSize() {
        return shopPageSize;
    }

    public int shopRefreshTicks() {
        return shopRefreshTicks;
    }

    /** 是否只允许控制台下发 fuzhu/pain（当前实现恒为 true，配置里写 false 会被强制回正）。 */
    public boolean lockConsoleOnly() {
        return lockConsoleOnly;
    }

    public boolean fuzhuEnabled() {
        return fuzhuEnabled;
    }

    public String fuzhuDescription() {
        return fuzhuDescription;
    }

    public boolean painEnabled() {
        return painEnabled;
    }

    public String painDescription() {
        return painDescription;
    }

    /** 回写配置文件用的 JSON 结构（与出厂模板同构）。 */
    public Map<String, Object> toJson() {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("version", (long) version);
        List<Object> list = new ArrayList<>(titles.size());
        for (Entry entry : titles) {
            list.add(entry.toJson());
        }
        json.put("titles", list);
        Map<String, Object> th = new LinkedHashMap<>();
        for (Map.Entry<String, ItemRequirement> e : thresholds.entrySet()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("itemId", e.getValue().itemId());
            item.put("count", (long) e.getValue().count());
            th.put(e.getKey(), item);
        }
        json.put("thresholds", th);
        Map<String, Object> org = new LinkedHashMap<>();
        org.put("enabled", orgEnabled);
        org.put("format", orgFormat);
        org.put("maxLength", (long) orgMaxLength);
        json.put("org", org);
        Map<String, Object> shop = new LinkedHashMap<>();
        shop.put("enabled", shopEnabled);
        shop.put("warehouseTitle", warehouseTitle);
        shop.put("mineralShopTitle", mineralShopTitle);
        shop.put("achievementShopTitle", achievementShopTitle);
        shop.put("pageSize", (long) shopPageSize);
        shop.put("refreshTicks", (long) shopRefreshTicks);
        json.put("shop", shop);
        Map<String, Object> lock = new LinkedHashMap<>();
        lock.put("consoleOnly", lockConsoleOnly);
        Map<String, Object> fuzhu = new LinkedHashMap<>();
        fuzhu.put("enabled", fuzhuEnabled);
        fuzhu.put("description", fuzhuDescription);
        lock.put("fuzhu", fuzhu);
        Map<String, Object> pain = new LinkedHashMap<>();
        pain.put("enabled", painEnabled);
        pain.put("description", painDescription);
        lock.put("pain", pain);
        json.put("lock", lock);
        return json;
    }

    @Override
    public String toString() {
        return "TitleConfig(version=" + version + ", titles=" + titles.size() + ", thresholds=" + thresholds.size() + ")";
    }

    // ---------------------------------------------------------------- 单条称号

    /**
     * 配置里的一条称号：{@link TitleSpec}（渲染用）+ 商店/来源元数据。
     *
     * <p>{@link TitleSpec} 只关心渲染，配置还需要 rawText / source / enabled / requirement，
     * 这些放在 Entry 上，避免把逻辑层类改造成配置对象。</p>
     */
    public static final class Entry {
        private final TitleSpec spec;
        private final String rawText;
        private final String source;
        private final boolean enabled;
        private final ItemRequirement requirement;
        private final boolean glitch;

        Entry(TitleSpec spec, String rawText, String source, boolean enabled, ItemRequirement requirement, boolean glitch) {
            if (spec == null) {
                throw new IllegalArgumentException("称号 spec 不能为 null");
            }
            if (requirement == null) {
                throw new IllegalArgumentException("称号 '" + spec.id() + "' 缺少物品需求");
            }
            this.spec = spec;
            this.rawText = rawText == null || rawText.isBlank() ? spec.display() : rawText;
            this.source = source == null || source.isBlank() ? "custom" : source.trim();
            this.enabled = enabled;
            this.requirement = requirement;
            this.glitch = glitch;
        }

        public TitleSpec spec() {
            return spec;
        }

        public String id() {
            return spec.id();
        }

        public String displayName() {
            return spec.display();
        }

        public String rawText() {
            return rawText;
        }

        public String source() {
            return source;
        }

        public boolean enabled() {
            return enabled;
        }

        public ItemRequirement requirement() {
            return requirement;
        }

        /** 是否故障风格（style 为 glitch 或配置里 glitch=true）。 */
        public boolean glitch() {
            return glitch || spec.style() == TitleStyle.GLITCH;
        }

        public TitleStyle style() {
            return spec.style();
        }

        public int[] palette() {
            return spec.palette();
        }

        public List<BuffSpec> buffs() {
            return spec.buffs();
        }

        /** 回写配置用的 JSON 结构。 */
        public Map<String, Object> toJson() {
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("id", spec.id());
            json.put("displayName", spec.display());
            json.put("rawText", rawText);
            json.put("glitch", glitch());
            json.put("glitchGlyphs", (long) spec.glitchGlyphs());
            Map<String, Object> style = new LinkedHashMap<>();
            style.put("palette", paletteText(spec.palette()));
            style.put("mode", spec.style().id());
            style.put("speed", (long) spec.speed());
            json.put("style", style);
            List<Object> buffs = new ArrayList<>();
            for (BuffSpec buff : spec.buffs()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("effectId", buff.effectId());
                item.put("amplifier", (long) buff.amplifier());
                item.put("durationTicks", (long) buff.durationTicks());
                buffs.add(item);
            }
            json.put("buffs", buffs);
            Map<String, Object> requirement = new LinkedHashMap<>();
            requirement.put("itemId", this.requirement.itemId());
            requirement.put("count", (long) this.requirement.count());
            json.put("requirement", requirement);
            json.put("source", source);
            json.put("enabled", enabled);
            return json;
        }

        @Override
        public String toString() {
            return "Entry(" + id() + ", " + requirement.asText() + ", source=" + source + ")";
        }
    }

    // ---------------------------------------------------------------- Builder

    /** 配置构造器；所有字段在 {@link #build()} 里钳制到合法区间。 */
    public static final class Builder {
        private int version = CURRENT_VERSION;
        private final List<Entry> titles = new ArrayList<>();
        private final Map<String, ItemRequirement> thresholds = new LinkedHashMap<>();
        private boolean orgEnabled = true;
        private String orgFormat = DEFAULT_ORG_FORMAT;
        private int orgMaxLength = MAX_ORG_MAX_LENGTH;
        private boolean shopEnabled = true;
        private String warehouseTitle = DEFAULT_WAREHOUSE_TITLE;
        private String mineralShopTitle = DEFAULT_MINERAL_SHOP_TITLE;
        private String achievementShopTitle = DEFAULT_ACHIEVEMENT_SHOP_TITLE;
        private int shopPageSize = DEFAULT_SHOP_PAGE_SIZE;
        private int shopRefreshTicks = DEFAULT_SHOP_REFRESH_TICKS;
        private boolean fuzhuEnabled = true;
        private String fuzhuDescription = DEFAULT_FUZHU_DESCRIPTION;
        private boolean painEnabled = true;
        private String painDescription = DEFAULT_PAIN_DESCRIPTION;

        private Builder() {
        }

        public Builder version(int version) {
            this.version = version;
            return this;
        }

        public Builder addTitle(Entry entry) {
            if (entry != null && titles.size() < MAX_TITLES) {
                titles.add(entry);
            }
            return this;
        }

        public Builder titles(List<Entry> entries) {
            this.titles.clear();
            if (entries != null) {
                for (Entry entry : entries) {
                    addTitle(entry);
                }
            }
            return this;
        }

        public Builder putThreshold(String id, ItemRequirement requirement) {
            if (id != null && requirement != null) {
                thresholds.put(id.trim().toLowerCase(Locale.ROOT), requirement);
            }
            return this;
        }

        public Builder org(boolean enabled, String format, int maxLength) {
            this.orgEnabled = enabled;
            this.orgFormat = format;
            this.orgMaxLength = maxLength;
            return this;
        }

        public Builder shop(boolean enabled, String warehouse, String mineral, String achievement,
                            int pageSize, int refreshTicks) {
            this.shopEnabled = enabled;
            this.warehouseTitle = warehouse;
            this.mineralShopTitle = mineral;
            this.achievementShopTitle = achievement;
            this.shopPageSize = pageSize;
            this.shopRefreshTicks = refreshTicks;
            return this;
        }

        public Builder lock(boolean consoleOnly, boolean fuzhuOn, String fuzhuDesc, boolean painOn, String painDesc) {
            // consoleOnly 参数只为调用方可读性保留：特权永远只允许控制台下发。
            this.fuzhuEnabled = fuzhuOn;
            this.fuzhuDescription = fuzhuDesc;
            this.painEnabled = painOn;
            this.painDescription = painDesc;
            return this;
        }

        public TitleConfig build() {
            return new TitleConfig(this);
        }
    }

    // ---------------------------------------------------------------- 校验/格式化助手

    static int clamp(int value, int min, int max) {
        if (value < min) {
            return min;
        }
        return Math.min(value, max);
    }

    static String sanitizeOrgFormat(String format) {
        if (format == null) {
            return DEFAULT_ORG_FORMAT;
        }
        String text = format.trim();
        if (text.isEmpty()
                || text.length() > MAX_ORG_FORMAT_LENGTH
                || !text.contains(ORG_PLACEHOLDER)
                || !text.contains(PLAYER_PLACEHOLDER)
                || hasControlChar(text)) {
            return DEFAULT_ORG_FORMAT;
        }
        return text;
    }

    static String sanitizeLabel(String label, String fallback) {
        if (label == null) {
            return fallback;
        }
        String text = label.trim();
        if (text.isEmpty() || text.length() > 32 || hasControlChar(text)) {
            return fallback;
        }
        return text;
    }

    static String sanitizeDescription(String description, String fallback) {
        if (description == null) {
            return fallback;
        }
        String text = description.trim();
        if (text.isEmpty() || hasControlChar(text)) {
            return fallback;
        }
        if (text.length() > MAX_LOCK_DESCRIPTION_LENGTH) {
            return text.substring(0, MAX_LOCK_DESCRIPTION_LENGTH);
        }
        return text;
    }

    static boolean hasControlChar(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isISOControl(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** ARGB -> "#RRGGBB"（不透明）或 "#AARRGGBB"（半透明），大写十六进制，回写配置用。 */
    static List<Object> paletteText(int[] palette) {
        List<Object> out = new ArrayList<>(palette.length);
        for (int argb : palette) {
            int alpha = (argb >>> 24) & 0xFF;
            out.add(alpha == 0xFF
                    ? String.format(Locale.ROOT, "#%06X", argb & 0xFFFFFF)
                    : String.format(Locale.ROOT, "#%08X", argb));
        }
        return out;
    }
}
