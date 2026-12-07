package com.vanillawhitelist.title;

import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 公会容器 GUI：没有客户端富界面时的兜底。
 * 信息 / 成员 / 银行 / 任务四页，任务页点击即可领取。
 */
public final class GuildGui {

    private static final Logger LOGGER = LoggerFactory.getLogger("vanillawhitelist");
    private static final int TAB_COUNT = 9;
    private static final int PAGE_SIZE = 45;
    private static final Map<UUID, State> STATES = new ConcurrentHashMap<>();

    private enum View {
        INFO, MEMBERS, BANK, TASK
    }

    private static final class State {
        private View view = View.INFO;
        private int page;
    }

    private GuildGui() {
    }

    public static boolean open(ServerPlayer player) {
        if (player == null) return false;
        try {
            State state = STATES.computeIfAbsent(player.getUUID(), id -> new State());
            player.openMenu(new SimpleMenuProvider(
                    (syncId, inv, p) -> new GuildMenu(syncId, inv, player, state),
                    Component.literal("公会")));
            return true;
        } catch (RuntimeException e) {
            LOGGER.debug("[guild] 打开公会 GUI 失败: {}", e.toString());
            return false;
        }
    }

    private static final class GuildMenu extends ChestMenu {
        private final SimpleContainer container;
        private final ServerPlayer player;
        private final State state;

        private GuildMenu(int syncId, Inventory inventory, ServerPlayer player, State state) {
            super(MenuType.GENERIC_9x6, syncId, inventory, new SimpleContainer(54), 6);
            this.container = (SimpleContainer) this.getContainer();
            this.player = player;
            this.state = state;
            render();
        }

