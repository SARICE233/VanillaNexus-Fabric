package com.vanillawhitelist.title.logic;

/**
 * 故障风格装饰器：在称号核心文本首尾各加 {@code glyphs} 个乱码字符。
 *
 * <p>确定性：同一 {@code seed + tick + glyphs + core} 永远得到同一字符串；
 * 不读取系统随机源或系统时钟。</p>
 */
public final class GlitchDecorator {
    /** 单侧最多允许的乱码字符数，防止恶意配置撑爆聊天栏。 */
    public static final int MAX_GLYPHS = 32;

    /**
     * 乱码字符池：刻意排除 §（Minecraft 格式符）、换行与控制字符，
     * 保证加进聊天组件后不会被解释成样式码。
     */
    private static final char[] GLYPHS = "!@#$%^&*<>[]{}/\\|~\u0060\u00b1\u00a4\u00a5\u03a9\u0394\u03a8\u039e\u2605\u2606\u2666\u2663\u2660\u2665\u203b\u2260\u221e\u2591\u2592\u2593".toCharArray();

    private GlitchDecorator() {
    }

    /**
     * 首尾各加 {@code glyphs} 个乱码字符。
     *
     * @param core   称号核心文本（可含中文），不允许控制字符
     * @param seed   稳定种子（例如玩家 UUID 哈希或称号 id 哈希）
     * @param tick   服务器 tick
     * @param glyphs 单侧乱码个数，0..{@link #MAX_GLYPHS}
     * @return 装饰后的字符串；glyphs 为 0 时原样返回 core
     * @throws IllegalArgumentException core 为 null/含控制字符，或 glyphs 越界时
     */
    public static String decorate(String core, long seed, long tick, int glyphs) {
        validateGlyphs(glyphs);
        String safeCore = validateCore(core);
        if (glyphs == 0) {
            return safeCore;
        }
        StringBuilder sb = new StringBuilder(safeCore.length() + glyphs * 2);
        for (int i = 0; i < glyphs; i++) {
            sb.append(glyphAt(seed, tick, i, 0));
        }
        sb.append(safeCore);
        for (int i = 0; i < glyphs; i++) {
            sb.append(glyphAt(seed, tick, i, 1));
        }
        return sb.toString();
    }

    /**
     * 去掉首尾各 {@code glyphs} 个乱码字符，恢复核心文本（{@link #decorate} 的逆操作）。
     *
     * @throws IllegalArgumentException decorated 为 null、glyphs 越界或长度不足时
     */
    public static String strip(String decorated, int glyphs) {
        validateGlyphs(glyphs);
        if (decorated == null) {
            throw new IllegalArgumentException("decorated 不能为 null");
        }
        if (decorated.length() < glyphs * 2) {
            throw new IllegalArgumentException("输入长度不足以剥离乱码: " + decorated.length() + " < " + (glyphs * 2));
        }
        return decorated.substring(glyphs, decorated.length() - glyphs);
    }

    /**
     * 取指定位置的乱码字符（公开以便测试与调试）。
     *
     * @param position 从 0 开始的位置
     * @param side     0 = 前缀，1 = 后缀
     * @throws IllegalArgumentException position 为负或 side 非 0/1 时
     */
    public static char glyphAt(long seed, long tick, int position, int side) {
        if (position < 0) {
            throw new IllegalArgumentException("position 不能为负数: " + position);
        }
        if (side != 0 && side != 1) {
            throw new IllegalArgumentException("side 只能是 0(前缀) 或 1(后缀): " + side);
        }
        long h = mix64(seed
                + 0x9E3779B97F4A7C15L * ((long) position + 1L)
                + 0xD1B54A32D192ED03L * (long) side
                + 0x2545F4914F6CDD1DL * tick);
        return GLYPHS[(int) Math.floorMod(h, (long) GLYPHS.length)];
    }

    /** 字符池长度（测试用）。 */
    public static int glyphPoolSize() {
        return GLYPHS.length;
    }

    private static void validateGlyphs(int glyphs) {
        if (glyphs < 0) {
            throw new IllegalArgumentException("glyphs 不能为负数: " + glyphs);
        }
        if (glyphs > MAX_GLYPHS) {
            throw new IllegalArgumentException("glyphs 不能超过 " + MAX_GLYPHS + ": " + glyphs);
        }
    }

    private static String validateCore(String core) {
        if (core == null) {
            throw new IllegalArgumentException("core 不能为 null");
        }
        for (int i = 0; i < core.length(); i++) {
            char c = core.charAt(i);
            if (c == '\n' || c == '\r' || Character.isISOControl(c)) {
                throw new IllegalArgumentException("core 不能包含控制字符（位置 " + i + "）");
            }
        }
        return core;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
