package com.vanillawhitelist.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vanillawhitelist.net.UiActionPayload;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.List;

/** 客户端公会富界面：信息 / 成员 / 银行 / 任务。 */
public final class GuildScreen extends Screen {

    private enum View {
        INFO("信息"), MEMBERS("成员"), BANK("银行"), TASK("任务");

        private final String label;

        View(String label) {
            this.label = label;
        }
    }

    private static final int BG = 0xE6101014;
    private static final int PANEL = 0xF017171C;
    private static final int PANEL_ALT = 0xF01D1D24;
    private static final int BORDER = 0xFF3A3A46;
    private static final int TEXT = 0xFFE8E8EC;
    private static final int MUTED = 0xFF9A9AA6;
    private static final int ACCENT = 0xFF55D6FF;
    private static final int GREEN = 0xFF66DD77;
    private static final int GOLD = 0xFFFFCC44;
    private static final int RED = 0xFFFF6B6B;
    private static final int PANEL_TOP = 96;

    private JsonObject data = new JsonObject();
    private boolean hasGuild;
    private String guildName = "";
    private String guildTag = "";
    private int level;
    private long experience;
    private long expInLevel;
    private long expForNext;
    private int levelMax = 10;
    private double levelProgress;
    private int bankRows;
    private String leader = "";
    private String leaderName = "";
    private String rank = "";
    private long contribution;
    private int memberCount;
    private int onlineCount;
    private long bankUsed;
    private long bankCapacity;
    private JsonArray members = new JsonArray();
    private JsonArray bank = new JsonArray();
    private JsonArray buffs = new JsonArray();
    private int taskProgress;
    private int taskTarget = 64;
    private boolean taskClaimed;
    private int taskRewardXp = 500;
    private int taskRewardContribution = 50;
    private View view = View.INFO;
    private int page;

    private final int[][] tabRects = new int[4][];
    private final List<int[]> bankRects = new ArrayList<>();
    private final List<String> bankIds = new ArrayList<>();
    private int[] claimRect;
    private int[] depositRect;
    private int[] prevRect;
    private int[] nextRect;

    public GuildScreen(String json) {
        super(Component.literal("公会"));
        update(json);
    }

