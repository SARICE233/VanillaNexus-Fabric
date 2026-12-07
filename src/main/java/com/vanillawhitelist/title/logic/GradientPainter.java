package com.vanillawhitelist.title.logic;

/**
 * 称号前缀颜色计算。
 *
 * <p>纯函数：同一组入参永远返回同一个 ARGB 值。实现里不读取系统随机源或系统时钟，
 * 也不持有任何共享可变状态，因此服务端/客户端、不同调用顺序下结果一致。</p>
 *
 * <p>palette 中的颜色允许是 0xRRGGBB（alpha 为 0 时按不透明处理）或 0xAARRGGBB。</p>
 */
public final class GradientPainter {
    /** 静态：永远取 palette[0]。 */
    public static final int MODE_STATIC = 0;
    /** 渐变：沿文本长度在调色板中循环插值，tick*speed 控制流动。 */
    public static final int MODE_GRADIENT = 1;
    /** 彩虹：按 HSB 色相旋转（忽略 palette 颜色，仅要求 palette 非空）。 */
    public static final int MODE_RAINBOW = 2;
    /** 波浪：在渐变底色上叠加正弦亮度波动。 */
    public static final int MODE_WAVE = 3;
    /** 故障闪烁：按确定性哈希在调色板中跳变，并做反相/变暗闪烁。 */
    public static final int MODE_GLITCH = 4;

    public static final int MIN_MODE = 0;
    public static final int MAX_MODE = 4;
    /** 调色板上限，防止配置异常导致渲染开销失控。 */
    public static final int MAX_PALETTE = 64;

    private GradientPainter() {
    }

    /**
     * 计算第 index 个字符的颜色。
     *
     * @param index   字符下标，必须满足 {@code 0 <= index < length}
     * @param length  文本长度（按 UTF-16 char 计），必须 {@code > 0}
     * @param tick    服务器 tick；允许为负（用 floorMod 归一）
     * @param palette 调色板，至少 1 色，至多 {@link #MAX_PALETTE} 色
     * @param mode    0..4
     * @param speed   动画速度，{@code >= 0}；0 表示冻结在当前相位
     * @return 不透明 ARGB（alpha 恒为 0xFF）
     * @throws IllegalArgumentException 任一参数非法时
     */
    public static int colorAt(int index, int length, long tick, int[] palette, int mode, int speed) {
        validate(index, length, palette, mode, speed);
        return switch (mode) {
            case MODE_STATIC -> opaque(palette[0]);
            case MODE_GRADIENT -> gradient(index, length, tick, palette, speed);
            case MODE_RAINBOW -> rainbow(index, length, tick, speed);
            case MODE_WAVE -> wave(index, length, tick, palette, speed);
            case MODE_GLITCH -> glitch(index, length, tick, palette, speed);
            default -> throw new IllegalArgumentException("未知的 mode: " + mode);
        };
    }

    /**
     * 给整段文本逐字符取色。
     *
     * @return 长度与 {@code text} 相同的 ARGB 数组
     * @throws IllegalArgumentException text 为 null 或 palette/mode/speed 非法时
     */
    public static int[] paint(String text, long tick, int[] palette, int mode, int speed) {
        if (text == null) {
            throw new IllegalArgumentException("text 不能为 null");
        }
        if (text.isEmpty()) {
            validate(0, 1, palette, mode, speed);
            return new int[0];
        }
        int[] colors = new int[text.length()];
        for (int i = 0; i < text.length(); i++) {
            colors[i] = colorAt(i, text.length(), tick, palette, mode, speed);
        }
        return colors;
    }

    private static void validate(int index, int length, int[] palette, int mode, int speed) {
        if (palette == null) {
            throw new IllegalArgumentException("palette 不能为 null");
        }
        if (palette.length == 0) {
            throw new IllegalArgumentException("palette 至少需要 1 个颜色");
        }
        if (palette.length > MAX_PALETTE) {
            throw new IllegalArgumentException("palette 最多 " + MAX_PALETTE + " 个颜色，当前: " + palette.length);
        }
        if (length <= 0) {
            throw new IllegalArgumentException("length 必须 > 0，当前: " + length);
        }
        if (index < 0 || index >= length) {
            throw new IllegalArgumentException("index 越界: " + index + "（length=" + length + "）");
        }
        if (speed < 0) {
            throw new IllegalArgumentException("speed 不能为负数: " + speed);
        }
        if (mode < MIN_MODE || mode > MAX_MODE) {
            throw new IllegalArgumentException("mode 越界: " + mode + "（允许 0..4）");
        }
    }

    private static int gradient(int index, int length, long tick, int[] palette, int speed) {
        double shift = 0.0;
        if (speed > 0) {
            long period = (long) length * 8L;
            shift = (double) Math.floorMod(tick * (long) speed, period) / (double) period;
        }
        double pos = ((double) index / (double) length + shift) % 1.0;
        if (pos < 0.0) {
            pos += 1.0;
        }
        return sample(palette, pos);
    }