        @Override
        public void clicked(int slotId, int button, ClickType clickType, Player clicker) {
            if (slotId < 0 || slotId >= 54) {
                super.clicked(slotId, button, clickType, clicker);
                return;
            }
            if (slotId < TAB_COUNT) {
                if (slotId < View.values().length) {
                    state.view = View.values()[slotId];
                    state.page = 0;
                    render();
                    broadcastChanges();
                }
                return;
            }
            if (slotId == 7) {
                if (state.page > 0) state.page--;
                render();
                broadcastChanges();
                return;
            }
            if (slotId == 8) {
                if (state.page + 1 < pageCount()) state.page++;
                render();
                broadcastChanges();
                return;
            }
            if (state.view == View.TASK && slotId == TAB_COUNT) {
                String result = GuildService.claimTask(player);
                player.sendSystemMessage(Component.literal("[公会] " + result)
                        .withStyle(result.startsWith("任务完成") ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
                render();
                broadcastChanges();
                return;
            }
            if (state.view == View.BANK) {
                GuildService.Guild guild = GuildService.guildOfPlayer(player.getUUID());
                if (guild == null) return;
                if (slotId == 4) {
                    String result = GuildService.depositHand(player);
                    player.sendSystemMessage(Component.literal("[公会] " + result)
                            .withStyle(result.startsWith("已") ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
                    render();
                    broadcastChanges();
                    return;
                }
                if (slotId >= TAB_COUNT) {
                    List<Map.Entry<String, Long>> entries = bankEntries(guild);
                    int index = state.page * PAGE_SIZE + (slotId - TAB_COUNT);
                    if (index >= 0 && index < entries.size()) {
                        String result = GuildService.withdrawItem(player, entries.get(index).getKey(), 64);
                        player.sendSystemMessage(Component.literal("[公会] " + result)
                                .withStyle(result.startsWith("已") ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
                        render();
                        broadcastChanges();
                    }
                }
            }
        }

        @Override
        public ItemStack quickMoveStack(Player player, int index) {
            return ItemStack.EMPTY;
        }

        @Override
        public boolean stillValid(Player player) {
            return player != null && player.isAlive();
        }

        @Override
        public void removed(Player player) {
            STATES.remove(this.player.getUUID());
            super.removed(player);
        }

        private int pageCount() {
            GuildService.Guild guild = GuildService.guildOfPlayer(player.getUUID());
            if (guild == null) return 1;
            int size = switch (state.view) {
                case MEMBERS -> GuildService.membersOf(guild.id()).size();
                case BANK -> GuildService.bankOf(guild.id()).size();
                default -> 1;
            };
            return Math.max(1, (size + PAGE_SIZE - 1) / PAGE_SIZE);
        }

        private void render() {
            for (int i = 0; i < 54; i++) container.setItem(i, ItemStack.EMPTY);
            tab(0, Items.WRITABLE_BOOK, "信息");
            tab(1, Items.PLAYER_HEAD, "成员");
            tab(2, Items.CHEST, "银行");
            tab(3, Items.PAPER, "任务");
            GuildService.Guild guild = GuildService.guildOfPlayer(player.getUUID());
            GuildService.GuildMember member = GuildService.memberOfPlayer(player.getUUID());
            if (guild == null || member == null) {
                container.setItem(TAB_COUNT, icon(Items.BARRIER, "未加入公会", List.of(
                        lore("使用 /playertitle guild create <名字> <标签>"),
                        lore("或 /playertitle guild join <公会名>")), false));
                return;
            }
            if (state.page > 0) {
                container.setItem(7, icon(Items.ARROW, "上一页", List.of(lore("第 " + state.page + " 页")), false));
            }
            if (state.page + 1 < pageCount()) {
                container.setItem(8, icon(Items.ARROW, "下一页", List.of(lore("第 " + (state.page + 2) + " 页")), false));
            }
            switch (state.view) {
                case INFO -> renderInfo(guild, member);
                case MEMBERS -> renderMembers(guild);
                case BANK -> renderBank(guild);
                case TASK -> renderTask(guild);
            }
        }

        private void tab(int slot, Item item, String name) {
            boolean active = slot == state.view.ordinal();
            container.setItem(slot, icon(item, name,
                    List.of(lore(active ? "当前页" : "点击切换")), active));
        }

        private void renderInfo(GuildService.Guild guild, GuildService.GuildMember member) {
            long expInLevel = Math.max(0L, guild.experience()
                    - (long) (guild.level() - 1) * GuildService.LEVEL_EXP);
            long expForNext = guild.level() >= GuildService.MAX_LEVEL ? 0L : GuildService.LEVEL_EXP;
            double progress = expForNext <= 0L ? 1.0 : expInLevel / (double) expForNext;
            int filled = (int) Math.round(progress * 10);
            container.setItem(TAB_COUNT, icon(Items.EXPERIENCE_BOTTLE,
                    "Lv." + guild.level() + " / " + GuildService.MAX_LEVEL, List.of(
                            lore(expForNext <= 0L ? "已满级" : expInLevel + " / " + expForNext + " 经验"),
                            lore("经验条见右侧玻璃板")), guild.level() >= GuildService.MAX_LEVEL));
            for (int i = 0; i < 10; i++) {
                boolean on = i < filled;
                container.setItem(TAB_COUNT + 1 + i, icon(
                        on ? Items.LIME_STAINED_GLASS_PANE : Items.GRAY_STAINED_GLASS_PANE,
                        "经验 " + (i + 1), List.of(lore(on ? "已达成" : "未达成")), false));
            }
            container.setItem(TAB_COUNT + 11, icon(Items.WRITABLE_BOOK, guild.name() + " [" + guild.tag() + "]", List.of(
                    lore("会长: " + guild.leaderUuid()),
                    lore("银行: " + guild.bankRows() + " 行"),
                    lore("你的职位: " + GuildService.rankLabel(member.rank())),
                    lore("你的贡献: " + member.contribution())), false));
            container.setItem(TAB_COUNT + 12, icon(Items.BREWING_STAND, "公会 buff", List.of(
                    lore("2 级速度 I"),
                    lore("3 级急迫 I"),
                    lore("5 级抗性 I"),
                    lore("每 30 秒续期")), guild.level() >= 2));
        }

        private void renderMembers(GuildService.Guild guild) {
            List<GuildService.GuildMember> members = GuildService.membersOf(guild.id());
            int from = state.page * PAGE_SIZE;
            for (int i = from; i < members.size() && i < from + PAGE_SIZE; i++) {
                GuildService.GuildMember m = members.get(i);
                boolean online = false;
                try {
                    var server = player.level().getServer();
                    online = server != null && server.getPlayerList()
                            .getPlayer(UUID.fromString(m.playerUuid())) != null;
                } catch (RuntimeException ignored) {
                }
                container.setItem(TAB_COUNT + (i - from), icon(Items.PLAYER_HEAD, m.playerName(), List.of(
                        lore("职位: " + GuildService.rankLabel(m.rank())),
                        lore("贡献: " + m.contribution()),
                        lore(online ? "在线" : "离线")), online));
            }
        }

        private void renderBank(GuildService.Guild guild) {
            List<Map.Entry<String, Long>> entries = bankEntries(guild);
            container.setItem(4, icon(Items.CHEST, "存入主手", List.of(
                    lore("把要存入的物品拿在主手"),
                    lore("点击存入全部")), false));
            int from = state.page * PAGE_SIZE;
            for (int i = from; i < entries.size() && i < from + PAGE_SIZE; i++) {
                Map.Entry<String, Long> entry = entries.get(i);
                Item item = itemOf(entry.getKey());
                container.setItem(TAB_COUNT + (i - from), icon(item,
                        displayName(entry.getKey()).getString(), List.of(
                                lore("数量: " + entry.getValue()),
                                lore("点击取出 64 个")), false));
            }
            if (entries.isEmpty()) {
                container.setItem(TAB_COUNT, icon(Items.BARRIER, "银行为空", List.of(
                        lore("把物品拿在主手点“存入主手”")), false));
            }
        }

        private List<Map.Entry<String, Long>> bankEntries(GuildService.Guild guild) {
            return new ArrayList<>(GuildService.bankOf(guild.id()).entrySet());
        }

        private void renderTask(GuildService.Guild guild) {
            GuildService.Task task = GuildService.taskOf(guild.id(), player.getUUID());
            List<Component> lore = new ArrayList<>();
            lore.add(lore("进度: " + task.progress() + " / " + task.target()));
            lore.add(lore("奖励: +" + GuildService.TASK_REWARD_XP + " 公会经验"));
            lore.add(lore("      +" + GuildService.TASK_REWARD_CONTRIBUTION + " 个人贡献"));
            if (task.claimed()) {
                lore.add(lore("今日已领取"));
            } else if (task.progress() >= task.target()) {
                lore.add(lore("点击领取"));
            } else {
                lore.add(lore("把物品拿在主手执行 /playertitle guild contribute"));
            }
            container.setItem(TAB_COUNT, icon(Items.WRITABLE_BOOK, "每日捐献任务", lore,
                    !task.claimed() && task.progress() >= task.target()));
        }

        private Item itemOf(String itemId) {
            Identifier id = Identifier.tryParse(itemId);
            Item item = id == null ? null : BuiltInRegistries.ITEM.getValue(id);
            return item == null || item == Items.AIR ? Items.PAPER : item;
        }

        private Component displayName(String itemId) {
            Identifier id = Identifier.tryParse(itemId);
            Item item = id == null ? null : BuiltInRegistries.ITEM.getValue(id);
            if (item == null || item == Items.AIR) return Component.literal(itemId);
            return Component.translatable(item.getDescriptionId());
        }

        private ItemStack icon(Item item, String name, List<Component> loreLines, boolean glint) {
            ItemStack stack = new ItemStack(item);
            stack.set(DataComponents.CUSTOM_NAME, Component.literal(name).withStyle(ChatFormatting.GOLD));
            if (!loreLines.isEmpty()) {
                stack.set(DataComponents.LORE, new ItemLore(loreLines));
            }
            if (glint) {
                stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
            }
            return stack;
        }

        private Component lore(String text) {
            return Component.literal(text).withStyle(ChatFormatting.GRAY);
        }
    }
}
