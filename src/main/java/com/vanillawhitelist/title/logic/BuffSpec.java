package com.vanillawhitelist.title.logic;

import java.util.Locale;
import java.util.Map;

/**
 * 称号附带的药水效果（buff）。
 *
 * <p>文本写法：{@code "minecraft:speed*2*600"} = 效果 id * 等级(amplifier) * 持续 tick。
 * 配置里也可以写成对象 {@code {"effect":"speed","amplifier":2,"duration":600}}。</p>
 */
public final class BuffSpec {
    /** amplifier 上限（Minecraft 允许 0..255）。 */
    public static final int MAX_AMPLIFIER = 255;
    /** 持续时间上限：1 小时（72000 tick）。 */
    public static final int MAX_DURATION = 72000;
    /** 持续时间下限。 */
    public static final int MIN_DURATION = 1;

    private static final String ID_PATTERN = "[a-z0-9_.-]+:[a-z0-9_./-]+";
    private static final String BARE_PATTERN = "[a-z0-9_./-]+";

    private final String effectId;
    private final int amplifier;
    private final int durationTicks;

    private BuffSpec(String effectId, int amplifier, int durationTicks) {
        this.effectId = effectId;
        this.amplifier = amplifier;
        this.durationTicks = durationTicks;
    }

    /**
     * 构造并校验。
     *
     * @param effectId      效果 id，例如 {@code minecraft:speed}（省略命名空间时补 minecraft:）
     * @param amplifier     等级，0..{@link #MAX_AMPLIFIER}
     * @param durationTicks 持续 tick，{@link #MIN_DURATION}..{@link #MAX_DURATION}
     * @throws IllegalArgumentException 参数非法时
     */
    public static BuffSpec of(String effectId, int amplifier, int durationTicks) {
        return new BuffSpec(normalizeId(effectId), checkAmplifier(amplifier), checkDuration(durationTicks));
    }

    /**
     * 解析 {@code "id*amplifier*duration"} 文本。
     *
     * @throws IllegalArgumentException 段数不是 3、id 非法、数值非法时
     */
    public static BuffSpec parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("buff 文本不能为 null");
        }
        String[] parts = text.trim().split("\\*", -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException("buff 必须形如 'minecraft:speed*2*600'，实际: " + text);
        }
        int amplifier;
        int duration;
        try {
            amplifier = Integer.parseInt(parts[1].trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("buff 等级不是整数: " + parts[1], e);
        }
        try {
            duration = Integer.parseInt(parts[2].trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("buff 持续时间不是整数: " + parts[2], e);
        }
        return of(parts[0].trim(), amplifier, duration);
    }

    /**
     * 从 JSON 对象读取；对象缺失必填字段时抛异常。
     *
     * @throws IllegalArgumentException 字段缺失或非法时
     */
    public static BuffSpec fromJson(Map<String, Object> json) {
        if (json == null) {
            throw new IllegalArgumentException("buff 对象不能为 null");
        }
        String effect = MiniJson.getString(json, "effect", null);
        if (effect == null) {
            effect = MiniJson.getString(json, "id", null);
        }
        if (effect == null) {
            throw new IllegalArgumentException("buff 缺少 'effect' 字段");
        }
        int amplifier = MiniJson.getInt(json, "amplifier", 0);
        int duration = MiniJson.getInt(json, "duration", 600);
        return of(effect, amplifier, duration);
    }

    public String effectId() {
        return effectId;
    }

    public int amplifier() {
        return amplifier;
    }

    public int durationTicks() {
        return durationTicks;
    }

    /** 是否是 Minecraft 原版效果。 */
    public boolean isVanilla() {
        return effectId.startsWith("minecraft:");
    }

    /** 回写配置用的文本形式。 */
    public String asText() {
        return effectId + "*" + amplifier + "*" + durationTicks;
    }

    @Override
    public String toString() {
        return asText();
    }

    /**
     * 归一化并校验效果 id：只裁空白、补默认命名空间，不做大小写折叠
     * （资源位置只允许小写，大小写混写属于配置错误，应当报错而不是静默改写）。
     */
    private static String normalizeId(String effectId) {
        if (effectId == null) {
            throw new IllegalArgumentException("buff 效果 id 不能为 null");
        }
        String id = effectId.trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("buff 效果 id 不能为空");
        }
        if (!id.equals(id.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("非法的 buff 效果 id（必须全小写）: " + effectId);
        }
        if (!id.contains(":")) {
            id = "minecraft:" + id;
        }
        if (!id.matches(ID_PATTERN)) {
            throw new IllegalArgumentException("非法的 buff 效果 id: " + effectId);
        }
        if (!id.substring(id.indexOf(':') + 1).matches(BARE_PATTERN)) {
            throw new IllegalArgumentException("非法的 buff 效果路径: " + effectId);
        }
        return id;
    }

    private static int checkAmplifier(int amplifier) {
        if (amplifier < 0 || amplifier > MAX_AMPLIFIER) {
            throw new IllegalArgumentException("buff 等级必须在 0.." + MAX_AMPLIFIER + "，实际: " + amplifier);
        }
        return amplifier;
    }

    private static int checkDuration(int durationTicks) {
        if (durationTicks < MIN_DURATION || durationTicks > MAX_DURATION) {
            throw new IllegalArgumentException("buff 持续时间必须在 " + MIN_DURATION + ".." + MAX_DURATION + " tick，实际: " + durationTicks);
        }
        return durationTicks;
    }
}
