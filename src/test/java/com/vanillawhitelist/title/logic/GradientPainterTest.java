package com.vanillawhitelist.title.logic;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link GradientPainter} 的确定性、边界与非法输入测试。 */
class GradientPainterTest {

    private static final int[] PALETTE = {0xFF0000, 0x00FF00, 0x0000FF};

    @Test
    @DisplayName("同一组入参永远返回同一颜色（确定性）")
    void deterministic() {
        for (int mode = 0; mode <= 4; mode++) {
            for (int speed : new int[]{0, 1, 7, 1000}) {
                for (long tick = -50; tick <= 50; tick += 7) {
                    int first = GradientPainter.colorAt(2, 11, tick, PALETTE, mode, speed);
                    int second = GradientPainter.colorAt(2, 11, tick, PALETTE, mode, speed);
                    assertEquals(first, second, "mode=" + mode + " speed=" + speed + " tick=" + tick);
                }
            }
        }
    }

    @Test
    @DisplayName("所有模式的返回值都是不透明 ARGB")
    void alwaysOpaque() {
        for (int mode = 0; mode <= 4; mode++) {
            for (int index = 0; index < 8; index++) {
                int argb = GradientPainter.colorAt(index, 8, 12345L, PALETTE, mode, 3);
                assertEquals(0xFF, (argb >>> 24) & 0xFF, "mode=" + mode + " index=" + index);
            }
        }
    }

    @Test
    @DisplayName("mode 0 静态永远取 palette[0]，与 tick 无关")
    void staticModeUsesFirstColor() {
        for (long tick : new long[]{0L, 1L, 999L, -999L}) {
            assertEquals(0xFFFF0000, GradientPainter.colorAt(0, 5, tick, PALETTE, 0, 10));
            assertEquals(0xFFFF0000, GradientPainter.colorAt(4, 5, tick, PALETTE, 0, 10));
        }
        // 0xRRGGBB 写法（alpha=0）按不透明处理
        assertEquals(0xFF112233, GradientPainter.colorAt(0, 1, 0L, new int[]{0x112233}, 0, 0));
    }

    @Test
    @DisplayName("mode 1 渐变在文本两端取到不同颜色，speed=0 时冻结")
    void gradientMode() {
        int head = GradientPainter.colorAt(0, 4, 0L, new int[]{0xFF0000, 0x0000FF}, 1, 0);
        int tail = GradientPainter.colorAt(3, 4, 0L, new int[]{0xFF0000, 0x0000FF}, 1, 0);
        assertNotEquals(head, tail);
        assertEquals(head, GradientPainter.colorAt(0, 4, 1000L, new int[]{0xFF0000, 0x0000FF}, 1, 0),
                "speed=0 时应冻结相位");
    }

    @Test
    @DisplayName("mode 1 单色调色板等价于静态色")
    void gradientSingleColor() {
        assertEquals(0xFF00FF00, GradientPainter.colorAt(5, 10, 77L, new int[]{0x00FF00}, 1, 9));
    }

    @Test
    @DisplayName("mode 2 彩虹按 HSB 变化，且忽略 palette 颜色")
    void rainbowMode() {
        int a = GradientPainter.colorAt(0, 12, 0L, new int[]{0xFF0000}, 2, 5);
        int b = GradientPainter.colorAt(6, 12, 0L, new int[]{0xFF0000}, 2, 5);
        assertNotEquals(a, b);
        assertEquals(a, GradientPainter.colorAt(0, 12, 0L, new int[]{0x123456, 0x654321}, 2, 5));
    }

    @Test
    @DisplayName("mode 3 波浪与 mode 4 故障都会随时间变化")
    void animatedModesChangeOverTime() {
        int wave0 = GradientPainter.colorAt(1, 6, 0L, PALETTE, 3, 4);
        int wave1 = GradientPainter.colorAt(1, 6, 5L, PALETTE, 3, 4);
        assertNotEquals(wave0, wave1, "wave 应随时间变化");

        boolean glitchChanged = false;
        int glitch0 = GradientPainter.colorAt(1, 6, 0L, PALETTE, 4, 4);
        for (long tick = 1; tick <= 20; tick++) {
            if (GradientPainter.colorAt(1, 6, tick, PALETTE, 4, 4) != glitch0) {
                glitchChanged = true;
                break;
            }
        }
        assertTrue(glitchChanged, "glitch 应随时间变化");
    }

