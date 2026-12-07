package com.vanillawhitelist.title.logic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link BuffSpec} 的解析、等级/时长边界与非法输入测试。 */
class BuffSpecTest {

    @Test
    @DisplayName("解析 'minecraft:speed*2*600'")
    void parsesNormalForm() {
        BuffSpec buff = BuffSpec.parse("minecraft:speed*2*600");
        assertEquals("minecraft:speed", buff.effectId());
        assertEquals(2, buff.amplifier());
        assertEquals(600, buff.durationTicks());
        assertEquals("minecraft:speed*2*600", buff.asText());
        assertEquals(buff.asText(), buff.toString());
        assertTrue(buff.isVanilla());
        assertTrue(!BuffSpec.parse("custom:speed*0*20").isVanilla());
    }

    @Test
    @DisplayName("等级边界：0 与 255 合法，-1 与 256 被拒绝")
    void amplifierBoundaries() {
        assertEquals(0, BuffSpec.parse("speed*0*20").amplifier());
        assertEquals(BuffSpec.MAX_AMPLIFIER, BuffSpec.parse("speed*255*20").amplifier());
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse("speed*-1*20"));
        assertThrows(IllegalArgumentException.class,
                () -> BuffSpec.parse("speed*" + (BuffSpec.MAX_AMPLIFIER + 1) + "*20"));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.of("speed", -1, 20));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.of("speed", BuffSpec.MAX_AMPLIFIER + 1, 20));
    }

    @Test
    @DisplayName("时长边界：1 与 72000 合法，0 / 72001 / 负数被拒绝")
    void durationBoundaries() {
        assertEquals(1, BuffSpec.parse("speed*1*" + BuffSpec.MIN_DURATION).durationTicks());
        assertEquals(BuffSpec.MAX_DURATION,
                BuffSpec.parse("speed*1*" + BuffSpec.MAX_DURATION).durationTicks());
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse("speed*1*0"));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse("speed*1*-5"));
        assertThrows(IllegalArgumentException.class,
                () -> BuffSpec.parse("speed*1*" + (BuffSpec.MAX_DURATION + 1)));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.of("speed", 1, 0));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.of("speed", 1, BuffSpec.MAX_DURATION + 1));
    }

    @Test
    @DisplayName("段数 / 数字 / id 非法时抛 IllegalArgumentException")
    void rejectsMalformed() {
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse(null));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse(""));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse("speed*2"));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse("speed*2*600*7"));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse("speed*abc*600"));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse("speed*2*abc"));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse("speed*99999999999*600"));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse("*2*600"));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse("mine craft:speed*2*600"));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.of(null, 1, 20));
    }

    @Test
    @DisplayName("大小写混写的效果 id 被拒绝，不做静默小写折叠")
    void rejectsMixedCaseEffectId() {
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse("Minecraft:speed*2*600"));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.parse("SPEED*2*600"));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.of("Speed", 2, 600));
        // 省略命名空间时补 minecraft:，且首尾空白被裁掉
        BuffSpec buff = BuffSpec.parse("  speed * 2 * 600 ");
        assertEquals("minecraft:speed", buff.effectId());
        assertEquals("minecraft:speed*2*600", buff.asText());
    }

    @Test
    @DisplayName("fromJson 读取 effect/amplifier/duration 与缺省值")
    void fromJson() {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("effect", "minecraft:haste");
        json.put("amplifier", 1L);
        json.put("duration", 1200L);
        BuffSpec buff = BuffSpec.fromJson(json);
        assertEquals("minecraft:haste", buff.effectId());
        assertEquals(1, buff.amplifier());
        assertEquals(1200, buff.durationTicks());

        Map<String, Object> minimal = new LinkedHashMap<>();
        minimal.put("id", "speed");
        BuffSpec defaults = BuffSpec.fromJson(minimal);
        assertEquals("minecraft:speed", defaults.effectId());
        assertEquals(0, defaults.amplifier());
        assertEquals(600, defaults.durationTicks());

        assertThrows(IllegalArgumentException.class, () -> BuffSpec.fromJson(null));
        assertThrows(IllegalArgumentException.class, () -> BuffSpec.fromJson(new LinkedHashMap<>()));
    }
}
