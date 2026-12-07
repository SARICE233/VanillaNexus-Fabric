package com.vanillawhitelist.title.logic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link GlitchDecorator} 的确定性、首尾结构与边界测试。 */
class GlitchDecoratorTest {

    @Test
    @DisplayName("首尾各加 glyphs 个字符，核心文本位置正确")
    void decoratesBothSides() {
        String core = "深渊之主";
        String out = GlitchDecorator.decorate(core, 7L, 100L, 3);
        assertEquals(core.length() + 6, out.length());
        assertEquals(core, out.substring(3, 3 + core.length()));
        assertEquals(core, GlitchDecorator.strip(out, 3));
    }

    @Test
    @DisplayName("同一 seed/tick 结果完全一致，不同 tick 会变化")
    void deterministicPerTick() {
        String a = GlitchDecorator.decorate("abc", 12345L, 678L, 2);
        String b = GlitchDecorator.decorate("abc", 12345L, 678L, 2);
        assertEquals(a, b);

        boolean changed = false;
        for (long tick = 679L; tick < 690L; tick++) {
            if (!GlitchDecorator.decorate("abc", 12345L, tick, 2).equals(a)) {
                changed = true;
                break;
            }
        }
        assertTrue(changed, "不同 tick 的乱码应发生变化");
        assertNotEquals(a, GlitchDecorator.decorate("abc", 999L, 678L, 2), "不同 seed 应不同");
    }

    @Test
    @DisplayName("glyphs=0 原样返回；glyphs 上限为 MAX_GLYPHS")
    void zeroAndMaxGlyphs() {
        assertEquals("称号", GlitchDecorator.decorate("称号", 1L, 1L, 0));
        String max = GlitchDecorator.decorate("x", 1L, 1L, GlitchDecorator.MAX_GLYPHS);
        assertEquals(1 + GlitchDecorator.MAX_GLYPHS * 2, max.length());
        assertThrows(IllegalArgumentException.class,
                () -> GlitchDecorator.decorate("x", 1L, 1L, GlitchDecorator.MAX_GLYPHS + 1));
        assertThrows(IllegalArgumentException.class,
                () -> GlitchDecorator.decorate("x", 1L, 1L, -1));
    }

    @Test
    @DisplayName("乱码字符不包含 § 与控制字符")
    void glyphsAreSafe() {
        String out = GlitchDecorator.decorate("核心", 42L, 3L, GlitchDecorator.MAX_GLYPHS);
        for (int i = 0; i < out.length(); i++) {
            char c = out.charAt(i);
            if (i >= GlitchDecorator.MAX_GLYPHS && i < GlitchDecorator.MAX_GLYPHS + 2) {
                continue;
            }
            assertNotEquals('§', c, "乱码不能包含 Minecraft 格式符");
            assertTrue(!Character.isISOControl(c), "乱码不能是控制字符");
            assertTrue(c != '\n' && c != '\r');
        }
    }

    @Test
    @DisplayName("非法 core（null / 控制字符）被拒绝")
    void invalidCore() {
        assertThrows(IllegalArgumentException.class, () -> GlitchDecorator.decorate(null, 1L, 1L, 2));
        assertThrows(IllegalArgumentException.class, () -> GlitchDecorator.decorate("a\nb", 1L, 1L, 2));
        assertThrows(IllegalArgumentException.class, () -> GlitchDecorator.decorate("a\rb", 1L, 1L, 2));
        assertThrows(IllegalArgumentException.class, () -> GlitchDecorator.decorate("a\u0000b", 1L, 1L, 2));
    }

    @Test
    @DisplayName("strip 对过短输入报错，glyphAt 拒绝非法 side/position")
    void stripAndGlyphAtFailures() {
        assertThrows(IllegalArgumentException.class, () -> GlitchDecorator.strip(null, 1));
        assertThrows(IllegalArgumentException.class, () -> GlitchDecorator.strip("ab", 2));
        assertThrows(IllegalArgumentException.class, () -> GlitchDecorator.strip("abcd", -1));
        assertThrows(IllegalArgumentException.class, () -> GlitchDecorator.glyphAt(1L, 1L, -1, 0));
        assertThrows(IllegalArgumentException.class, () -> GlitchDecorator.glyphAt(1L, 1L, 0, 2));
        assertTrue(GlitchDecorator.glyphPoolSize() > 8);
    }
}