    public void update(String json) {
        try {
            data = JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException e) {
            return;
        }
        hasGuild = bool(data, "has_guild", false);
        guildName = str(data, "name", "");
        guildTag = str(data, "tag", "");
        level = (int) number(data, "level", 0);
        experience = number(data, "experience", 0);
        expInLevel = number(data, "exp_in_level", 0);
        expForNext = number(data, "exp_for_next", 5000);
        levelMax = (int) number(data, "level_max", 10);
        levelProgress = Math.max(0.0, Math.min(1.0, number(data, "level_progress", 0)));
        bankRows = (int) number(data, "bank_rows", 0);
        leader = str(data, "leader", "");
        leaderName = str(data, "leader_name", "");
        rank = str(data, "rank", "");
        contribution = number(data, "contribution", 0);
        memberCount = (int) number(data, "member_count", 0);
        onlineCount = (int) number(data, "online_count", 0);
        bankUsed = number(data, "bank_used", 0);
        bankCapacity = number(data, "bank_capacity", 0);
        members = array(data, "members");
        bank = array(data, "bank");
        buffs = array(data, "buffs");
        JsonObject task = data.has("task") && data.get("task").isJsonObject()
                ? data.getAsJsonObject("task") : new JsonObject();
        taskProgress = (int) number(task, "progress", 0);
        taskTarget = (int) number(task, "target", 64);
        taskClaimed = bool(task, "claimed", false);
        taskRewardXp = (int) number(task, "reward_xp", 500);
        taskRewardContribution = (int) number(task, "reward_contribution", 50);
        page = Math.max(0, Math.min(page, pageCount() - 1));
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        bankRects.clear();
        bankIds.clear();
        depositRect = null;
        claimRect = null;
        graphics.fill(0, 0, width, height, BG);

        graphics.drawString(font, "公会", 20, 14, TEXT, false);
        if (hasGuild) {
            graphics.drawString(font, guildName + " [" + guildTag + "]", 20, 30, GOLD, false);
            graphics.drawString(font, "Lv." + level, 210, 30, ACCENT, false);
            graphics.drawString(font, "成员 " + onlineCount + "/" + memberCount,
                    width - 230, 14, MUTED, false);
            graphics.drawString(font, "银行 " + bankUsed + "/" + bankCapacity,
                    width - 230, 30, MUTED, false);
            drawBar(graphics, 20, 44, width - 40, 5, levelProgress, ACCENT);
            graphics.drawString(font, expForNext <= 0 ? "已满级"
                            : expInLevel + " / " + expForNext + " EXP",
                    20, 52, MUTED, false);
        } else {
            graphics.drawString(font, "尚未加入公会", 20, 30, MUTED, false);
        }

        int tabW = Math.min(100, Math.max(62, (width - 44) / 4));
        for (int i = 0; i < 4; i++) {
            int x = 20 + i * (tabW + 4);
            int y = 66;
            tabRects[i] = new int[]{x, y, tabW, 22};
            boolean active = i == view.ordinal();
            graphics.fill(x, y, x + tabW, y + 22, active ? 0xFF25313A : PANEL);
            graphics.fill(x, y + 21, x + tabW, y + 22, active ? ACCENT : BORDER);
            graphics.drawCenteredString(font, View.values()[i].label, x + tabW / 2, y + 7,
                    active ? ACCENT : MUTED);
        }

        int left = 16;
        int w = width - 32;
        int h = height - PANEL_TOP - 34;
        graphics.fill(left, PANEL_TOP, left + w, PANEL_TOP + h, PANEL);
        graphics.fill(left, PANEL_TOP, left + w, PANEL_TOP + 1, BORDER);
        graphics.fill(left, PANEL_TOP + h - 1, left + w, PANEL_TOP + h, BORDER);

        int x = left + 14;
        int y = PANEL_TOP + 14;
        if (!hasGuild) {
            graphics.drawString(font, "使用 /playertitle guild create <名字> <标签> 创建公会",
                    x, y, MUTED, false);
            graphics.drawString(font, "或 /playertitle guild join <公会名>（需先被邀请）",
                    x, y + 18, MUTED, false);
        } else {
            switch (view) {
                case INFO -> renderInfo(graphics, x, y, w - 28, h - 28);
                case MEMBERS -> renderMembers(graphics, x, y, w - 28, h - 28);
                case BANK -> renderBank(graphics, x, y, w - 28, h - 28, mouseX, mouseY);
                case TASK -> renderTask(graphics, x, y, w - 28, h - 28, mouseX, mouseY);
            }
        }

        String pageText = "第 " + (page + 1) + " / " + pageCount() + " 页";
        graphics.drawString(font, pageText, 20, height - 22, MUTED, false);
        int arrowY = height - 26;
        prevRect = new int[]{20 + font.width(pageText) + 16, arrowY, 18, 18};
        nextRect = new int[]{prevRect[0] + 24, arrowY, 18, 18};
        drawArrow(graphics, prevRect, page > 0, "‹");
        drawArrow(graphics, nextRect, page + 1 < pageCount(), "›");
        graphics.drawString(font, "滚轮翻页 · ESC 关闭", width - 150, height - 22, MUTED, false);
    }

