package com.vanillawhitelist.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vanillawhitelist.net.UiActionPayload;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 客户端富 GUI。所有数据由服务端快照下发，所有动作回传服务端校验；
 * 没有安装本模组/未握手时，服务端会自动改用原版容器 GUI。
 */
public final class TitleScreen extends Screen {

    private enum View {
        WAREHOUSE("仓库"), MINERAL("矿物商店"), ACHIEVEMENT("成就商店"), GUILD("组织");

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

    private JsonObject data = new JsonObject();
    private JsonArray titles = new JsonArray();
    private String playerName = "";
    private String selected = "";
    private long achievements;
    private View view = View.WAREHOUSE;
    private int page;
    private int selectedIndex;

    private final List<int[]> rowRects = new ArrayList<>();
    private final List<Integer> rowIndices = new ArrayList<>();
    private final int[][] tabRects = new int[4][];
    private int[] actionRect;
    private int[] prevRect;
    private int[] nextRect;

    public TitleScreen(String json) {
        super(Component.literal("称号"));
        update(json);
    }

    public void update(String json) {
        try {
            data = JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException e) {
            return;
        }
        titles = data.has("titles") && data.get("titles").isJsonArray()
                ? data.getAsJsonArray("titles") : new JsonArray();
        playerName = str(data, "player", "");
        selected = str(data, "selected", "");
        achievements = number(data, "achievements", 0L);
        page = Math.max(0, Math.min(page, pageCount() - 1));
        selectedIndex = Math.max(0, Math.min(selectedIndex, Math.max(0, filtered().size() - 1)));
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        // 自己绘制半透明底，不调用原版菜单背景
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        rowRects.clear();
        rowIndices.clear();
        int w = width;
        int h = height;
        graphics.fill(0, 0, w, h, BG);

        graphics.drawString(font, "称号", 20, 16, TEXT, false);
        graphics.drawString(font, "玩家: " + playerName, 20, 30, MUTED, false);
        graphics.drawString(font, "可见成就: " + achievements, w - 130, 16, MUTED, false);

        int tabW = Math.min(100, Math.max(62, (w - 44) / 4));
        for (int i = 0; i < 4; i++) {
            int x = 20 + i * (tabW + 4);
            int y = 48;
            tabRects[i] = new int[]{x, y, tabW, 22};
            boolean active = i == view.ordinal();
            graphics.fill(x, y, x + tabW, y + 22, active ? 0xFF25313A : PANEL);
            graphics.fill(x, y + 21, x + tabW, y + 22, active ? ACCENT : BORDER);
            graphics.drawCenteredString(font, View.values()[i].label, x + tabW / 2, y + 7,
                    active ? ACCENT : MUTED);
        }

        int top = 80;
        int listW = Math.max(150, Math.min(240, w / 2 - 16));
        int listH = h - top - 34;
        graphics.fill(16, top, 16 + listW, top + listH, PANEL);
        graphics.fill(16, top, 17 + listW, top + 1, BORDER);
        graphics.fill(16, top + listH - 1, 16 + listW, top + listH, BORDER);

        List<JsonObject> entries = filtered();
        int perPage = Math.max(1, (listH - 8) / 34);
        int pages = Math.max(1, (entries.size() + perPage - 1) / perPage);
        if (page >= pages) page = pages - 1;
        if (page < 0) page = 0;
        if (selectedIndex >= entries.size()) selectedIndex = Math.max(0, entries.size() - 1);

        int from = page * perPage;
        for (int i = 0; i < perPage && from + i < entries.size(); i++) {
            int index = from + i;
            JsonObject title = entries.get(index);
            int x = 18;
            int y = top + 4 + i * 34;
            int rw = listW - 4;
            boolean active = index == selectedIndex;
            graphics.fill(x, y, x + rw, y + 30, active ? 0xFF26313C : PANEL_ALT);
            if (active) {
                graphics.fill(x, y, x + 2, y + 30, ACCENT);
            }
            int color = colorOf(title);
            graphics.drawString(font, str(title, "name", str(title, "id", "?")), x + 7, y + 5, color, false);
            String status = owned(title) ? (id(title).equals(selected) ? "佩戴中" : "已解锁") : "未解锁";
            graphics.drawString(font, sourceLabel(str(title, "source", "custom")) + " · " + status,
                    x + 7, y + 17, owned(title) ? GREEN : MUTED, false);
            rowRects.add(new int[]{x, y, rw, 30});
            rowIndices.add(index);
        }

        if (entries.isEmpty()) {
            String empty = view == View.GUILD ? "组织页"
                    : (view == View.WAREHOUSE ? "还没有已解锁称号" : "暂无可用称号");
            graphics.drawString(font, empty, 26, top + 12, MUTED, false);
        }

        int detailX = 16 + listW + 12;
        int detailW = w - detailX - 16;
        graphics.fill(detailX, top, detailX + detailW, top + listH, PANEL);
        graphics.fill(detailX, top, detailX + detailW, top + 1, BORDER);
        graphics.fill(detailX, top + listH - 1, detailX + detailW, top + listH, BORDER);

        JsonObject current = entries.isEmpty() ? null : entries.get(selectedIndex);
        actionRect = null;
        if (view == View.GUILD) {
            int cx = detailX + 12;
            int cy = top + 12;
            graphics.drawString(font, "组织系统", cx, cy, TEXT, false);
            graphics.drawString(font, "使用 /playertitle guild 管理公会", cx, cy + 22, MUTED, false);
            graphics.drawString(font, "创建 / 邀请 / 晋升 / 捐献 / 银行 / 聊天", cx, cy + 40, MUTED, false);
            graphics.drawString(font, "组织前缀格式: [组织-玩家]", cx, cy + 58, MUTED, false);
            graphics.drawString(font, "公会等级与 buff 见 /playertitle guild info", cx, cy + 76, MUTED, false);
        } else if (current == null) {
            graphics.drawString(font, "左侧没有可选称号", detailX + 12, top + 12, MUTED, false);
        } else {
            int cx = detailX + 12;
            int cy = top + 12;
            int color = colorOf(current);
            graphics.drawString(font, str(current, "name", id(current)), cx, cy, color, false);
            graphics.drawString(font, "编号: " + id(current), cx, cy + 18, MUTED, false);
            graphics.drawString(font, "来源: " + sourceLabel(str(current, "source", "custom")),
                    cx, cy + 32, MUTED, false);
            String status;
            if (id(current).equals(selected)) status = "佩戴中";
            else if (owned(current)) status = "已解锁";
            else if (!bool(current, "enabled", true)) status = "已禁用";
            else status = "未解锁";
            graphics.drawString(font, "状态: " + status, cx, cy + 46,
                    status.equals("佩戴中") ? GREEN : (status.equals("未解锁") ? GOLD : MUTED), false);

            long need = number(current, "requirement_count", 0L);
            long contributed = number(current, "contributed", 0L);
            String req;
            if ("achievement".equalsIgnoreCase(str(current, "source", ""))) {
                req = "成就: " + achievements + " / " + need;
            } else {
                req = "已提交 " + contributed + " / " + need + " " + itemName(current);
            }
            graphics.drawString(font, req, cx, cy + 64, MUTED, false);

            if (bool(current, "enabled", true)) {
                String label;
                if (owned(current)) label = "佩戴";
                else if ("achievement".equalsIgnoreCase(str(current, "source", ""))) label = "兑换";
                else label = "提交并兑换";
                int bx = cx;
                int by = top + listH - 38;
                int bw = 120;
                actionRect = new int[]{bx, by, bw, 24};
                boolean hover = mouseX >= bx && mouseX < bx + bw && mouseY >= by && mouseY < by + 24;
                graphics.fill(bx, by, bx + bw, by + 24, hover ? 0xFF2E3F4C : 0xFF25313A);
                graphics.fill(bx, by + 23, bx + bw, by + 24, ACCENT);
                graphics.drawCenteredString(font, label, bx + bw / 2, by + 8, ACCENT);
            }
        }

        String pageText = "第 " + (page + 1) + " / " + pages + " 页";
        graphics.drawString(font, pageText, 20, h - 22, MUTED, false);
        int arrowY = h - 26;
        prevRect = new int[]{20 + font.width(pageText) + 16, arrowY, 18, 18};
        nextRect = new int[]{prevRect[0] + 24, arrowY, 18, 18};
        drawArrow(graphics, prevRect, page > 0, "‹");
        drawArrow(graphics, nextRect, page + 1 < pages, "›");
        graphics.drawString(font, "滚轮翻页 · ESC 关闭", w - 150, h - 22, MUTED, false);
    }

