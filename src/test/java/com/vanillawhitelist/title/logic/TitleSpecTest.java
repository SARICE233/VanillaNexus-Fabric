package com.vanillawhitelist.title.logic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link TitleSpec} 的解析、颜色与渲染测试（含失败路径）。 */
class TitleSpecTest {

    @Test
    @DisplayName("#RRGGBB 一律补成不透明，8 位保留 alpha")
    void parsesColors() {
        assertEquals(0xFFFF8800, TitleSpec.parseColor("#FF8800"));
        assertEquals(0xFFFF8800, TitleSpec.parseColor("FF8800"));
        assertEquals(0xFFFF8800, TitleSpec.parseColor("  #ff8800  "));
        assertEquals(0x80FF8800, TitleSpec.parseColor("#80FF8800"));
        assertThrows(IllegalArgumentException.class, () -> TitleSpec.parseColor((String) null));
        assertThrows(IllegalArgumentException.class, () -> TitleSpec.parseColor("#FFF"));
        assertThrows(IllegalArgumentException.class, () -> TitleSpec.parseColor("#GGGGGG"));
    }

    @Test
    @DisplayName("fromJson 读取字符串/数字调色板与缺省值")
    void readsJson() {
        TitleSpec spec = TitleSpec.fromJson(MiniJson.parseObject(
                "{\"id\":\"vip\",\"display\":\"VIP\",\"style\":\"gradient\","
                        + "\"palette\":[\"#FF0000\",\"#00FF00\"],\"speed\":3}"));
        assertEquals("vip", spec.id());
        assertEquals("VIP", spec.display());
        assertEquals(TitleStyle.GRADIENT, spec.style());
        assertEquals(2, spec.palette().length);
        assertEquals(0xFFFF0000, spec.palette()[0]);
        assertEquals(3, spec.speed());

        TitleSpec numeric = TitleSpec.fromJson(MiniJson.parseObject(
                "{\"id\":\"n\",\"palette\":[16711680,65280]}"));
        assertEquals(0xFFFF0000, numeric.palette()[0]);
        assertEquals(TitleStyle.STATIC, numeric.style());
        assertEquals(2, numeric.palette().length);
        assertEquals(0xFF00FF00, numeric.palette()[1]);
        // 0x80FF0000 这类 > 0xFFFFFF 的数字视为已带 alpha 的 ARGB，原样保留
        assertEquals(0x80FF0000, TitleSpec.fromJson(MiniJson.parseObject(
                "{\"id\":\"a\",\"palette\":[2164195328]}")).palette()[0]);
        assertEquals(0, numeric.speed());
        assertEquals(0, numeric.glitchGlyphs());
    }

    @Test
    @DisplayName("非法 JSON 字段被拒绝")
    void rejectsBadJson() {
        assertThrows(IllegalArgumentException.class, () -> TitleSpec.fromJson(null));
        assertThrows(IllegalArgumentException.class, () -> TitleSpec.fromJson(MiniJson.parseObject("{\"display\":\"x\"}")));
        assertThrows(IllegalArgumentException.class, () -> TitleSpec.fromJson(MiniJson.parseObject("{\"id\":\"Bad Id\"}")));
        assertThrows(IllegalArgumentException.class, () -> TitleSpec.fromJson(MiniJson.parseObject("{\"id\":\"x\",\"palette\":[]}")));
        assertThrows(IllegalArgumentException.class, () -> TitleSpec.fromJson(MiniJson.parseObject("{\"id\":\"x\",\"palette\":[1.5]}")));
        assertThrows(IllegalArgumentException.class, () -> TitleSpec.fromJson(MiniJson.parseObject("{\"id\":\"x\",\"speed\":-1}")));
        assertThrows(IllegalArgumentException.class, () -> TitleSpec.fromJson(MiniJson.parseObject("{\"id\":\"x\",\"style\":\"sparkle\"}")));
        assertThrows(IllegalArgumentException.class, () -> TitleSpec.fromJson(MiniJson.parseObject("{\"id\":\"x\",\"buffs\":[1]}")));
    }

    @Test
    @DisplayName("展示名含控制字符被拒绝（含首尾）")
    void rejectsControlChars() {
        assertThrows(IllegalArgumentException.class,
                () -> TitleSpec.of("x", "\u0001VIP", TitleStyle.STATIC, new int[]{0xFFFFFF}, 0, 0, List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> TitleSpec.of("x", "VIP\u0002", TitleStyle.STATIC, new int[]{0xFFFFFF}, 0, 0, List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> TitleSpec.of("x", "   ", TitleStyle.STATIC, new int[]{0xFFFFFF}, 0, 0, List.of()));
    }

    @Test
    @DisplayName("buffs 里出现 null 时抛 IllegalArgumentException 而不是 NPE")
    void rejectsNullBuff() {
        java.util.List<BuffSpec> withNull = new java.util.ArrayList<>();
        withNull.add(BuffSpec.parse("speed*1*600"));
        withNull.add(null);
        assertThrows(IllegalArgumentException.class,
                () -> TitleSpec.of("x", "VIP", TitleStyle.STATIC, new int[]{0xFFFFFF}, 0, 0, withNull));
        // 空的 buffs 列表是合法的（等价于不带 buff）
        assertEquals(0, TitleSpec.of("x", "VIP", TitleStyle.STATIC, new int[]{0xFFFFFF}, 0, 0, java.util.List.of())
                .buffs().size());
        assertEquals(0, TitleSpec.of("x", "VIP", TitleStyle.STATIC, new int[]{0xFFFFFF}, 0, 0, null).buffs().size());
        assertThrows(IllegalArgumentException.class,
                () -> TitleSpec.of("x", "VIP", TitleStyle.STATIC, new int[]{0xFFFFFF}, 0, GlitchDecorator.MAX_GLYPHS + 1, null));
        assertThrows(IllegalArgumentException.class,
                () -> TitleSpec.of("x", "VIP", TitleStyle.STATIC, new int[]{0xFFFFFF}, TitleSpec.MAX_SPEED + 1, 0, null));
    }

    @Test
    @DisplayName("调色板返回副本，渲染确定性且故障风格加乱码")
    void renders() {
        TitleSpec spec = TitleSpec.of("g", "核心", TitleStyle.GLITCH, new int[]{0xFF0000, 0x00FF00}, 1, 2, List.of());
        int[] palette = spec.palette();
        palette[0] = 0;
        assertEquals(0xFF0000, spec.palette()[0], "palette() 必须是副本");
        assertNotSame(palette, spec.palette());
        assertEquals(spec.render(5L, 7L), spec.render(5L, 7L));
        assertEquals(2 + 4, spec.render(5L, 7L).length(), "首尾各 2 个乱码");
        assertEquals(0xFF, spec.colorAt(0, 5, 100L) >>> 24, "alpha 恒不透明");

        TitleSpec plain = TitleSpec.of("p", "普通", TitleStyle.STATIC, new int[]{0xFFFFFF}, 0, 0, List.of());
        assertEquals("普通", plain.render(1L, 1L));
        assertFalse(plain.style().animated());
        assertTrue(spec.style().animated());
    }
}