    @Test
    @DisplayName("边界：index 0 与 length-1 合法，越界与空长度被拒绝")
    void indexAndLengthBoundaries() {
        assertEquals(0xFF000000 | 0x00FF00, GradientPainter.colorAt(0, 1, 0L, new int[]{0x00FF00}, 0, 0));
        GradientPainter.colorAt(0, 5, 0L, PALETTE, 1, 1);
        GradientPainter.colorAt(4, 5, 0L, PALETTE, 1, 1);
        assertThrows(IllegalArgumentException.class,
                () -> GradientPainter.colorAt(-1, 5, 0L, PALETTE, 1, 1));
        assertThrows(IllegalArgumentException.class,
                () -> GradientPainter.colorAt(5, 5, 0L, PALETTE, 1, 1));
        assertThrows(IllegalArgumentException.class,
                () -> GradientPainter.colorAt(0, 0, 0L, PALETTE, 1, 1));
        assertThrows(IllegalArgumentException.class,
                () -> GradientPainter.colorAt(0, -3, 0L, PALETTE, 1, 1));
    }

    @Test
    @DisplayName("非法 mode / 负 speed / 非法 palette 被拒绝")
    void invalidArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> GradientPainter.colorAt(0, 5, 0L, PALETTE, -1, 0));
        assertThrows(IllegalArgumentException.class,
                () -> GradientPainter.colorAt(0, 5, 0L, PALETTE, 5, 0));
        assertThrows(IllegalArgumentException.class,
                () -> GradientPainter.colorAt(0, 5, 0L, PALETTE, 1, -1));
        assertThrows(IllegalArgumentException.class,
                () -> GradientPainter.colorAt(0, 5, 0L, null, 1, 0));
        assertThrows(IllegalArgumentException.class,
                () -> GradientPainter.colorAt(0, 5, 0L, new int[0], 1, 0));
        int[] tooMany = new int[GradientPainter.MAX_PALETTE + 1];
        assertThrows(IllegalArgumentException.class,
                () -> GradientPainter.colorAt(0, 5, 0L, tooMany, 1, 0));
    }

    @Test
    @DisplayName("paint() 逐字符着色，长度与文本一致")
    void paintWholeText() {
        String text = "称号ABC";
        int[] colors = GradientPainter.paint(text, 42L, PALETTE, 1, 2);
        assertEquals(text.length(), colors.length);
        List<Integer> list = new ArrayList<>();
        for (int c : colors) {
            list.add(c);
        }
        assertArrayEquals(colors, GradientPainter.paint(text, 42L, PALETTE, 1, 2));
        assertEquals(text.length(), list.size());
        assertArrayEquals(new int[0], GradientPainter.paint("", 0L, PALETTE, 1, 0));
        assertThrows(IllegalArgumentException.class,
                () -> GradientPainter.paint(null, 0L, PALETTE, 1, 0));
    }

    @Test
    @DisplayName("源码里没有 Math.random / nanoTime / 被禁止的第三方 import")
    void sourceHasNoForbiddenTokens() throws IOException {
        Path source = Path.of("src", "main", "java", "com", "vanillawhitelist", "title", "logic",
                "GradientPainter.java");
        assertTrue(Files.isRegularFile(source), "找不到 " + source.toAbsolutePath());
        String code = Files.readString(source, StandardCharsets.UTF_8);
        assertTrue(!code.contains("Math.random"), "GradientPainter 不允许使用 Math.random");
        assertTrue(!code.contains("nanoTime"), "GradientPainter 不允许使用 nanoTime");
        assertTrue(!code.contains("net.minecraft"), "logic 包不允许依赖 net.minecraft");
        assertTrue(!code.contains("net.fabricmc"), "logic 包不允许依赖 net.fabricmc");
        assertTrue(!code.contains("com.google"), "logic 包不允许依赖 com.google");
    }
}
