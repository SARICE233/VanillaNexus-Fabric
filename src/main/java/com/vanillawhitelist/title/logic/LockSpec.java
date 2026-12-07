package com.vanillawhitelist.title.logic;

/**
 * 控制台特权锁（fuzhu / pain）。
 *
 * <p>规则来自需求：只有控制台（{@code console == true}）才能下发，
 * 且角色只能是 {@code fuzhu} 或 {@code pain}；玩家侧无法触发，防止普通玩家伪造特权。</p>
 */
public final class LockSpec {
    /** 辅助特权。 */
    public static final String ROLE_FUZHU = "fuzhu";
    /** 痛苦/惩罚特权。 */
    public static final String ROLE_PAIN = "pain";

    /** 玩家名最大长度。 */
    public static final int MAX_PLAYER_LENGTH = 32;

    private final String role;
    private final String player;
    private final boolean console;

    private LockSpec(String role, String player, boolean console) {
        this.role = role;
        this.player = player;
        this.console = console;
    }

    /**
     * 解析一次锁操作。
     *
     * @param console 是否来自控制台；必须为 true
     * @param role    角色，只能是 fuzhu / pain（大小写不敏感）
     * @param player  目标玩家名
     * @return 合法锁
     * @throws IllegalArgumentException console 为 false、role 非法、player 非法时
     */
    public static LockSpec parse(boolean console, String role, String player) {
        if (!console) {
            throw new IllegalArgumentException("拒绝：只有控制台可以下发 fuzhu/pain 锁");
        }
        String cleanRole = normalizeRole(role);
        String cleanPlayer = validatePlayer(player);
        return new LockSpec(cleanRole, cleanPlayer, true);
    }

    /**
     * 字符串形式的 console 参数（"true"/"console" 视为真）。
     *
     * @throws IllegalArgumentException console 不是可识别的真值，或 role/player 非法时
     */
    public static LockSpec parse(String console, String role, String player) {
        if (console == null) {
            throw new IllegalArgumentException("console 参数不能为 null");
        }
        String key = console.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"true".equals(key) && !"console".equals(key)) {
            throw new IllegalArgumentException("拒绝：console 必须为 true，实际: " + console);
        }
        return parse(true, role, player);
    }

    public String role() {
        return role;
    }

    public String player() {
        return player;
    }

    public boolean console() {
        return console;
    }

    public boolean isFuzhu() {
        return ROLE_FUZHU.equals(role);
    }

    public boolean isPain() {
        return ROLE_PAIN.equals(role);
    }

    /** 是否允许该玩家执行 /title lock 之外的写操作。 */
    public boolean canGrant() {
        return console && (isFuzhu() || isPain());
    }

    @Override
    public String toString() {
        return "lock(" + role + "," + player + ",console=" + console + ")";
    }

    private static String normalizeRole(String role) {
        if (role == null) {
            throw new IllegalArgumentException("角色不能为 null");
        }
        String key = role.trim().toLowerCase(java.util.Locale.ROOT);
        if (ROLE_FUZHU.equals(key) || ROLE_PAIN.equals(key)) {
            return key;
        }
        throw new IllegalArgumentException("角色只能是 fuzhu 或 pain，实际: " + role);
    }

    private static String validatePlayer(String player) {
        if (player == null) {
            throw new IllegalArgumentException("玩家名不能为 null");
        }
        // 先按原串检查控制字符：trim() 会吃掉首尾 <= U+0020 的字符，
        // 若先 trim 再检查，"\u0000Steve" 会被静默清洗而不是被拒绝。
        for (int i = 0; i < player.length(); i++) {
            if (Character.isISOControl(player.charAt(i))) {
                throw new IllegalArgumentException("玩家名不能包含控制字符（位置 " + i + "）");
            }
        }
        String trimmed = player.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("玩家名不能为空");
        }
        if (trimmed.length() > MAX_PLAYER_LENGTH) {
            throw new IllegalArgumentException("玩家名不能超过 " + MAX_PLAYER_LENGTH + " 个字符，实际: " + trimmed.length());
        }
        return trimmed;
    }
}
