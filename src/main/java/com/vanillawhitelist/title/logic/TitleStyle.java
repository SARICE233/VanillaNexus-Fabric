package com.vanillawhitelist.title.logic;

import java.util.Locale;

/**
 * 称号前缀渲染风格。
 *
 * <p>mode 与 {@link GradientPainter#colorAt(int, int, long, int[], int, int)} 的 mode 参数一一对应，
 * 因此配置里既可以写风格名（static/gradient/rainbow/wave/glitch），也可以写数字 0..4。</p>
 *
 * <p>本类只依赖 java.*，可在纯 JVM 单元测试中直接使用。</p>
 */
public enum TitleStyle {
    STATIC(0, "static", "静态"),
    GRADIENT(1, "gradient", "渐变"),
    RAINBOW(2, "rainbow", "彩虹"),
    WAVE(3, "wave", "波浪"),
    GLITCH(4, "glitch", "故障");

    /** 允许的最小 mode。 */
    public static final int MIN_MODE = 0;
    /** 允许的最大 mode。 */
    public static final int MAX_MODE = 4;

    private final int mode;
    private final String id;
    private final String label;

    TitleStyle(int mode, String id, String label) {
        this.mode = mode;
        this.id = id;
        this.label = label;
    }

    /** 数字 mode（0..4）。 */
    public int mode() {
        return mode;
    }

    /** 配置里使用的稳定字符串 id。 */
    public String id() {
        return id;
    }

    /** 中文展示名。 */
    public String label() {
        return label;
    }

    /** 是否会随时间变化（静态风格为 false）。 */
    public boolean animated() {
        return mode != STATIC.mode;
    }

    /**
     * 按数字 mode 取风格。
     *
     * @throws IllegalArgumentException mode 不在 0..4 时
     */
    public static TitleStyle ofMode(int mode) {
        for (TitleStyle style : values()) {
            if (style.mode == mode) {
                return style;
            }
        }
        throw new IllegalArgumentException("未知的称号风格 mode: " + mode + "（允许 " + MIN_MODE + ".." + MAX_MODE + "）");
    }

    /**
     * 按字符串 id 取风格，大小写不敏感。
     *
     * @throws IllegalArgumentException id 为 null 或未知时
     */
    public static TitleStyle ofId(String id) {
        if (id == null) {
            throw new IllegalArgumentException("称号风格 id 不能为 null");
        }
        String key = id.trim().toLowerCase(Locale.ROOT);
        for (TitleStyle style : values()) {
            if (style.id.equals(key)) {
                return style;
            }
        }
        throw new IllegalArgumentException("未知的称号风格 id: " + id + "（允许 static/gradient/rainbow/wave/glitch）");
    }

    /**
     * 同时接受数字与字符串 id 的宽松入口。
     *
     * @throws IllegalArgumentException 值为 null、空白、数字越界或 id 未知时
     */
    public static TitleStyle of(String value) {
        if (value == null) {
            throw new IllegalArgumentException("称号风格不能为 null");
        }
        String key = value.trim();
        if (key.isEmpty()) {
            throw new IllegalArgumentException("称号风格不能为空");
        }
        if (key.matches("[-+]?\\d+")) {
            try {
                return ofMode(Integer.parseInt(key));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("称号风格数字越界: " + value, e);
            }
        }
        return ofId(key);
    }
}