    private void renderInfo(GuiGraphics g, int x, int y, int w, int h) {
        int half = (w - 12) / 2;
        card(g, x, y, half, 104);
        g.drawString(font, "公会等级", x + 10, y + 10, MUTED, false);
        g.drawString(font, "Lv." + level + " / " + levelMax, x + 10, y + 28, ACCENT, false);
        g.drawString(font, expForNext <= 0 ? "已满级" : expInLevel + " / " + expForNext + " EXP",
                x + 10, y + 46, MUTED, false);
        drawBar(g, x + 10, y + 62, half - 20, 8, levelProgress, ACCENT);
        g.drawString(font, "会长: " + (leaderName.isBlank() ? leader : leaderName),
                x + 10, y + 80, TEXT, false);

        int rx = x + half + 12;
        card(g, rx, y, half, 104);
        g.drawString(font, "你的成员信息", rx + 10, y + 10, MUTED, false);
        g.drawString(font, "职位: " + rank, rx + 10, y + 28, GOLD, false);
        g.drawString(font, "贡献: " + contribution, rx + 10, y + 46, TEXT, false);
        g.drawString(font, "银行: " + bankRows + " 行 / " + bankUsed + " 个物品",
                rx + 10, y + 64, MUTED, false);
        double usage = bankCapacity <= 0 ? 0 : Math.min(1.0, bankUsed / (double) bankCapacity);
        drawBar(g, rx + 10, y + 82, half - 20, 8, usage, GOLD);

        int by = y + 116;
        g.drawString(font, "公会 buff（每 30 秒续期）", x, by, MUTED, false);
        for (int i = 0; i < buffs.size() && i < 3; i++) {
            JsonObject buff = buffs.get(i).getAsJsonObject();
            int bx = x + i * (half / 1 + 12);
            if (i > 1) bx = x + (i - 2) * (half + 12);
            int row = by + 20 + (i / 2) * 44;
            int bw = half;
            card(g, bx, row, bw, 36);
            boolean active = bool(buff, "active", false);
            g.drawString(font, str(buff, "name", "?"), bx + 10, row + 8,
                    active ? GREEN : MUTED, false);
            g.drawString(font, active ? "已解锁" : "需要 " + number(buff, "required_level", 0) + " 级",
                    bx + 10, row + 21, active ? GREEN : MUTED, false);
        }
    }

    private void renderMembers(GuiGraphics g, int x, int y, int w, int h) {
        int perPage = 10;
        int from = page * perPage;
        long maxContribution = 1L;
        for (var element : members) {
            maxContribution = Math.max(maxContribution, number(element.getAsJsonObject(), "contribution", 0));
        }
        g.drawString(font, "成员", x, y, MUTED, false);
        g.drawString(font, "职位", x + w - 270, y, MUTED, false);
        g.drawString(font, "贡献", x + w - 170, y, MUTED, false);
        g.drawString(font, "状态", x + w - 80, y, MUTED, false);
        for (int i = 0; i < perPage && from + i < members.size(); i++) {
            JsonObject m = members.get(from + i).getAsJsonObject();
            int yy = y + 18 + i * 30;
            card(g, x, yy, w, 26);
            boolean online = bool(m, "online", false);
            g.fill(x + 10, yy + 10, x + 16, yy + 16, online ? GREEN : 0xFF50505A);
            g.drawString(font, str(m, "name", "?"), x + 22, yy + 9, TEXT, false);
            String rankText = str(m, "rank", "");
            int rankColor = "会长".equals(rankText) ? GOLD : ("副会长".equals(rankText) ? ACCENT : MUTED);
            g.drawString(font, rankText, x + w - 270, yy + 9, rankColor, false);
            long c = number(m, "contribution", 0);
            g.drawString(font, String.valueOf(c), x + w - 170, yy + 9, MUTED, false);
            g.drawString(font, online ? "在线" : "离线", x + w - 80, yy + 9, online ? GREEN : MUTED, false);
            int barW = 120;
            drawBar(g, x + w - 170, yy + 20, barW, 3, c / (double) maxContribution, GOLD);
        }
        if (members.isEmpty()) {
            g.drawString(font, "暂无成员", x, y + 20, MUTED, false);
        }
    }

