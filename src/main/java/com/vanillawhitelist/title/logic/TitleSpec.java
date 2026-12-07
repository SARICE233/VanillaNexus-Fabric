package com.vanillawhitelist.title.logic;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 一个称号的完整定义（对应配置里 titles[] 的一项）。
 *
 * <p>字段：id、display（展示名）、style（{@link TitleStyle}）、palette（ARGB 数组）、
 * speed（动画速度）、glitchGlyphs（故障风格首尾乱码个数）、buffs（药水效果）。</p>
 */
public final class TitleSpec {
    /** 调色板最多颜色数，与 {@link GradientPainter#MAX_PALETTE} 对齐。 */
    public static final int MAX_PALETTE = GradientPainter.MAX_PALETTE;
    /** 称号 id 最大长度。 */
    public static final int MAX_ID_LENGTH = 48;
    /** 展示名最大长度（char）。 */
    public static final int MAX_DISPLAY_LENGTH = 64;
    /** 速度上限，避免配置成天文数字导致渲染抖动。 */
    public static final int MAX_SPEED = 1000;

    private static final String ID_PATTERN = "[a-z0-9_.-]+";

    private final String id;
    private final String display;
    private final TitleStyle style;
    private final int[] palette;
    private final int speed;
    private final int glitchGlyphs;
    private final List<BuffSpec> buffs;

    private TitleSpec(String id, String display, TitleStyle style, int[] palette, int speed,
                      int glitchGlyphs, List<BuffSpec> buffs) {
        this.id = id;
        this.display = display;
        this.style = style;
        this.palette = palette;
        this.speed = speed;
        this.glitchGlyphs = glitchGlyphs;
        this.buffs = buffs;
    }

    /**
     * 构造并校验。
     *
     * @throws IllegalArgumentException 任一字段非法时
     */
    public static TitleSpec of(String id, String display, TitleStyle style, int[] palette, int speed,
                               int glitchGlyphs, List<BuffSpec> buffs) {
        String cleanId = validateId(id);
        String cleanDisplay = validateDisplay(display);
        if (style == null) {
            throw new IllegalArgumentException("称号 '" + cleanId + "' 缺少 style");
        }
        int[] cleanPalette = validatePalette(palette, cleanId);
        if (speed < 0 || speed > MAX_SPEED) {
            throw new IllegalArgumentException("称号 '" + cleanId + "' 的 speed 必须在 0.." + MAX_SPEED + "，实际: " + speed);
        }
        if (glitchGlyphs < 0 || glitchGlyphs > GlitchDecorator.MAX_GLYPHS) {
            throw new IllegalArgumentException("称号 '" + cleanId + "' 的 glitchGlyphs 必须在 0.."
                    + GlitchDecorator.MAX_GLYPHS + "，实际: " + glitchGlyphs);
        }
        if (buffs != null) {
            for (BuffSpec buff : buffs) {
                // 必须在 List.copyOf 之前检查：copyOf 遇到 null 元素会抛 NPE，
                // 而调用方（配置加载）统一按 IllegalArgumentException 处理非法配置。
                if (buff == null) {
                    throw new IllegalArgumentException("称号 '" + cleanId + "' 的 buffs 里存在 null");
                }
            }
        }
        List<BuffSpec> cleanBuffs = buffs == null ? List.of() : List.copyOf(buffs);
        return new TitleSpec(cleanId, cleanDisplay, style, cleanPalette, speed, glitchGlyphs, cleanBuffs);
    }

    /**
     * 从 JSON 读取（缺省值：style=static、palette=[0xFFFFFF]、speed=0、glitchGlyphs=0）。
     *
     * @throws IllegalArgumentException 字段类型/取值非法时
     */
    public static TitleSpec fromJson(Map<String, Object> json) {
        if (json == null) {
            throw new IllegalArgumentException("称号对象不能为 null");
        }
        String id = MiniJson.requireString(json, "id");
        String display = MiniJson.getString(json, "display", id);
        TitleStyle style = TitleStyle.of(MiniJson.getString(json, "style", "static"));
        int[] palette = readPalette(json);
        int speed = MiniJson.getInt(json, "speed", 0);
        int glitch = MiniJson.getInt(json, "glitchGlyphs", 0);
        List<BuffSpec> buffs = new ArrayList<>();
        List<Object> rawBuffs = MiniJson.getList(json, "buffs");
        if (rawBuffs != null) {
            for (Object raw : rawBuffs) {
                if (raw instanceof String) {
                    buffs.add(BuffSpec.parse((String) raw));
                } else if (raw instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> map = (Map<String, Object>) raw;
                    buffs.add(BuffSpec.fromJson(map));
                } else {
                    throw new IllegalArgumentException("称号 '" + id + "' 的 buffs 元素必须是字符串或对象");
                }
            }
        }
        return of(id, display, style, palette, speed, glitch, buffs);
    }

