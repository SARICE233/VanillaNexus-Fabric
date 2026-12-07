package com.vanillawhitelist.title.logic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link MiniJson} 的严格解析测试（含越界/尾随内容/重复键等失败路径）。 */
class MiniJsonTest {

    @Test
    @DisplayName("解析基本对象与数组")
    void parsesBasics() {
        Map<String, Object> obj = MiniJson.parseObject("{\"id\":\"vip\",\"n\":3,\"ok\":true,\"list\":[1,2]}");
        assertEquals("vip", obj.get("id"));
        assertEquals(3L, obj.get("n"));
        assertEquals(Boolean.TRUE, obj.get("ok"));
        assertEquals(List.of(1L, 2L), obj.get("list"));
    }

    @Test
    @DisplayName("整数越界必须报错，不能静默降级为 double")
    void rejectsIntegerOverflow() {
        // 99999999999999999999 超出 long 范围：旧实现会退化成 1.0E20，这里必须直接拒绝。
        assertThrows(MiniJson.ParseException.class, () -> MiniJson.parseObject("{\"a\":99999999999999999999}"));
        assertThrows(MiniJson.ParseException.class, () -> MiniJson.parseObject("{\"a\":9223372036854775808}"));
        assertThrows(MiniJson.ParseException.class, () -> MiniJson.parseObject("{\"a\":1e999}"));
        assertInstanceOf(Long.class, MiniJson.parseObject("{\"a\":9223372036854775807}").get("a"));
        assertInstanceOf(Double.class, MiniJson.parseObject("{\"a\":1.5e3}").get("a"));
        assertEquals(1500.0, MiniJson.parseObject("{\"a\":1.5e3}").get("a"));
    }

    @Test
    @DisplayName("尾随内容 / 重复键 / 裸控制字符被拒绝")
    void rejectsMalformed() {
        assertThrows(MiniJson.ParseException.class, () -> MiniJson.parseObject("{} {}"));
        assertThrows(MiniJson.ParseException.class, () -> MiniJson.parseObject("{\"a\":1,\"a\":2}"));
        assertThrows(MiniJson.ParseException.class, () -> MiniJson.parseObject("{\"a\":\"x\u0001y\"}"));
        assertThrows(MiniJson.ParseException.class, () -> MiniJson.parseObject(""));
        assertThrows(MiniJson.ParseException.class, () -> MiniJson.parseObject("{\"a\":}"));
        assertThrows(MiniJson.ParseException.class, () -> MiniJson.parseObject("[1,2]"));
    }

    @Test
    @DisplayName("取字段时类型不符要报错")
    void typedAccessors() {
        Map<String, Object> obj = MiniJson.parseObject("{\"n\":3,\"s\":\"x\",\"d\":1.5}");
        assertEquals(3L, MiniJson.getLong(obj, "n", -1L));
        assertEquals(7L, MiniJson.getLong(obj, "missing", 7L));
        assertEquals("x", MiniJson.getString(obj, "s", null));
        assertThrows(MiniJson.ParseException.class, () -> MiniJson.getLong(obj, "d", 0L));
        assertThrows(MiniJson.ParseException.class, () -> MiniJson.requireString(obj, "missing"));
        assertThrows(MiniJson.ParseException.class, () -> MiniJson.requireString(obj, "n"));
        assertTrue(MiniJson.write(obj).contains("\"n\":3"));
    }
}