    private void renderBank(GuiGraphics g, int x, int y, int w, int h, int mouseX, int mouseY) {
        double usage = bankCapacity <= 0 ? 0 : Math.min(1.0, bankUsed / (double) bankCapacity);
        g.drawString(font, "银行占用 " + bankUsed + " / " + bankCapacity, x, y, MUTED, false);
        drawBar(g, x, y + 14, Math.min(320, w - 160), 7, usage, GOLD);
        int dx = x + w - 130;
        depositRect = new int[]{dx, y, 120, 22};
        boolean hover = mouseX >= dx && mouseX < dx + 120 && mouseY >= y && mouseY < y + 22;
        g.fill(dx, y, dx + 120, y + 22, hover ? 0xFF2E3F4C : 0xFF25313A);
        g.fill(dx, y + 21, dx + 120, y + 22, ACCENT);
        g.drawCenteredString(font, "存入主手", dx + 60, y + 7, ACCENT);

        int perPage = 20;
        int from = page * perPage;
        int cols = 5;
        int cardW = Math.min(150, (w - 16) / cols);
        int cardH = 64;
        for (int i = 0; i < perPage && from + i < bank.size(); i++) {
            JsonObject entry = bank.get(from + i).getAsJsonObject();
            int col = i % cols;
            int row = i / cols;
            int bx = x + col * (cardW + 6);
            int by = y + 34 + row * (cardH + 6);
            card(g, bx, by, cardW, cardH);
            Item item = itemOf(str(entry, "item", ""));
            ItemStack stack = new ItemStack(item);
            g.renderItem(stack, bx + 8, by + 8);
            g.drawString(font, itemName(entry), bx + 34, by + 10, TEXT, false);
            g.drawString(font, "× " + number(entry, "amount", 0), bx + 34, by + 28, GOLD, false);
            g.drawString(font, "点击取出 64", bx + 8, by + 48, MUTED, false);
            bankRects.add(new int[]{bx, by, cardW, cardH});
            bankIds.add(str(entry, "item", ""));
        }
        if (bank.isEmpty()) {
            g.drawString(font, "银行为空，把物品拿在主手点“存入主手”", x, y + 48, MUTED, false);
        }
    }

    private void renderTask(GuiGraphics g, int x, int y, int w, int h, int mouseX, int mouseY) {
        card(g, x, y, Math.min(560, w), 170);
        g.drawString(font, "每日捐献任务", x + 14, y + 12, TEXT, false);
        g.drawString(font, "进度 " + taskProgress + " / " + taskTarget, x + 14, y + 36, MUTED, false);
        int barW = Math.min(520, w - 60);
        drawBar(g, x + 14, y + 54, barW, 10, taskTarget <= 0 ? 0 : taskProgress / (double) taskTarget,
                taskClaimed ? GREEN : GOLD);
        g.drawString(font, "奖励", x + 14, y + 76, MUTED, false);
        chip(g, x + 14, y + 92, "+" + taskRewardXp + " 公会经验", ACCENT);
        chip(g, x + 154, y + 92, "+" + taskRewardContribution + " 个人贡献", GOLD);
        g.drawString(font, "把物品拿在主手执行 /playertitle guild contribute",
                x + 14, y + 126, MUTED, false);
        if (taskClaimed) {
            g.drawString(font, "今日已领取", x + 14, y + 146, MUTED, false);
            return;
        }
        boolean ready = taskProgress >= taskTarget;
        claimRect = new int[]{x + 14, y + 140, 120, 24};
        boolean hover = mouseX >= claimRect[0] && mouseX < claimRect[0] + 120
                && mouseY >= claimRect[1] && mouseY < claimRect[1] + 24;
        g.fill(claimRect[0], claimRect[1], claimRect[0] + 120, claimRect[1] + 24,
                hover ? 0xFF2E3F4C : 0xFF25313A);
        g.fill(claimRect[0], claimRect[1] + 23, claimRect[0] + 120, claimRect[1] + 24,
                ready ? ACCENT : BORDER);
        g.drawCenteredString(font, ready ? "领取" : "未完成", claimRect[0] + 60, claimRect[1] + 8,
                ready ? ACCENT : MUTED);
    }

    private void card(GuiGraphics g, int x, int y, int w, int h) {
        g.fill(x, y, x + w, y + h, PANEL_ALT);
        g.fill(x, y, x + w, y + 1, BORDER);
        g.fill(x, y + h - 1, x + w, y + h, BORDER);
        g.fill(x, y, x + 1, y + h, BORDER);
        g.fill(x + w - 1, y, x + w, y + h, BORDER);
    }

    private void chip(GuiGraphics g, int x, int y, String text, int color) {
        int w = font.width(text) + 16;
        g.fill(x, y, x + w, y + 18, 0xFF1B2A33);
        g.fill(x, y + 17, x + w, y + 18, color);
        g.drawString(font, text, x + 8, y + 5, color, false);
    }

