package com.vanillawhitelist.title;

import com.vanillawhitelist.title.logic.BuffSpec;
import com.vanillawhitelist.title.logic.ItemRequirement;
import com.vanillawhitelist.title.logic.MiniJson;
import com.vanillawhitelist.title.logic.TitleSpec;
import com.vanillawhitelist.title.logic.TitleStyle;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 出厂默认称号配置。
 *
 * <p>这里是「配置文件不存在时写出的内容」与「配置损坏时回退的内容」的唯一真相：
 * {@link TitleConfigLoader} 首次启动把它写到 config/vanillawhitelist-titles.json，
 * 仓库里的同内容模板也由 {@link #toJsonText()} 生成，二者必须一致
 * （{@code tools/selfcheck.mjs config} 会逐条校验）。</p>
 *
 * <p>5 个矿物商店称号的阈值是需求里写死的精确值，不允许在别处再复制一份：
 * 万磁王=铁锭 9999、闪耀的王老五=钻石 9999、WTU土豪金=金锭 9999、
 * 我有炼铜癖！=铜锭 9999、下界统御=下界合金碎片 999（故障风格，首尾乱码）。
 * 另有 3 个成就商店称号，requirement.count 表示所需可见成就数。</p>
 */
public final class TitleDefaults {

    /** 配置文件名（相对游戏目录的 config/）。 */
    public static final String FILE_NAME = "vanillawhitelist-titles.json";
    /** 矿物商店称号的来源标记。 */
    public static final String SOURCE_MINERAL_SHOP = "mineral_shop";
    /** 成就商店称号的来源标记。 */
    public static final String SOURCE_ACHIEVEMENT = "achievement";

    /** 万磁王：铁锭 9999。 */
    public static final String MAGNET_ID = "magnet_king";
    public static final String MAGNET_NAME = "万磁王";
    public static final String MAGNET_ITEM = "minecraft:iron_ingot";
    public static final int MAGNET_COUNT = 9999;

    /** 闪耀的王老五：钻石 9999。 */
    public static final String SHINING_ID = "shining_wanglaowu";
    public static final String SHINING_NAME = "闪耀的王老五";
    public static final String SHINING_ITEM = "minecraft:diamond";
    public static final int SHINING_COUNT = 9999;

    /** WTU土豪金：金锭 9999。 */
    public static final String WTU_GOLD_ID = "wtu_gold";
    public static final String WTU_GOLD_NAME = "WTU土豪金";
    public static final String WTU_GOLD_ITEM = "minecraft:gold_ingot";
    public static final int WTU_GOLD_COUNT = 9999;

    /** 我有炼铜癖！：铜锭 9999。 */
    public static final String COPPER_ID = "copper_fetish";
    public static final String COPPER_NAME = "我有炼铜癖！";
    public static final String COPPER_ITEM = "minecraft:copper_ingot";
    public static final int COPPER_COUNT = 9999;

    /** 下界统御：下界合金碎片 999，故障风格（首尾乱码）。 */
    public static final String NETHER_ID = "nether_lord";
    public static final String NETHER_NAME = "下界统御";
    public static final String NETHER_ITEM = "minecraft:netherite_scrap";
    public static final int NETHER_COUNT = 999;
    /** 下界统御首尾各加的乱码个数。 */
    public static final int NETHER_GLITCH_GLYPHS = 3;

    private TitleDefaults() {
    }

    /** 5 个矿物商店称号的 id（顺序即 GUI 里的展示顺序）。 */
    public static List<String> mineralShopIds() {
        return List.of(MAGNET_ID, SHINING_ID, WTU_GOLD_ID, COPPER_ID, NETHER_ID);
    }

    /** 出厂默认配置对象。 */
    public static TitleConfig defaults() {
        List<TitleConfig.Entry> entries = new ArrayList<>(8);
        entries.add(entry(MAGNET_ID, MAGNET_NAME, TitleStyle.GRADIENT, 24,
                new int[]{0xFFB71C1C, 0xFFFF5252, 0xFF7C4DFF},
                new BuffSpec[]{BuffSpec.of("minecraft:strength", 0, 600)},
                MAGNET_ITEM, MAGNET_COUNT, false, 0));
        entries.add(entry(SHINING_ID, SHINING_NAME, TitleStyle.WAVE, 30,
                new int[]{0xFF00E5FF, 0xFFB2EBF2, 0xFF00B0FF},
                new BuffSpec[]{BuffSpec.of("minecraft:speed", 0, 600)},
                SHINING_ITEM, SHINING_COUNT, false, 0));
        entries.add(entry(WTU_GOLD_ID, WTU_GOLD_NAME, TitleStyle.RAINBOW, 20,
                new int[]{0xFFFFD700, 0xFFFFF8E1, 0xFFFFAB00},
                new BuffSpec[]{BuffSpec.of("minecraft:haste", 1, 600)},
                WTU_GOLD_ITEM, WTU_GOLD_COUNT, false, 0));
        entries.add(entry(COPPER_ID, COPPER_NAME, TitleStyle.GRADIENT, 28,
                new int[]{0xFFD84315, 0xFFFFAB91, 0xFFBF360C},
                new BuffSpec[]{BuffSpec.of("minecraft:regeneration", 0, 400)},
                COPPER_ITEM, COPPER_COUNT, false, 0));
        entries.add(entry(NETHER_ID, NETHER_NAME, TitleStyle.GLITCH, 16,
                new int[]{0xFF8E24AA, 0xFFFF6D00, 0xFF212121},
                new BuffSpec[]{BuffSpec.of("minecraft:fire_resistance", 0, 1200)},
                NETHER_ITEM, NETHER_COUNT, true, NETHER_GLITCH_GLYPHS));
        entries.add(achievementEntry("novice", "初出茅庐", TitleStyle.GRADIENT, 22,
                new int[]{0xFF66BB6A, 0xFFB9F6CA, 0xFF00897B},
                new BuffSpec[]{BuffSpec.of("minecraft:speed", 0, 600)}, 10));
        entries.add(achievementEntry("explorer", "探险家", TitleStyle.WAVE, 26,
                new int[]{0xFF29B6F6, 0xFFB3E5FC, 0xFF0277BD},
                new BuffSpec[]{BuffSpec.of("minecraft:night_vision", 0, 600)}, 50));
        entries.add(achievementEntry("achievement_hunter", "成就猎人", TitleStyle.RAINBOW, 18,
                new int[]{0xFFFFD54F, 0xFFFFF8E1, 0xFFFF6F00},
                new BuffSpec[]{BuffSpec.of("minecraft:health_boost", 1, 600)}, 100));

        TitleConfig.Builder builder = TitleConfig.builder()
                .version(TitleConfig.CURRENT_VERSION)
                .titles(entries)
                .org(true, TitleConfig.DEFAULT_ORG_FORMAT, TitleConfig.MAX_ORG_MAX_LENGTH)
                .shop(true, TitleConfig.DEFAULT_WAREHOUSE_TITLE, TitleConfig.DEFAULT_MINERAL_SHOP_TITLE,
                        TitleConfig.DEFAULT_ACHIEVEMENT_SHOP_TITLE, TitleConfig.DEFAULT_SHOP_PAGE_SIZE,
                        TitleConfig.DEFAULT_SHOP_REFRESH_TICKS)
                .lock(true, true, TitleConfig.DEFAULT_FUZHU_DESCRIPTION,
                        true, TitleConfig.DEFAULT_PAIN_DESCRIPTION);
        for (TitleConfig.Entry e : entries) {
            builder.putThreshold(e.id(), e.requirement());
        }
        return builder.build();
    }

    /** 出厂默认配置的 JSON 结构。 */
    public static Map<String, Object> toJson() {
        return defaults().toJson();
    }

    /** 出厂默认配置的 JSON 文本（两空格缩进，末尾带换行；首次启动写盘用）。 */
    public static String toJsonText() {
        return MiniJson.writePretty(toJson()) + "\n";
    }

    /** 仓库模板与运行时写出必须逐字一致的说明文本（写进日志用）。 */
    public static String templateNote() {
        return "默认称号配置（" + FILE_NAME + "）由 TitleDefaults 生成，仓库模板同内容";
    }

    private static TitleConfig.Entry entry(String id, String display, TitleStyle style, int speed,
                                           int[] palette, BuffSpec[] buffs,
                                           String item, int count, boolean glitch, int glitchGlyphs) {
        List<BuffSpec> buffList = new ArrayList<>(buffs.length);
        for (BuffSpec buff : buffs) {
            buffList.add(buff);
        }
        TitleSpec spec = TitleSpec.of(id, display, style, palette, speed, glitchGlyphs, buffList);
        ItemRequirement requirement = ItemRequirement.of(item, count);
        return new TitleConfig.Entry(spec, display, SOURCE_MINERAL_SHOP, true, requirement, glitch);
    }

    private static TitleConfig.Entry achievementEntry(String id, String display, TitleStyle style, int speed,
                                                       int[] palette, BuffSpec[] buffs, int achievements) {
        List<BuffSpec> buffList = new ArrayList<>(buffs.length);
        for (BuffSpec buff : buffs) {
            buffList.add(buff);
        }
        TitleSpec spec = TitleSpec.of(id, display, style, palette, speed, 0, buffList);
        // 成就商店用 minecraft:air 作为哨兵物品，count 表示所需可见成就数
        ItemRequirement requirement = ItemRequirement.of("minecraft:air", achievements);
        return new TitleConfig.Entry(spec, display, SOURCE_ACHIEVEMENT, true, requirement, false);
    }
}
