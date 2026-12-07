package com.vanillawhitelist.title;

import com.vanillawhitelist.title.logic.BuffSpec;
import com.vanillawhitelist.title.logic.GlitchDecorator;
import com.vanillawhitelist.title.logic.ItemRequirement;
import com.vanillawhitelist.title.logic.MiniJson;
import com.vanillawhitelist.title.logic.TitleSpec;
import com.vanillawhitelist.title.logic.TitleStyle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 称号配置的读写（config/vanillawhitelist-titles.json）。
 *
 * <p><b>绝不抛异常</b>：配置是玩家可手改的文件，任何语法错误、类型错误、越界值都只能
 * 降级成「默认值 + 一条日志」，不允许把服务器启动或重载流程打断。降级粒度是
 * 「字段 -> 单条称号 -> 整份配置」三级：单字段非法只回退该字段，单条称号非法只跳过该条，
 * 整份文件不可解析才回退 {@link TitleDefaults#defaults()}。</p>
 *
 * <p>读写都用 UTF-8，写出走「临时文件 + 原子替换」，避免半截文件把下次启动带崩。</p>
 */
public final class TitleConfigLoader {

    private static final Logger LOGGER = LoggerFactory.getLogger("vanillawhitelist");

    /** 配置文件最大字节数，超过直接回退默认值（防止把内存读爆）。 */
    public static final int MAX_FILE_BYTES = 1024 * 1024;
    /** 单条称号允许的最大 buff 条数。 */
    public static final int MAX_BUFFS_PER_TITLE = 16;
    /** 保存时的临时文件名后缀。 */
    public static final String TEMP_SUFFIX = ".tmp";

    private TitleConfigLoader() {
    }

    // ---------------------------------------------------------------- 读

    /**
     * 读取配置；文件不存在时写出默认内容并返回默认配置。
     *
     * @param configDir 游戏目录下的 config/（不存在会自动创建）
     * @return 永远非 null；任何异常都已被吞掉并降级
     */
    public static TitleConfig load(Path configDir) {
        if (configDir == null) {
            LOGGER.error("[title] 配置目录为 null，使用出厂默认称号配置");
            return TitleDefaults.defaults();
        }
        Path file = configDir.resolve(TitleDefaults.FILE_NAME);
        try {
            if (!Files.exists(file)) {
                TitleConfig defaults = TitleDefaults.defaults();
                Files.createDirectories(configDir);
                writeAtomically(file, TitleDefaults.toJsonText());
                LOGGER.info("[title] 首次启动，已写出默认称号配置 {}", file);
                return defaults;
            }
            long size = Files.size(file);
            if (size > MAX_FILE_BYTES) {
                LOGGER.error("[title] 称号配置过大（{} 字节 > {}），回退默认配置: {}", size, MAX_FILE_BYTES, file);
                return TitleDefaults.defaults();
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            return parse(text);
        } catch (IOException | RuntimeException e) {
            LOGGER.error("[title] 称号配置读取失败，回退默认配置: " + file, e);
            return TitleDefaults.defaults();
        }
    }

    /**
     * 解析配置文本，任何非法输入都降级为默认值而不是抛异常。
     *
     * @param text JSON 文本；null/空/非对象都返回默认配置
     */
    public static TitleConfig parse(String text) {
        Map<String, Object> doc;
        try {
            doc = MiniJson.parseObject(text);
        } catch (RuntimeException e) {
            LOGGER.error("[title] 称号配置不是合法的 JSON 对象，回退默认配置: " + e.getMessage());
            return TitleDefaults.defaults();
        }
        try {
            return fromJson(doc);
        } catch (RuntimeException e) {
            LOGGER.error("[title] 称号配置解析失败，回退默认配置", e);
            return TitleDefaults.defaults();
        }
    }

    /**
     * 从已解析的 JSON 对象构造配置。
     *
     * @throws RuntimeException 仅在内部逻辑异常时；{@link #parse(String)} 会兜住
     */
    @SuppressWarnings("unchecked")
    static TitleConfig fromJson(Map<String, Object> doc) {
        int version = readInt(doc, "version", TitleConfig.CURRENT_VERSION, "配置", "version");

        Map<String, ItemRequirement> thresholds = readThresholds(doc);
        List<Object> rawTitles = readTitles(doc);
        List<TitleConfig.Entry> parsed = new ArrayList<>();
        if (rawTitles != null) {
            for (Object raw : rawTitles) {
                TitleConfig.Entry entry = readEntry(raw, thresholds);
                if (entry != null) {
                    parsed.add(entry);
                }
            }
        }
        List<TitleConfig.Entry> entries = dedupe(parsed);
        if (entries.isEmpty()) {
            LOGGER.error("[title] 称号配置里没有任何可用称号，回退默认配置");
            return TitleDefaults.defaults();
        }

        TitleConfig.Builder builder = TitleConfig.builder().version(version).titles(entries);
        // 先放 thresholds 表（可能含未被称号引用的 id），再用称号内联需求覆盖：
        // 同一条称号两处都写时，以内联的 requirement 为准（更靠近数据、更具体）。
        for (Map.Entry<String, ItemRequirement> e : thresholds.entrySet()) {
            builder.putThreshold(e.getKey(), e.getValue());
        }
        for (TitleConfig.Entry entry : entries) {
            builder.putThreshold(entry.id(), entry.requirement());
        }

        Map<String, Object> org = readObject(doc, "org", "配置");
        builder.org(
                readBoolean(org, "enabled", true, "org", "enabled"),
                readString(org, "format", TitleConfig.DEFAULT_ORG_FORMAT, "org", "format"),
                readInt(org, "maxLength", TitleConfig.MAX_ORG_MAX_LENGTH, "org", "maxLength"));

        Map<String, Object> shop = readObject(doc, "shop", "配置");
        builder.shop(
                readBoolean(shop, "enabled", true, "shop", "enabled"),
                readString(shop, "warehouseTitle", TitleConfig.DEFAULT_WAREHOUSE_TITLE, "shop", "warehouseTitle"),
                readString(shop, "mineralShopTitle", TitleConfig.DEFAULT_MINERAL_SHOP_TITLE, "shop", "mineralShopTitle"),
                readString(shop, "achievementShopTitle", TitleConfig.DEFAULT_ACHIEVEMENT_SHOP_TITLE,
                        "shop", "achievementShopTitle"),
                readInt(shop, "pageSize", TitleConfig.DEFAULT_SHOP_PAGE_SIZE, "shop", "pageSize"),
                readInt(shop, "refreshTicks", TitleConfig.DEFAULT_SHOP_REFRESH_TICKS, "shop", "refreshTicks"));

        Map<String, Object> lock = readObject(doc, "lock", "配置");
        Map<String, Object> fuzhu = readObject(lock, "fuzhu", "lock");
        Map<String, Object> pain = readObject(lock, "pain", "lock");
        builder.lock(
                readBoolean(lock, "consoleOnly", true, "lock", "consoleOnly"),
                readBoolean(fuzhu, "enabled", true, "lock.fuzhu", "enabled"),
                readString(fuzhu, "description", TitleConfig.DEFAULT_FUZHU_DESCRIPTION, "lock.fuzhu", "description"),
                readBoolean(pain, "enabled", true, "lock.pain", "enabled"),
                readString(pain, "description", TitleConfig.DEFAULT_PAIN_DESCRIPTION, "lock.pain", "description"));

        TitleConfig config = builder.build();
        if (config.titles().isEmpty()) {
            LOGGER.error("[title] 称号配置为空，回退默认配置");
            return TitleDefaults.defaults();
        }
        return config;
    }

    /** 读取称号数组（兼容 titles / Title / TitleList / titleList，数组或对象映射）。 */
    @SuppressWarnings("unchecked")
    private static List<Object> readTitles(Map<String, Object> doc) {
        for (String key : new String[]{"titles", "Title", "TitleList", "titleList"}) {
            Object value = doc.get(key);
            if (value instanceof List) {
                return (List<Object>) value;
            }
            if (value instanceof Map) {
                List<Object> out = new ArrayList<>();
                for (Map.Entry<String, Object> e : ((Map<String, Object>) value).entrySet()) {
                    if (e.getValue() instanceof Map) {
                        Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) e.getValue());
                        copy.putIfAbsent("id", e.getKey());
                        out.add(copy);
                    }
                }
                if (!out.isEmpty()) {
                    return out;
                }
            }
        }
        LOGGER.error("[title] 称号配置缺少 titles 数组");
        return null;
    }

    /** 读取阈值表：id -> {"itemId","count"} / 数字 / "item*count" 字符串。 */
    @SuppressWarnings("unchecked")
    private static Map<String, ItemRequirement> readThresholds(Map<String, Object> doc) {
        Map<String, ItemRequirement> out = new LinkedHashMap<>();
        for (String key : new String[]{"thresholds", "requirements", "limits", "prices"}) {
            Object value = doc.get(key);
            if (!(value instanceof Map)) {
                continue;
            }
            for (Map.Entry<String, Object> e : ((Map<String, Object>) value).entrySet()) {
                ItemRequirement requirement = toRequirement(e.getValue(), "thresholds." + e.getKey());
                if (requirement != null) {
                    out.putIfAbsent(e.getKey().toLowerCase(Locale.ROOT), requirement);
                }
            }
            break;
        }
        return out;
    }

    /**
     * 手改配置里出现重复 id 时只保留第一条并记日志：否则同一个 id 会对应两条称号，
     * 授予/展示时行为取决于遍历顺序，属于难以排查的隐性 bug。
     */
    private static List<TitleConfig.Entry> dedupe(List<TitleConfig.Entry> entries) {
        Map<String, TitleConfig.Entry> seen = new LinkedHashMap<>();
        for (TitleConfig.Entry entry : entries) {
            TitleConfig.Entry previous = seen.putIfAbsent(entry.id(), entry);
            if (previous != null) {
                LOGGER.error("[title] 称号 id 重复（已忽略后出现的一条）: " + entry.id());
            }
        }
        return new ArrayList<>(seen.values());
    }

    /** 单条称号：任何字段非法都只回退该字段；id/需求不可用时返回 null（跳过该条）。 */
    @SuppressWarnings("unchecked")
    private static TitleConfig.Entry readEntry(Object raw, Map<String, ItemRequirement> thresholds) {
        if (!(raw instanceof Map)) {
            LOGGER.error("[title] 称号条目不是对象，已跳过: " + MiniJson.typeName(raw));
            return null;
        }
        Map<String, Object> map = (Map<String, Object>) raw;
        String id = readId(map);
        if (id == null) {
            LOGGER.error("[title] 称号缺少合法 id，已跳过: " + MiniJson.write(map));
            return null;
        }
        String display = readDisplay(map, id);
        Map<String, Object> style = readObject(map, "style", "称号 " + id);
        TitleStyle titleStyle = readStyle(map, style, id);
        int[] palette = readPalette(map, style, id);
        int speed = readInt(style, "speed", readInt(map, "speed", 0, "称号 " + id, "speed"),
                "称号 " + id, "style.speed");
        // 越界速度夹到合法区间：单字段越界不该让整条称号被丢弃
        int clampedSpeed = TitleConfig.clamp(speed, 0, TitleSpec.MAX_SPEED);
        if (clampedSpeed != speed) {
            LOGGER.error("[title] 称号 " + id + " 的 speed 越界（已夹到 " + clampedSpeed + "）: " + speed);
        }
        speed = clampedSpeed;
        boolean glitchFlag = readBoolean(map, "glitch", titleStyle == TitleStyle.GLITCH, "称号 " + id, "glitch");
        int defaultGlyphs = glitchFlag || titleStyle == TitleStyle.GLITCH ? TitleConfig.DEFAULT_GLITCH_GLYPHS : 0;
        int glyphs = readInt(map, "glitchGlyphs", defaultGlyphs, "称号 " + id, "glitchGlyphs");
        glyphs = TitleConfig.clamp(glyphs, 0, GlitchDecorator.MAX_GLYPHS);
        List<BuffSpec> buffs = readBuffs(map, id);
        ItemRequirement requirement = readRequirement(map, thresholds.get(id), id);
        if (requirement == null) {
            LOGGER.error("[title] 称号 " + id + " 缺少物品需求（requirement/thresholds），已跳过");
            return null;
        }
        String source = readString(map, "source", "custom", "称号 " + id, "source");
        boolean enabled = readBoolean(map, "enabled", true, "称号 " + id, "enabled");
        try {
            TitleSpec spec = TitleSpec.of(id, display, titleStyle, palette, speed, glyphs, buffs);
            return new TitleConfig.Entry(spec, readRawText(map, display), source, enabled, requirement, glitchFlag);
        } catch (RuntimeException e) {
            LOGGER.error("[title] 称号 " + id + " 无法构造（已跳过）: " + e.getMessage());
            return null;
        }
    }

    private static String readId(Map<String, Object> map) {
        Object value = map.get("id");
        if (!(value instanceof String)) {
            return null;
        }
        String id = ((String) value).trim().toLowerCase(Locale.ROOT);
        if (id.isEmpty() || id.length() > TitleSpec.MAX_ID_LENGTH) {
            return null;
        }
        return id;
    }

    /** 展示名：去控制字符、裁长度；不可用时退回 id。 */
    private static String readDisplay(Map<String, Object> map, String id) {
        String raw = firstString(map, "displayName", "display", "rawText");
        if (raw == null) {
            return id;
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (!Character.isISOControl(c)) {
                sb.append(c);
            }
        }
        String clean = sb.toString().trim();
        if (clean.isEmpty()) {
            return id;
        }
        if (clean.length() > TitleSpec.MAX_DISPLAY_LENGTH) {
            clean = clean.substring(0, TitleSpec.MAX_DISPLAY_LENGTH);
        }
        return clean;
    }

    private static String readRawText(Map<String, Object> map, String fallback) {
        String raw = firstString(map, "rawText");
        if (raw == null) {
            return fallback;
        }
        String clean = raw.trim();
        if (clean.isEmpty() || clean.length() > TitleSpec.MAX_DISPLAY_LENGTH) {
            return fallback;
        }
        return clean;
    }

    private static String firstString(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value instanceof String && !((String) value).trim().isEmpty()) {
                return (String) value;
            }
        }
        return null;
    }

    /** 风格：先看 style.mode，再看顶层 style/mode；非法回退默认风格。 */
    private static TitleStyle readStyle(Map<String, Object> map, Map<String, Object> style, String id) {
        Object raw = style == null ? null : style.get("mode");
        if (raw == null) {
            raw = map.get("style");
        }
        if (raw == null) {
            raw = map.get("mode");
        }
        if (raw == null) {
            return TitleConfig.FALLBACK_STYLE;
        }
        try {
            if (raw instanceof Number) {
                return TitleStyle.ofMode(((Number) raw).intValue());
            }
            return TitleStyle.of(String.valueOf(raw));
        } catch (RuntimeException e) {
            LOGGER.error("[title] 称号 " + id + " 的 style 非法（回退 " + TitleConfig.FALLBACK_STYLE.id() + "）: " + raw);
            return TitleConfig.FALLBACK_STYLE;
        }
    }

    /** 调色板：style.palette 或顶层 palette/colors；不足 2 色或解析失败时回退兜底双色。 */
    @SuppressWarnings("unchecked")
    private static int[] readPalette(Map<String, Object> map, Map<String, Object> style, String id) {
        Object raw = style == null ? null : style.get("palette");
        if (raw == null) {
            for (String key : new String[]{"palette", "colors", "color", "gradient"}) {
                if (map.get(key) != null) {
                    raw = map.get(key);
                    break;
                }
            }
        }
        List<Object> values;
        if (raw instanceof List) {
            values = (List<Object>) raw;
        } else if (raw instanceof String) {
            String[] parts = ((String) raw).split("[,;\\s]+");
            values = new ArrayList<>();
            for (String part : parts) {
                if (!part.isBlank()) {
                    values.add(part);
                }
            }
        } else {
            if (raw != null) {
                LOGGER.error("[title] 称号 " + id + " 的 palette 不是数组，回退默认双色");
            }
            return TitleConfig.FALLBACK_PALETTE.clone();
        }
        List<Integer> colors = new ArrayList<>(values.size());
        for (Object value : values) {
            try {
                if (value instanceof Number) {
                    long v = ((Number) value).longValue();
                    if (v < 0L || v > 0xFFFFFFFFL) {
                        throw new IllegalArgumentException("颜色越界: " + v);
                    }
                    colors.add(v <= 0xFFFFFFL ? (int) (0xFF000000L | v) : (int) v);
                } else if (value instanceof String) {
                    colors.add(TitleSpec.parseColor((String) value));
                } else {
                    throw new IllegalArgumentException("颜色必须是字符串或整数");
                }
            } catch (RuntimeException e) {
                LOGGER.error("[title] 称号 " + id + " 的 palette 元素非法（已忽略该色）: " + value + " -> " + e.getMessage());
            }
        }
        if (colors.size() < 2) {
            LOGGER.error("[title] 称号 " + id + " 的 palette 不足 2 色（回退默认双色）");
            return TitleConfig.FALLBACK_PALETTE.clone();
        }
        if (colors.size() > TitleSpec.MAX_PALETTE) {
            LOGGER.error("[title] 称号 " + id + " 的 palette 超过 " + TitleSpec.MAX_PALETTE + " 色（已截断）");
            colors = colors.subList(0, TitleSpec.MAX_PALETTE);
        }
        int[] palette = new int[colors.size()];
        for (int i = 0; i < palette.length; i++) {
            palette[i] = colors.get(i);
        }
        return palette;
    }

    /** buff 列表：非法元素跳过并记日志，绝不让单条坏 buff 毁掉整个称号。 */
    @SuppressWarnings("unchecked")
    private static List<BuffSpec> readBuffs(Map<String, Object> map, String id) {
        Object raw = map.get("buffs");
        List<BuffSpec> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        if (!(raw instanceof List)) {
            LOGGER.error("[title] 称号 " + id + " 的 buffs 不是数组（已忽略）");
            return out;
        }
        for (Object element : (List<Object>) raw) {
            if (out.size() >= MAX_BUFFS_PER_TITLE) {
                LOGGER.error("[title] 称号 " + id + " 的 buffs 超过 " + MAX_BUFFS_PER_TITLE + " 条（已截断）");
                break;
            }
            try {
                if (element instanceof String) {
                    out.add(BuffSpec.parse((String) element));
                } else if (element instanceof Map) {
                    Map<String, Object> buff = (Map<String, Object>) element;
                    out.add(BuffSpec.of(
                            firstString(buff, "effectId", "effect", "id"),
                            readInt(buff, "amplifier", 0, "称号 " + id + ".buff", "amplifier"),
                            readInt(buff, "durationTicks",
                                    readInt(buff, "duration", 600, "称号 " + id + ".buff", "duration"),
                                    "称号 " + id + ".buff", "durationTicks")));
                } else {
                    LOGGER.error("[title] 称号 " + id + " 的 buff 元素类型非法（已忽略）: " + MiniJson.typeName(element));
                }
            } catch (RuntimeException e) {
                LOGGER.error("[title] 称号 " + id + " 的 buff 非法（已忽略）: " + e.getMessage());
            }
        }
        return out;
    }

    /** 物品需求：称号内联 requirement > thresholds 表；都没有返回 null。 */
    @SuppressWarnings("unchecked")
    private static ItemRequirement readRequirement(Map<String, Object> map, ItemRequirement fallback, String id) {
        Object raw = map.get("requirement");
        if (raw == null) {
            raw = map.get("threshold");
        }
        if (raw == null) {
            raw = map.get("price");
        }
        if (raw == null) {
            return fallback;
        }
        ItemRequirement requirement = toRequirement(raw, "称号 " + id + ".requirement");
        return requirement != null ? requirement : fallback;
    }

    private static ItemRequirement toRequirement(Object raw, String where) {
        if (raw == null) {
            return null;
        }
        try {
            if (raw instanceof String) {
                return ItemRequirement.parse((String) raw);
            }
            if (raw instanceof Number) {
                LOGGER.error("[title] " + where + " 只写了数字，缺少物品 id（已忽略）");
                return null;
            }
            if (raw instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) raw;
                String item = firstString(map, "itemId", "item", "id");
                if (item == null) {
                    LOGGER.error("[title] " + where + " 缺少 itemId（已忽略）");
                    return null;
                }
                int count = readInt(map, "count", 1, where, "count");
                return ItemRequirement.of(item, count);
            }
            LOGGER.error("[title] " + where + " 结构非法（已忽略）: " + MiniJson.typeName(raw));
            return null;
        } catch (RuntimeException e) {
            LOGGER.error("[title] " + where + " 非法（已忽略）: " + e.getMessage());
            return null;
        }
    }

    // ---------------------------------------------------------------- 写

    /**
     * 写回配置；任何失败都只记日志并返回 false，不抛异常。
     *
     * @param configDir 目标目录（config/）
     * @param config    配置；null 时写出厂默认
     * @return 是否写入成功
     */
    public static boolean save(Path configDir, TitleConfig config) {
        if (configDir == null) {
            LOGGER.error("[title] 保存失败：配置目录为 null");
            return false;
        }
        TitleConfig target = config == null ? TitleDefaults.defaults() : config;
        Path file = configDir.resolve(TitleDefaults.FILE_NAME);
        try {
            Files.createDirectories(configDir);
            writeAtomically(file, MiniJson.writePretty(target.toJson()) + "\n");
            LOGGER.info("[title] 称号配置已保存: {}", file);
            return true;
        } catch (IOException | RuntimeException e) {
            LOGGER.error("[title] 称号配置保存失败: " + file, e);
            return false;
        }
    }

    /**
     * 先写同目录临时文件再原子替换：中途崩溃也不会留下半截 JSON。
     *
     * @throws IOException 写盘失败时（由调用方降级）
     */
    private static void writeAtomically(Path file, String text) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + TEMP_SUFFIX);
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ---------------------------------------------------------------- 字段读取（容错）

    private static Map<String, Object> readObject(Map<String, Object> parent, String key, String where) {
        if (parent == null) {
            return new LinkedHashMap<>();
        }
        Object value = parent.get(key);
        if (value == null) {
            return new LinkedHashMap<>();
        }
        if (!(value instanceof Map)) {
            LOGGER.error("[title] " + where + " 的 " + key + " 不是对象（回退默认值）");
            return new LinkedHashMap<>();
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) value;
        return map;
    }

    private static String readString(Map<String, Object> map, String key, String fallback, String where, String field) {
        if (map == null) {
            return fallback;
        }
        Object value = map.get(key);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof String)) {
            LOGGER.error("[title] " + where + " 的 " + field + " 不是字符串（回退默认值）: " + MiniJson.typeName(value));
            return fallback;
        }
        String text = ((String) value).trim();
        if (text.isEmpty() || TitleConfig.hasControlChar(text)) {
            LOGGER.error("[title] " + where + " 的 " + field + " 为空或含控制字符（回退默认值）");
            return fallback;
        }
        return text;
    }

    private static boolean readBoolean(Map<String, Object> map, String key, boolean fallback, String where, String field) {
        if (map == null) {
            return fallback;
        }
        Object value = map.get(key);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof Boolean)) {
            LOGGER.error("[title] " + where + " 的 " + field + " 不是布尔值（回退默认值）: " + MiniJson.typeName(value));
            return fallback;
        }
        return (Boolean) value;
    }

    private static int readInt(Map<String, Object> map, String key, int fallback, String where, String field) {
        if (map == null) {
            return fallback;
        }
        Object value = map.get(key);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof Number)) {
            LOGGER.error("[title] " + where + " 的 " + field + " 不是数字（回退默认值）: " + MiniJson.typeName(value));
            return fallback;
        }
        double d = ((Number) value).doubleValue();
        if (d != Math.rint(d) || Double.isInfinite(d) || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
            LOGGER.error("[title] " + where + " 的 " + field + " 不是 int（回退默认值）: " + value);
            return fallback;
        }
        return (int) d;
    }
}