    private void drawBar(GuiGraphics g, int x, int y, int w, int h, double progress, int color) {
        g.fill(x, y, x + w, y + h, 0xFF2A2A33);
        int fill = (int) Math.round(w * Math.max(0.0, Math.min(1.0, progress)));
        if (fill > 0) g.fill(x, y, x + fill, y + h, color);
    }

    private void drawArrow(GuiGraphics g, int[] rect, boolean enabled, String text) {
        g.fill(rect[0], rect[1], rect[0] + rect[2], rect[1] + rect[3], enabled ? PANEL_ALT : PANEL);
        g.drawCenteredString(font, text, rect[0] + rect[2] / 2, rect[1] + 5, enabled ? TEXT : 0xFF50505A);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontal, double vertical) {
        if (vertical > 0) page--;
        else if (vertical < 0) page++;
        page = Math.max(0, Math.min(page, pageCount() - 1));
        return true;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (event.button() != 0) return false;
        double mx = event.x();
        double my = event.y();
        for (int i = 0; i < tabRects.length; i++) {
            if (inside(tabRects[i], mx, my)) {
                view = View.values()[i];
                page = 0;
                return true;
            }
        }
        if (depositRect != null && inside(depositRect, mx, my)) {
            sendAction("guild_deposit", "");
            return true;
        }
        for (int i = 0; i < bankRects.size(); i++) {
            if (inside(bankRects.get(i), mx, my)) {
                sendAction("guild_withdraw", bankIds.get(i), 64);
                return true;
            }
        }
        if (claimRect != null && inside(claimRect, mx, my)) {
            if (!taskClaimed && taskProgress >= taskTarget) {
                sendAction("guild_claim", "");
            }
            return true;
        }
        if (inside(prevRect, mx, my)) {
            page = Math.max(0, page - 1);
            return true;
        }
        if (inside(nextRect, mx, my)) {
            page = Math.min(pageCount() - 1, page + 1);
            return true;
        }
        return false;
    }

    private static boolean inside(int[] rect, double x, double y) {
        return rect != null && x >= rect[0] && x < rect[0] + rect[2]
                && y >= rect[1] && y < rect[1] + rect[3];
    }

    private void sendAction(String action, String id) {
        sendAction(action, id, 0);
    }

    private void sendAction(String action, String id, int amount) {
        if (!ClientPlayNetworking.canSend(UiActionPayload.TYPE)) return;
        JsonObject payload = new JsonObject();
        payload.addProperty("action", action);
        payload.addProperty("id", id);
        if (amount > 0) payload.addProperty("amount", amount);
        ClientPlayNetworking.send(new UiActionPayload(payload.toString()));
    }

    private int pageCount() {
        int perPage = view == View.MEMBERS ? 10 : (view == View.BANK ? 20 : 1);
        int size = view == View.MEMBERS ? members.size() : (view == View.BANK ? bank.size() : 1);
        return Math.max(1, (size + perPage - 1) / perPage);
    }

    private static Item itemOf(String itemId) {
        Identifier id = Identifier.tryParse(itemId == null ? "" : itemId);
        Item item = id == null ? null : BuiltInRegistries.ITEM.getValue(id);
        return item == null || item == Items.AIR ? Items.PAPER : item;
    }

    private static String itemName(JsonObject entry) {
        String key = str(entry, "name_key", "");
        if (!key.isBlank()) {
            String translated = Component.translatable(key).getString();
            if (!translated.equals(key) && !translated.isBlank()) return translated;
        }
        String raw = str(entry, "item", "?");
        int colon = raw.indexOf(':');
        return colon >= 0 ? raw.substring(colon + 1) : raw;
    }

    private static JsonArray array(JsonObject object, String key) {
        return object != null && object.has(key) && object.get(key).isJsonArray()
                ? object.getAsJsonArray(key) : new JsonArray();
    }

    private static String str(JsonObject object, String key, String fallback) {
        return object != null && object.has(key) && !object.get(key).isJsonNull()
                ? object.get(key).getAsString() : fallback;
    }

    private static long number(JsonObject object, String key, long fallback) {
        try {
            return object != null && object.has(key) ? object.get(key).getAsLong() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static boolean bool(JsonObject object, String key, boolean fallback) {
        try {
            return object != null && object.has(key) ? object.get(key).getAsBoolean() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