    private static int[] readPalette(Map<String, Object> json) {
        List<Object> raw = MiniJson.getList(json, "palette");
        if (raw == null) {
            return new int[]{0xFFFFFF};
        }
        int[] palette = new int[raw.size()];
        for (int i = 0; i < raw.size(); i++) {
            Object value = raw.get(i);
            if (value instanceof String) {
                palette[i] = parseColor((String) value);
            } else if (value instanceof Long) {
                long v = (Long) value;
                if (v < 0L || v > 0xFFFFFFFFL) {
                    throw new IllegalArgumentException("调色板颜色越界: " + v);
                }
                // 与字符串写法保持一致：<= 0xFFFFFF 视为 RGB，补成不透明；
                // > 0xFFFFFF 视为已带 alpha 的 ARGB，按原样保留。
                palette[i] = v <= 0xFFFFFFL ? (0xFF000000 | (int) v) : (int) v;
            } else {
                throw new IllegalArgumentException("调色板颜色必须是整数或 '#RRGGBB' 字符串");
            }
        }
        return palette;
    }

    /**
     * 解析 {@code "#RRGGBB"} / {@code "#AARRGGBB"}（{@code #} 可省略）。
     *
     * <p>6 位写法一律补成不透明（{@code 0xFFRRGGBB}）：调用方拿到的就是可直接渲染的 ARGB，
     * 不会因为 alpha 位为 0 而在别处被当成全透明。8 位写法按原样保留 alpha。</p>
     *
     * @throws IllegalArgumentException 为 null、长度不是 6/8 或含非十六进制字符时
     */
    public static int parseColor(String text) {
        if (text == null) {
            throw new IllegalArgumentException("颜色不能为 null");
        }
        String s = text.trim();
        if (s.startsWith("#")) {
            s = s.substring(1);
        }
        if (s.length() != 6 && s.length() != 8) {
            throw new IllegalArgumentException("颜色必须是 #RRGGBB 或 #AARRGGBB: " + text);
        }
        try {
            long value = Long.parseLong(s, 16);
            if (s.length() == 6) {
                return 0xFF000000 | (int) value;
            }
            return (int) value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("非法的十六进制颜色: " + text, e);
        }
    }

    public String id() {
        return id;
    }

    public String display() {
        return display;
    }

    public TitleStyle style() {
        return style;
    }

    /** 调色板副本（防止外部修改内部状态）。 */
    public int[] palette() {
        return palette.clone();
    }

    public int speed() {
        return speed;
    }

    public int glitchGlyphs() {
        return glitchGlyphs;
    }

    public List<BuffSpec> buffs() {
        return buffs;
    }

    /** 渲染第 index 个字符的颜色（确定性）。 */
    public int colorAt(int index, int length, long tick) {
        return GradientPainter.colorAt(index, length, tick, palette, style.mode(), speed);
    }

    /** 渲染整段展示名；故障风格会额外加乱码。 */
    public String render(long tick, long seed) {
        String core = display;
        if (style == TitleStyle.GLITCH && glitchGlyphs > 0) {
            core = GlitchDecorator.decorate(core, seed, tick, glitchGlyphs);
        }
        return core;
    }

    @Override
    public String toString() {
        return "TitleSpec(" + id + "," + style.id() + ")";
    }

    private static String validateId(String id) {
        if (id == null) {
            throw new IllegalArgumentException("称号 id 不能为 null");
        }
        String clean = id.trim().toLowerCase(Locale.ROOT);
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("称号 id 不能为空");
        }
        if (clean.length() > MAX_ID_LENGTH) {
            throw new IllegalArgumentException("称号 id 不能超过 " + MAX_ID_LENGTH + " 个字符: " + id);
        }
        if (!clean.matches(ID_PATTERN)) {
            throw new IllegalArgumentException("称号 id 只能包含小写字母/数字/_ . -: " + id);
        }
        return clean;
    }

    private static String validateDisplay(String display) {
        if (display == null) {
            throw new IllegalArgumentException("称号 display 不能为 null");
        }
        // 控制字符按原串检查（trim 会顺带吃掉首尾的控制字符，导致它们被静默清洗）。
        for (int i = 0; i < display.length(); i++) {
            if (Character.isISOControl(display.charAt(i))) {
                throw new IllegalArgumentException("称号 display 不能包含控制字符（位置 " + i + "）");
            }
        }
        String clean = display.trim();
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("称号 display 不能为空");
        }
        if (clean.length() > MAX_DISPLAY_LENGTH) {
            throw new IllegalArgumentException("称号 display 不能超过 " + MAX_DISPLAY_LENGTH + " 个字符: " + clean.length());
        }
        return clean;
    }

    private static int[] validatePalette(int[] palette, String id) {
        if (palette == null || palette.length == 0) {
            throw new IllegalArgumentException("称号 '" + id + "' 的 palette 至少需要 1 个颜色");
        }
        if (palette.length > MAX_PALETTE) {
            throw new IllegalArgumentException("称号 '" + id + "' 的 palette 最多 " + MAX_PALETTE + " 个颜色");
        }
        return palette.clone();
    }
}
