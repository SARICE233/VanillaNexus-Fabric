package com.vanillawhitelist.title.logic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link ItemRequirement} 的解析、数量边界与非法 id 测试。 */
class ItemRequirementTest {

    @Test
    @DisplayName("解析 'minecraft:iron_ingot*9999'")
    void parsesNormalForm() {
        ItemRequirement req = ItemRequirement.parse("minecraft:iron_ingot*9999");
        assertEquals("minecraft:iron_ingot", req.itemId());
        assertEquals(9999, req.count());
        assertEquals("minecraft:iron_ingot*9999", req.asText());
        assertEquals("minecraft:iron_ingot*9999", req.toString());
    }

    @Test
    @DisplayName("数量边界：1 与 1000000 合法，0 / 负数 / 1000001 被拒绝")
    void countBoundaries() {
        assertEquals(1, ItemRequirement.parse("minecraft:stone*1").count());
        assertEquals(ItemRequirement.MAX_COUNT,
                ItemRequirement.parse("minecraft:stone*" + ItemRequirement.MAX_COUNT).count());
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("minecraft:stone*0"));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("minecraft:stone*-3"));
        assertThrows(IllegalArgumentException.class,
                () -> ItemRequirement.parse("minecraft:stone*" + (ItemRequirement.MAX_COUNT + 1)));
        assertThrows(IllegalArgumentException.class,
                () -> ItemRequirement.of("minecraft:stone", 0));
        assertThrows(IllegalArgumentException.class,
                () -> ItemRequirement.of("minecraft:stone", ItemRequirement.MAX_COUNT + 1));
    }

    @Test
    @DisplayName("省略数量时默认为 1，省略命名空间时补 minecraft:")
    void defaults() {
        ItemRequirement req = ItemRequirement.parse("diamond");
        assertEquals("minecraft:diamond", req.itemId());
        assertEquals(1, req.count());
    }

    @Test
    @DisplayName("非法 itemId 被拒绝")
    void invalidItemIds() {
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse(null));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse(""));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("   "));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("minecraft:*5"));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("*5"));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse(":iron_ingot*5"));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("minecraft:Iron Ingot*5"));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("iron ingot*5"));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("minecraft:iron_ingot*5*6"));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("minecraft:iron_ingot*abc"));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("minecraft:iron_ingot*"));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.of(null, 1));
    }

    @Test
    @DisplayName("大小写混写的 itemId 被拒绝，不做静默小写折叠")
    void rejectsMixedCaseItemId() {
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("Minecraft:Stone*1"));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("minecraft:Iron_Ingot*1"));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.parse("IRON_INGOT*1"));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.of("STONE", 1));
        // 全小写仍然照常工作，且回写文本与配置原文一致
        ItemRequirement req = ItemRequirement.parse("  iron_ingot * 3 ");
        assertEquals("minecraft:iron_ingot*3", req.asText());
        assertEquals("minecraft:iron_ingot", req.asItemText());
    }

    @Test
    @DisplayName("fromJson 读取 item/count，缺 item 时报错")
    void fromJson() {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("item", "minecraft:gold_ingot");
        json.put("count", 12L);
        ItemRequirement req = ItemRequirement.fromJson(json);
        assertEquals("minecraft:gold_ingot", req.itemId());
        assertEquals(12, req.count());

        Map<String, Object> missing = new LinkedHashMap<>();
        missing.put("count", 1L);
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.fromJson(missing));
        assertThrows(IllegalArgumentException.class, () -> ItemRequirement.fromJson(null));
    }

    @Test
    @DisplayName("sameItem 只比较物品 id")
    void sameItem() {
        assertTrue(ItemRequirement.parse("minecraft:stone*1").sameItem(ItemRequirement.parse("stone*64")));
        assertTrue(!ItemRequirement.parse("stone*1").sameItem(ItemRequirement.parse("dirt*1")));
        assertTrue(!ItemRequirement.parse("stone*1").sameItem(null));
    }
}
