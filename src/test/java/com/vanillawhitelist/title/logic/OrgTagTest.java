package com.vanillawhitelist.title.logic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link OrgTag} 的 [组织-玩家] 组合、中文支持与截断测试。 */
class OrgTagTest {

    @Test
    @DisplayName("生成 [组织-玩家]，支持中文")
    void composesChinese() {
        OrgTag tag = OrgTag.compose("星辰", "Steve");
        assertEquals("[星辰-Steve]", tag.text());
        assertEquals("星辰", tag.org());
        assertEquals("Steve", tag.player());

        assertEquals("[深渊议会-旅人甲]", OrgTag.compose("深渊议会", "旅人甲").text());
    }

    @Test
    @DisplayName("超长组合按 32 char 截断")
    void truncatesToMaxLength() {
        String org = "很长很长的组织名称ABCDEFGHIJ";
        String player = "很长很长的玩家名称1234567890";
        OrgTag tag = OrgTag.compose(org, player);
        assertEquals(OrgTag.MAX_LENGTH, tag.text().length());
        assertTrue(tag.text().startsWith("["));
        assertTrue(OrgTag.MAX_LENGTH == 32, "MAX_LENGTH 必须为 32");
    }

    @Test
    @DisplayName("空 / null / 控制字符 / 方括号被拒绝")
    void rejectsInvalidParts() {
        assertThrows(IllegalArgumentException.class, () -> OrgTag.compose(null, "Steve"));
        assertThrows(IllegalArgumentException.class, () -> OrgTag.compose("星辰", null));
        assertThrows(IllegalArgumentException.class, () -> OrgTag.compose("", "Steve"));
        assertThrows(IllegalArgumentException.class, () -> OrgTag.compose("星辰", "   "));
        assertThrows(IllegalArgumentException.class, () -> OrgTag.compose("星\n辰", "Steve"));
        assertThrows(IllegalArgumentException.class, () -> OrgTag.compose("星辰", "Ste\u0000ve"));
        assertThrows(IllegalArgumentException.class, () -> OrgTag.compose("[星辰]", "Steve"));
        assertThrows(IllegalArgumentException.class, () -> OrgTag.compose("星辰", "Ste]ve"));
    }

    @Test
    @DisplayName("超长组成部分按上限裁剪而不是报错")
    void truncatesLongPartInsteadOfRejecting() {
        // 规格：超 32 截断。单段超过 MAX_PART_LENGTH 时先裁剪，再由 compose 截到 MAX_LENGTH，
        // 因此这里断言"不抛异常且长度受限"，而不是断言抛 IllegalArgumentException。
        String org = "x".repeat(OrgTag.MAX_PART_LENGTH + 20);
        OrgTag tag = OrgTag.compose(org, "Steve");
        assertTrue(tag.text().length() <= OrgTag.MAX_LENGTH, "组合结果不得超过 32 char");
        assertEquals(OrgTag.MAX_PART_LENGTH, tag.org().length(), "组织名按 MAX_PART_LENGTH 裁剪");

        // 两个超长中文段：仍不得越界，且以 '[' 开头
        OrgTag cjk = OrgTag.compose("组织".repeat(40), "玩家".repeat(40));
        assertTrue(cjk.text().length() <= OrgTag.MAX_LENGTH);
        assertTrue(cjk.text().startsWith("["));
    }

    @Test
    @DisplayName("截断后仍保留首尾方括号，可被 parse 还原")
    void truncatedTextStaysParseable() {
        OrgTag tag = OrgTag.compose("a".repeat(40), "b".repeat(40));
        assertEquals(OrgTag.MAX_LENGTH, tag.text().length());
        assertTrue(tag.text().endsWith("]"), "截断不得吃掉结尾的 ']': " + tag.text());
        OrgTag reparsed = OrgTag.parse(tag.text());
        assertEquals(tag.text(), reparsed.text());

        OrgTag cjk = OrgTag.compose("组织".repeat(40), "玩家".repeat(40));
        assertEquals(cjk.text(), OrgTag.parse(cjk.text()).text());
        assertTrue(cjk.text().length() <= OrgTag.MAX_LENGTH);
    }

    @Test
    @DisplayName("恰好 32 char 的组合不触发截断")
    void exactlyMaxLengthIsNotTruncated() {
        // "[" + 24 + "-" + 5 + "]" = 32
        OrgTag tag = OrgTag.compose("o".repeat(OrgTag.MAX_PART_LENGTH), "p".repeat(5));
        assertEquals(OrgTag.MAX_LENGTH, tag.text().length());
        assertEquals("[", tag.text().substring(0, 1));
        assertEquals("]", tag.text().substring(OrgTag.MAX_LENGTH - 1));
    }

    @Test
    @DisplayName("parse 往返，非法文本被拒绝")
    void parseRoundTrip() {
        OrgTag tag = OrgTag.compose("星辰", "Steve");
        assertEquals(tag.text(), OrgTag.parse(tag.text()).text());
        assertThrows(IllegalArgumentException.class, () -> OrgTag.parse(null));
        assertThrows(IllegalArgumentException.class, () -> OrgTag.parse("abc"));
        assertThrows(IllegalArgumentException.class, () -> OrgTag.parse("[abc]"));
        assertThrows(IllegalArgumentException.class, () -> OrgTag.parse("[-Steve]"));
        assertThrows(IllegalArgumentException.class, () -> OrgTag.parse("[星辰-]"));
    }
}