    private static int rainbow(int index, int length, long tick, int speed) {
        double base = (double) index / (double) length * 360.0;
        double anim = 0.0;
        if (speed > 0) {
            anim = (double) Math.floorMod(tick * (long) speed, 720L) * 0.5;
        }
        double hue = (base + anim) % 360.0;
        if (hue < 0.0) {
            hue += 360.0;
        }
        return hsbToRgb(hue, 1.0, 1.0);
    }

    private static int wave(int index, int length, long tick, int[] palette, int speed) {
        double basePos = (double) index / (double) length;
        int base = sample(palette, basePos);
        double phase = basePos * StrictMath.PI * 4.0
                + (speed == 0 ? 0.0 : (double) tick * (double) speed * 0.25);
        double wave = 0.5 + 0.5 * StrictMath.sin(phase);
        return scale(base, 0.35 + 0.65 * wave);
    }

    private static int glitch(int index, int length, long tick, int[] palette, int speed) {
        long bucket = mix64(tick * 0x9E3779B97F4A7C15L
                + (long) index * 0xC2B2AE3D27D4EB4FL
                + (long) speed * 0x165667B19E3779F9L
                + 0x27D4EB2F165667C5L);
        int pick = (int) Math.floorMod(bucket, palette.length);
        int base = opaque(palette[pick]);
        long flicker = (bucket >>> 17) & 0xFFL;
        if (flicker < 40L) {
            // 反相闪烁，只翻转 RGB，保留 alpha
            return (base & 0xFF000000) | ((base & 0x00FFFFFF) ^ 0x00FFFFFF);
        }
        if (flicker < 90L) {
            return scale(base, 0.45);
        }
        return base;
    }

    private static int sample(int[] palette, double pos) {
        int n = palette.length;
        if (n == 1) {
            return opaque(palette[0]);
        }
        double scaled = pos * n;
        double floor = StrictMath.floor(scaled);
        int i0 = (int) floor;
        double frac = scaled - floor;
        int a = Math.floorMod(i0, n);
        int b = (a + 1) % n;
        return lerp(palette[a], palette[b], frac);
    }

    private static int lerp(int c0, int c1, double t) {
        double f = clamp01(t);
        int a = (int) StrictMath.round(alpha(c0) + (alpha(c1) - alpha(c0)) * f);
        int r = (int) StrictMath.round(red(c0) + (red(c1) - red(c0)) * f);
        int g = (int) StrictMath.round(green(c0) + (green(c1) - green(c0)) * f);
        int b = (int) StrictMath.round(blue(c0) + (blue(c1) - blue(c0)) * f);
        return (clamp255(a) << 24) | (clamp255(r) << 16) | (clamp255(g) << 8) | clamp255(b);
    }

    private static int scale(int argb, double factor) {
        double f = factor < 0.0 ? 0.0 : factor;
        int r = clamp255((int) StrictMath.round(red(argb) * f));
        int g = clamp255((int) StrictMath.round(green(argb) * f));
        int b = clamp255((int) StrictMath.round(blue(argb) * f));
        return (alpha(argb) << 24) | (r << 16) | (g << 8) | b;
    }

    private static int hsbToRgb(double hue, double saturation, double brightness) {
        double h = hue % 360.0;
        if (h < 0.0) {
            h += 360.0;
        }
        double s = clamp01(saturation);
        double v = clamp01(brightness);
        double c = v * s;
        double x = c * (1.0 - StrictMath.abs(((h / 60.0) % 2.0) - 1.0));
        double m = v - c;
        double r;
        double g;
        double b;
        if (h < 60.0) {
            r = c;
            g = x;
            b = 0.0;
        } else if (h < 120.0) {
            r = x;
            g = c;
            b = 0.0;
        } else if (h < 180.0) {
            r = 0.0;
            g = c;
            b = x;
        } else if (h < 240.0) {
            r = 0.0;
            g = x;
            b = c;
        } else if (h < 300.0) {
            r = x;
            g = 0.0;
            b = c;
        } else {
            r = c;
            g = 0.0;
            b = x;
        }
        int ri = clamp255((int) StrictMath.round((r + m) * 255.0));
        int gi = clamp255((int) StrictMath.round((g + m) * 255.0));
        int bi = clamp255((int) StrictMath.round((b + m) * 255.0));
        return 0xFF000000 | (ri << 16) | (gi << 8) | bi;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static double clamp01(double value) {
        return value < 0.0 ? 0.0 : (value > 1.0 ? 1.0 : value);
    }

    private static int clamp255(int value) {
        return value < 0 ? 0 : (value > 255 ? 255 : value);
    }

    /** 取 alpha；palette 里的 0xRRGGBB 写法 alpha 为 0，按不透明处理。 */
    private static int alpha(int argb) {
        int a = (argb >>> 24) & 0xFF;
        return a == 0 ? 0xFF : a;
    }

    private static int red(int argb) {
        return (argb >>> 16) & 0xFF;
    }

    private static int green(int argb) {
        return (argb >>> 8) & 0xFF;
    }

    private static int blue(int argb) {
        return argb & 0xFF;
    }

    private static int opaque(int argb) {
        return (alpha(argb) << 24) | (argb & 0x00FFFFFF);
    }
}
