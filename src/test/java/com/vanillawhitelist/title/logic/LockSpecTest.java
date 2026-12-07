package com.vanillawhitelist.title.logic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link LockSpec} 的控制台特权锁测试（含失败路径）。 */
class LockSpecTest {

    @Test
    @DisplayName("控制台可下发 fuzhu / pain")
    void consoleCanGrant() {
        LockSpec fuzhu = LockSpec.parse(true, "fuzhu", "Steve");
        assertEquals("fuzhu", fuzhu.role());
        assertEquals("Steve", fuzhu.player());
        assertTrue(fuzhu.console());
        assertTrue(fuzhu.isFuzhu());
        assertFalse(fuzhu.isPain());
        assertTrue(fuzhu.canGrant());

        LockSpec pain = LockSpec.parse(true, "pain", "Alex");
        assertTrue(pain.isPain());
        assertTrue(pain.canGrant());
    }

    @Test
    @DisplayName("角色大小写不敏感，前后空白被去掉")
    void roleNormalization() {
        assertEquals("fuzhu", LockSpec.parse(true, "  FUZHU  ", " Steve ").role());
        assertEquals("pain", LockSpec.parse(true, "Pain", "Alex").role());
        assertEquals("Steve", LockSpec.parse(true, "fuzhu", " Steve ").player());
    }

    @Test
    @DisplayName("非控制台一律拒绝")
    void rejectsNonConsole() {
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse(false, "fuzhu", "Steve"));
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse(false, "pain", "Steve"));
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse("false", "fuzhu", "Steve"));
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse("yes", "fuzhu", "Steve"));
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse((String) null, "fuzhu", "Steve"));
        // 注意：parse(boolean, ...) 的 console 是原始类型，传 (Boolean) null 会在拆箱时抛 NPE，
        // 那是 JVM 语义而不是本类的校验分支，因此这里不把 NPE 当作"拒绝"来断言。
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse(false, "pain", "Alex"));
    }

    @Test
    @DisplayName("非法角色被拒绝")
    void rejectsInvalidRole() {
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse(true, "admin", "Steve"));
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse(true, "player", "Steve"));
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse(true, "", "Steve"));
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse(true, null, "Steve"));
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse(true, "fuzhu;op", "Steve"));
    }

    @Test
    @DisplayName("非法玩家名被拒绝")
    void rejectsInvalidPlayer() {
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse(true, "fuzhu", null));
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse(true, "fuzhu", "   "));
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse(true, "fuzhu", "Ste\nve"));
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse(true, "fuzhu", "Ste\u0000ve"));
        assertThrows(IllegalArgumentException.class,
                () -> LockSpec.parse(true, "fuzhu", "x".repeat(LockSpec.MAX_PLAYER_LENGTH + 1)));
    }

    @Test
    @DisplayName("玩家名边界：恰好 32 char 合法，33 被拒绝")
    void playerLengthBoundary() {
        String max = "x".repeat(LockSpec.MAX_PLAYER_LENGTH);
        assertEquals(max, LockSpec.parse(true, "fuzhu", max).player());
        assertThrows(IllegalArgumentException.class,
                () -> LockSpec.parse(true, "fuzhu", "x".repeat(LockSpec.MAX_PLAYER_LENGTH + 1)));
    }

    @Test
    @DisplayName("字符串形式的 console 接受 'true' 与 'console'")
    void stringConsole() {
        assertTrue(LockSpec.parse("true", "fuzhu", "Steve").console());
        assertTrue(LockSpec.parse(" console ", "pain", "Alex").console());
        assertThrows(IllegalArgumentException.class, () -> LockSpec.parse("1", "fuzhu", "Steve"));
    }

    @Test
    @DisplayName("canGrant 与 toString 稳定")
    void canGrantAndToString() {
        LockSpec spec = LockSpec.parse(true, "pain", "Alex");
        assertTrue(spec.canGrant());
        assertEquals("lock(pain,Alex,console=true)", spec.toString());
        assertEquals("fuzhu", LockSpec.ROLE_FUZHU);
        assertEquals("pain", LockSpec.ROLE_PAIN);
    }
}
