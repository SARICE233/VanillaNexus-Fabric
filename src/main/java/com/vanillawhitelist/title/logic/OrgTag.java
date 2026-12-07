package com.vanillawhitelist.title.logic;

/**
 * 组织称号：{@code [组织-玩家]}。
 *
 * <p>移植自 guild 插件：组织名与玩家名都允许中文，拒绝空串与控制字符，
 * 组合结果超过 {@link #MAX_LENGTH} 个 char 时按码点安全截断。</p>
 */
public final class OrgTag {
    /** 组合结果最大长度（char）。 */
    public static final int MAX_LENGTH = 32;
    /** 单个组成部分最大长度（char），超出按此裁剪。 */
    public static final int MAX_PART_LENGTH = 24;

    private final String org;
    private final String player;
    private final String composed;

    private OrgTag(String org, String player, String composed) {
        this.org = org;
        this.player = player;
        this.composed = composed;
    }

    /**
     * 生成 {@code [组织-玩家]}。
     *
     * @param org    组织名（不允许 null/空白）
     * @param player 玩家名
     * @return 组合结果；超过 {@link #MAX_LENGTH} 时截断
     * @throws IllegalArgumentException 任一部分为 null/空白/含控制字符/含方括号时；超长按 {@link #MAX_LENGTH} 截断
     */
    public static OrgTag compose(String org, String player) {
        String cleanOrg = validatePart(org, "组织名");
        String cleanPlayer = validatePart(player, "玩家名");
        String composed = "[" + cleanOrg + "-" + cleanPlayer + "]";
        if (composed.length() > MAX_LENGTH) {
            composed = truncateComposed(composed, MAX_LENGTH);
        }
        return new OrgTag(cleanOrg, cleanPlayer, composed);
    }

    /** 组合后的完整称号文本。 */
    public String text() {
        return composed;
    }

    public String org() {
        return org;
    }

    public String player() {
        return player;
    }

    /** 解析已有的 {@code [组织-玩家]} 文本；不合法时抛异常。 */
    public static OrgTag parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("组织称号文本不能为 null");
        }
        String trimmed = text.trim();
        if (trimmed.length() < 3 || trimmed.charAt(0) != '[' || trimmed.charAt(trimmed.length() - 1) != ']') {
            throw new IllegalArgumentException("组织称号必须形如 '[组织-玩家]': " + text);
        }
        String inner = trimmed.substring(1, trimmed.length() - 1);
        int dash = inner.indexOf('-');
        if (dash <= 0 || dash >= inner.length() - 1) {
            throw new IllegalArgumentException("组织称号缺少 '-' 分隔或某一部分为空: " + text);
        }
        return compose(inner.substring(0, dash), inner.substring(dash + 1));
    }

    @Override
    public String toString() {
        return composed;
    }

    private static String validatePart(String value, String label) {
        if (value == null) {
            throw new IllegalArgumentException(label + "不能为 null");
        }
        // 先按原串检查控制字符/方括号：trim() 会顺带吃掉首尾 <= U+0020 的字符，
        // 若先 trim 再检查，像 "\u0001org" 这种输入会被静默清洗而不是被拒绝。
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c)) {
                throw new IllegalArgumentException(label + "不能包含控制字符（位置 " + i + "）");
            }
            if (c == '[' || c == ']') {
                throw new IllegalArgumentException(label + "不能包含方括号: " + value);
            }
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(label + "不能为空");
        }
        // 长度不在这里拒绝：规格要求"超过上限时截断"而不是报错，
        // 因此超长部分先按单段上限裁剪，最终再由 compose() 统一截到 MAX_LENGTH。
        if (trimmed.length() > MAX_PART_LENGTH) {
            return truncate(trimmed, MAX_PART_LENGTH);
        }
        return trimmed;
    }

    /**
     * 组合结果超长时的截断：保留首尾方括号，只裁中间部分。
     *
     * <p>直接按长度硬切会把结尾的 {@code ']'} 切掉，导致 {@link #compose} 的产物
     * 无法再被 {@link #parse} 还原（parse 要求首尾方括号）。这里留出最后一格给 {@code ']'}，
     * 因此截断结果始终是长度不超过 {@code max} 的合法 {@code [组织-玩家]}。</p>
     */
    private static String truncateComposed(String composed, int max) {
        if (composed.length() <= max) {
            return composed;
        }
        int cut = max - 1;
        if (cut > 0 && Character.isHighSurrogate(composed.charAt(cut - 1))) {
            cut--;
        }
        return composed.substring(0, cut) + "]";
    }

    /** 按 UTF-16 char 截断，避免把代理对劈成两半。 */
    private static String truncate(String value, int max) {
        if (value.length() <= max) {
            return value;
        }
        int cut = max;
        if (cut > 0 && Character.isHighSurrogate(value.charAt(cut - 1))) {
            cut--;
        }
        return value.substring(0, cut);
    }
}