    private void drawArrow(GuiGraphics graphics, int[] rect, boolean enabled, String text) {
        int color = enabled ? TEXT : 0xFF50505A;
        graphics.fill(rect[0], rect[1], rect[0] + rect[2], rect[1] + rect[3], enabled ? PANEL_ALT : PANEL);
        graphics.drawCenteredString(font, text, rect[0] + rect[2] / 2, rect[1] + 5, color);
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
                selectedIndex = 0;
                return true;
            }
        }
        for (int i = 0; i < rowRects.size(); i++) {
            if (inside(rowRects.get(i), mx, my)) {
                selectedIndex = rowIndices.get(i);
                return true;
            }
        }
        if (actionRect != null && inside(actionRect, mx, my)) {
            JsonObject current = currentEntry();
            if (current != null) {
                sendAction(owned(current) ? "equip" : "unlock", id(current));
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
        if (!ClientPlayNetworking.canSend(UiActionPayload.TYPE)) return;
        JsonObject payload = new JsonObject();
        payload.addProperty("action", action);
        payload.addProperty("id", id);
        ClientPlayNetworking.send(new UiActionPayload(payload.toString()));
    }

    private List<JsonObject> filtered() {
        List<JsonObject> out = new ArrayList<>();
        if (view == View.GUILD) return out;
        for (JsonElement element : titles) {
            if (!element.isJsonObject()) continue;
            JsonObject title = element.getAsJsonObject();
            String source = str(title, "source", "custom");
            if (view == View.WAREHOUSE && !owned(title)) continue;
            if (view == View.MINERAL && !"mineral_shop".equalsIgnoreCase(source)) continue;
            if (view == View.ACHIEVEMENT && !"achievement".equalsIgnoreCase(source)) continue;
            out.add(title);
        }
        return out;
    }

    private JsonObject currentEntry() {
        List<JsonObject> entries = filtered();
        return entries.isEmpty() ? null : entries.get(Math.min(selectedIndex, entries.size() - 1));
    }

    private int pageCount() {
        int listH = height - 80 - 34;
        int perPage = Math.max(1, (listH - 8) / 34);
        return Math.max(1, (filtered().size() + perPage - 1) / perPage);
    }

    private static boolean owned(JsonObject title) {
        return bool(title, "owned", false);
    }

    private static String id(JsonObject title) {
        return str(title, "id", "");
    }

    private static int colorOf(JsonObject title) {
        String value = str(title, "color", "#FFFFFF");
        try {
            String hex = value.startsWith("#") ? value.substring(1) : value;
            return 0xFF000000 | Integer.parseInt(hex, 16);
        } catch (RuntimeException e) {
            return GOLD;
        }
    }

    private static String sourceLabel(String source) {
        return switch (source) {
            case "mineral_shop" -> "矿物商店";
            case "achievement" -> "成就商店";
            default -> "自定义";
        };
    }

    /** 优先用客户端语言翻译物品；缺失翻译时退回 id 路径。 */
    private static String itemName(JsonObject title) {
        String key = str(title, "requirement_key", "");
        if (!key.isBlank()) {
            String translated = Component.translatable(key).getString();
            if (!translated.equals(key) && !translated.isBlank()) return translated;
        }
        String raw = str(title, "requirement_item", "?");
        int colon = raw.indexOf(':');
        return colon >= 0 ? raw.substring(colon + 1) : raw;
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
