package com.vanillawhitelist.title.logic;

import java.util.Locale;
import java.util.Map;

/**
 * 物品需求（用于矿物价商店 / 成就商店）。
 *
 * <p>文本写法：{@code "minecraft:iron_ingot*9999"}。数量必须在 1..{@link #MAX_COUNT}，
 * itemId 必须是合法的资源位置（命名空间:路径）。</p>
 */
public final class ItemRequirement {
    /** 单条需求允许的最大数量。 */
    public static final int MAX_COUNT = 1_000_000;
    public static final int MIN_COUNT = 1;

    private static final String NAMESPACED = "[a-z0-9_.-]+:[a-z0-9_./-]+";
    private static final String BARE = "[a-z0-9_./-]+";

    private final String itemId;
    private final int count;

    private ItemRequirement(String itemId, int count) {
        this.itemId = itemId;
        this.count = count;
    }

    /**
     * 构造并校验。
     *
     * @throws IllegalArgumentException itemId 非法或数量越界时
     */
    public static ItemRequirement of(String itemId, int count) {
        return new ItemRequirement(normalizeId(itemId), checkCount(count));
    }

    /**
     * 解析 {@code "minecraft:iron_ingot*9999"}。
     *
     * <p>也接受不带 {@code *count} 的形式（默认 1），方便配置里写单物品需求。</p>
     *
     * @throws IllegalArgumentException text 为 null/空白、段数异常、id 非法、数量越界时
     */
    public static ItemRequirement parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("物品需求文本不能为 null");
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("物品需求文本不能为空");
        }
        String idPart;
        String countPart;
        int star = trimmed.indexOf('*');
        if (star < 0) {
            idPart = trimmed;
            countPart = "1";
        } else {
            idPart = trimmed.substring(0, star).trim();
            countPart = trimmed.substring(star + 1).trim();
            if (countPart.indexOf('*') >= 0) {
                throw new IllegalArgumentException("物品需求只能有一个 '*' 分隔符: " + text);
            }
        }
        int count;
        try {
            count = Integer.parseInt(countPart);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("物品数量不是整数: " + countPart, e);
        }
        return of(idPart, count);
    }

    /**
     * 从 JSON 对象读取：{@code {"item":"minecraft:iron_ingot","count":9999}}。
     *
     * @throws IllegalArgumentException 字段缺失或非法时
     */
    public static ItemRequirement fromJson(Map<String, Object> json) {
        if (json == null) {
            throw new IllegalArgumentException("物品需求对象不能为 null");
        }
        String item = MiniJson.getString(json, "item", null);
        if (item == null) {
            item = MiniJson.getString(json, "id", null);
        }
        if (item == null) {
            throw new IllegalArgumentException("物品需求缺少 'item' 字段");
        }
        int count = MiniJson.getInt(json, "count", 1);
        return of(item, count);
    }

    public String itemId() {
        return itemId;
    }

    public int count() {
        return count;
    }

    /** 回写配置用的文本形式。 */
    public String asText() {
        return itemId + "*" + count;
    }

    /** 文本形式（不带数量），用于只关心物品本体的展示。 */
    public String asItemText() {
        return itemId;
    }

    /** 两份需求是否同一物品（用于合并）。 */
    public boolean sameItem(ItemRequirement other) {
        return other != null && itemId.equals(other.itemId);
    }

    @Override
    public String toString() {
        return asText();
    }

    /**
     * 归一化并校验物品 id。
     *
     * <p>只裁掉首尾空白并补默认命名空间，<b>不做大小写折叠</b>：资源位置（ResourceLocation）
     * 本身只允许小写，{@code "Minecraft:Stone"} 这种大小写混写属于配置错误，应当直接报错，
     * 而不是悄悄改成另一个 id 再拿去查物品（静默归一化会掩盖拼写错误，也会让
     * {@link #asText()} 回写出的内容与配置原文不一致）。</p>
     *
     * @throws IllegalArgumentException 为 null / 空白 / 含大写字母 / 非 ResourceLocation 形式时
     */
    private static String normalizeId(String itemId) {
        if (itemId == null) {
            throw new IllegalArgumentException("物品 id 不能为 null");
        }
        String id = itemId.trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("物品 id 不能为空");
        }
        if (!id.equals(id.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("非法的物品 id（必须全小写）: " + itemId);
        }
        if (!id.contains(":")) {
            id = "minecraft:" + id;
        }
        if (!id.matches(NAMESPACED)) {
            throw new IllegalArgumentException("非法的物品 id: " + itemId);
        }
        String path = id.substring(id.indexOf(':') + 1);
        if (!path.matches(BARE)) {
            throw new IllegalArgumentException("非法的物品 id 路径: " + itemId);
        }
        return id;
    }

    private static int checkCount(int count) {
        if (count < MIN_COUNT) {
            throw new IllegalArgumentException("物品数量必须 >= " + MIN_COUNT + "，实际: " + count);
        }
        if (count > MAX_COUNT) {
            throw new IllegalArgumentException("物品数量不能超过 " + MAX_COUNT + "，实际: " + count);
        }
        return count;
    }
}
