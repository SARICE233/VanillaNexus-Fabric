package com.vanillawhitelist.title;

import com.vanillawhitelist.PlayerTotals;
import com.vanillawhitelist.title.logic.ItemRequirement;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 称号 GUI：仓库 / 矿物商店 / 成就商店 / 组织。
 *
 * <p>本模组是纯服务端 mod，不能注册客户端 Screen，因此使用原版容器界面：
 * Mojmap 的 {@code ChestMenu}（等价 Yarn 的 {@code GenericContainerScreenHandler}）
 * 由 {@code SimpleMenuProvider} 打开，所有点击在服务端 {@link TileMenu#clicked}
 * 回调里处理。虚拟容器里的物品只是图标，玩家无法拿走，也无法通过 Shift 存入。</p>
 */
public final class TitleGui {

    private static final Logger LOGGER = LoggerFactory.getLogger("vanillawhitelist");
    private static final int PAGE_SIZE = 45;
    private static final int TAB_COUNT = 9;
    private static final Map<UUID, State> STATES = new ConcurrentHashMap<>();

    private enum View {
        WAREHOUSE, MINERAL, ACHIEVEMENT, GUILD
    }

    private static final class State {
        private View view = View.WAREHOUSE;
        private int page;
    }

    private TitleGui() {
    }

    /** 由主类在服务器启动时调用；重复调用安全。 */
    public static void install() {
        TitleHooks.setGuiOpener(TitleGui::open);
    }

    private static boolean open(ServerPlayer player) {
        TitleManager manager = TitleManager.get();
        if (manager == null || player == null) return false;
        try {
            State state = STATES.computeIfAbsent(player.getUUID(), id -> new State());
            player.openMenu(new SimpleMenuProvider(
                    (syncId, inv, p) -> new TileMenu(syncId, inv, player, manager, state),
                    Component.literal("称号 · 仓库 / 矿物商店 / 成就商店")));
            return true;
        } catch (RuntimeException e) {
            LOGGER.debug("[title] 打开称号 GUI 失败: {}", e.toString());
            return false;
        }
    }

    /** 原版容器菜单；图标槽位全部在服务端拦截。 */
    private static final class TileMenu extends ChestMenu {
        private final SimpleContainer container;
        private final ServerPlayer player;
        private final TitleManager manager;
        private final State state;

        private TileMenu(int syncId, Inventory inventory, ServerPlayer player,
                         TitleManager manager, State state) {
            super(MenuType.GENERIC_9x6, syncId, inventory, new SimpleContainer(54), 6);
            this.container = (SimpleContainer) this.getContainer();
            this.player = player;
            this.manager = manager;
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
                handleTab(slotId);
                return;
            }
            if (!(clicker instanceof ServerPlayer)) return;
            int index = state.page * PAGE_SIZE + (slotId - TAB_COUNT);
            switch (state.view) {
                case WAREHOUSE -> clickWarehouse(index);
                case MINERAL -> clickMineral(index);
                case ACHIEVEMENT -> clickAchievement(index);
                case GUILD -> player.sendSystemMessage(Component.literal("[称号] 组织功能请使用 /playertitle guild").withStyle(ChatFormatting.GRAY));
            }
            render();
            broadcastChanges();
        }

        @Override
        public ItemStack quickMoveStack(Player player, int index) {
            // 禁止 Shift 把玩家物品塞进虚拟容器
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

        private void handleTab(int slot) {
            View next = switch (slot) {
                case 0 -> View.WAREHOUSE;
                case 1 -> View.MINERAL;
                case 2 -> View.ACHIEVEMENT;
                case 3 -> View.GUILD;
                case 7 -> null;
                case 8 -> null;
                default -> null;
            };
            if (slot == 7) {
                if (state.page > 0) state.page--;
                render();
                broadcastChanges();
                return;
            }
            if (slot == 8) {
                if (state.page + 1 < pageCount()) state.page++;
                render();
                broadcastChanges();
                return;
            }
            if (next != null && next != state.view) {
                state.view = next;
                state.page = 0;
                render();
                broadcastChanges();
            }
        }

        private int pageCount() {
            int size = switch (state.view) {
                case WAREHOUSE -> manager.getOwned(player.getUUID()).size();
                case MINERAL -> mineralEntries().size();
                case ACHIEVEMENT -> achievementEntries().size();
                case GUILD -> 1;
            };
            return Math.max(1, (size + PAGE_SIZE - 1) / PAGE_SIZE);
        }

        private List<TitleConfig.Entry> mineralEntries() {
            return manager.config().titlesForSource(TitleDefaults.SOURCE_MINERAL_SHOP);
        }

        private List<TitleConfig.Entry> achievementEntries() {
            List<TitleConfig.Entry> out = new ArrayList<>();
            for (TitleConfig.Entry entry : manager.config().titles()) {
                if (entry != null && "achievement".equalsIgnoreCase(entry.source()) && entry.enabled()) {
                    out.add(entry);
                }
            }
            return out;
        }

        private void render() {
            for (int i = 0; i < 54; i++) container.setItem(i, ItemStack.EMPTY);
            tab(0, Items.CHEST, "仓库", "已解锁称号、佩戴与状态", state.view == View.WAREHOUSE);
            tab(1, Items.DIAMOND, "矿物商店", "提交矿物，兑换 5 个商店称号", state.view == View.MINERAL);
            tab(2, Items.NETHER_STAR, "成就商店", "用可见成就解锁", state.view == View.ACHIEVEMENT);
            tab(3, Items.WRITABLE_BOOK, "组织", "公会与组织前缀", state.view == View.GUILD);
            if (state.page > 0) {
                container.setItem(7, icon(Items.ARROW, "上一页", List.of(lore("第 " + state.page + " 页")), false));
            }
            if (state.page + 1 < pageCount()) {
                container.setItem(8, icon(Items.ARROW, "下一页", List.of(lore("第 " + (state.page + 2) + " 页")), false));
            }
            switch (state.view) {
                case WAREHOUSE -> renderWarehouse();
                case MINERAL -> renderMineral();
                case ACHIEVEMENT -> renderAchievement();
                case GUILD -> renderGuild();
            }
        }

        private void tab(int slot, Item item, String name, String desc, boolean selected) {
            container.setItem(slot, icon(item, name, List.of(lore(desc),
                    lore(selected ? "当前页" : "点击切换")), selected));
        }

        private void renderWarehouse() {
            List<TitleConfig.Entry> owned = new ArrayList<>();
            Set<String> ids = manager.getOwned(player.getUUID());
            for (String id : ids) {
                manager.config().findTitle(id).ifPresent(owned::add);
            }
            if (owned.isEmpty()) {
                container.setItem(TAB_COUNT, icon(Items.PAPER, "仓库为空", List.of(
                        lore("你还没有解锁任何称号"),
                        lore("去矿物商店提交矿物，或等待活动发放")), false));
                return;
            }
            String equipped = manager.getSelected(player.getUUID()).orElse("");
            int from = state.page * PAGE_SIZE;
            for (int i = from; i < owned.size() && i < from + PAGE_SIZE; i++) {
                TitleConfig.Entry entry = owned.get(i);
                boolean isEquipped = entry.id().equals(equipped);
                container.setItem(TAB_COUNT + (i - from), icon(Items.NAME_TAG, entry.displayName(), List.of(
                        lore("编号: " + entry.id()),
                        lore(isEquipped ? "状态: 佩戴中" : "状态: 已解锁"),
                        lore("点击佩戴")), isEquipped));
            }
        }

        private void renderMineral() {
            List<TitleConfig.Entry> entries = mineralEntries();
            if (entries.isEmpty()) {
                container.setItem(TAB_COUNT, icon(Items.PAPER, "矿物商店未配置", List.of(lore("检查称号配置")), false));
                return;
            }
            String equipped = manager.getSelected(player.getUUID()).orElse("");
            int from = state.page * PAGE_SIZE;
            for (int i = from; i < entries.size() && i < from + PAGE_SIZE; i++) {
                TitleConfig.Entry entry = entries.get(i);
                ItemRequirement requirement = entry.requirement();
                long contributed = manager.contribution(player.getUUID(), requirement.itemId());
                boolean owned = manager.isOwned(player.getUUID(), entry.id());
                boolean equippedNow = entry.id().equals(equipped);
                List<Component> lore = new ArrayList<>();
                lore.add(Component.literal("需求: ").append(displayName(requirement))
                        .append(" × " + requirement.count()).withStyle(ChatFormatting.GRAY));
                lore.add(lore("已提交: " + contributed + " / " + requirement.count()));
                if (owned) {
                    lore.add(lore(equippedNow ? "状态: 佩戴中" : "状态: 已解锁，点击佩戴"));
                } else if (contributed >= requirement.count()) {
                    lore.add(lore("已达标，点击兑换"));
                } else {
                    lore.add(lore("左键提交背包中的该矿物"));
                }
                ItemStack stack = icon(requirementItem(requirement), entry.displayName(), lore, owned);
                container.setItem(TAB_COUNT + (i - from), stack);
            }
        }

        private void clickWarehouse(int index) {
            List<TitleConfig.Entry> owned = new ArrayList<>();
            for (String id : manager.getOwned(player.getUUID())) {
                manager.config().findTitle(id).ifPresent(owned::add);
            }
            if (index < 0 || index >= owned.size()) return;
            TitleConfig.Entry entry = owned.get(index);
            if (manager.equip(player.getUUID(), entry.id())) {
                player.sendSystemMessage(Component.literal("[称号] 已佩戴: " + entry.displayName())
                        .withStyle(ChatFormatting.GREEN));
            } else {
                player.sendSystemMessage(Component.literal("[称号] 佩戴失败").withStyle(ChatFormatting.RED));
            }
        }

        private void clickMineral(int index) {
            List<TitleConfig.Entry> entries = mineralEntries();
            if (index < 0 || index >= entries.size()) return;
            TitleConfig.Entry entry = entries.get(index);
            if (manager.isOwned(player.getUUID(), entry.id())) {
                if (manager.equip(player.getUUID(), entry.id())) {
                    player.sendSystemMessage(Component.literal("[称号] 已佩戴: " + entry.displayName())
                            .withStyle(ChatFormatting.GREEN));
                }
                return;
            }
            ItemRequirement requirement = entry.requirement();
            long before = manager.contribution(player.getUUID(), requirement.itemId());
            if (before >= requirement.count()) {
                if (manager.unlock(player.getUUID(), entry.id())) {
                    manager.equip(player.getUUID(), entry.id());
                    player.sendSystemMessage(Component.literal("[称号] 兑换成功并已佩戴: " + entry.displayName())
                            .withStyle(ChatFormatting.GREEN));
                }
                return;
            }
            int deposited = depositFromInventory(requirement);
            long after = manager.contribution(player.getUUID(), requirement.itemId());
            if (after >= requirement.count()) {
                manager.unlock(player.getUUID(), entry.id());
                manager.equip(player.getUUID(), entry.id());
                player.sendSystemMessage(Component.literal("[称号] 矿物已达标，解锁并佩戴: " + entry.displayName())
                        .withStyle(ChatFormatting.GREEN));
            } else {
                player.sendSystemMessage(Component.literal("[称号] 已提交 " + deposited + " 个，进度 "
                        + after + " / " + requirement.count()).withStyle(ChatFormatting.YELLOW));
            }
        }

        private void clickAchievement(int index) {
            List<TitleConfig.Entry> entries = achievementEntries();
            if (index < 0 || index >= entries.size()) return;
            TitleConfig.Entry entry = entries.get(index);
            if (manager.isOwned(player.getUUID(), entry.id())) {
                if (manager.equip(player.getUUID(), entry.id())) {
                    player.sendSystemMessage(Component.literal("[称号] 已佩戴: " + entry.displayName())
                            .withStyle(ChatFormatting.GREEN));
                }
                return;
            }
            long total = Math.max(0L, PlayerTotals.advancementCount(player.getUUID()));
            long need = entry.requirement().count();
            if (total < need) {
                player.sendSystemMessage(Component.literal("[称号] 成就进度 " + total + " / " + need
                        + "，还差 " + (need - total) + " 个可见成就").withStyle(ChatFormatting.YELLOW));
                return;
            }
            if (manager.unlock(player.getUUID(), entry.id())) {
                manager.equip(player.getUUID(), entry.id());
                player.sendSystemMessage(Component.literal("[称号] 成就达标，解锁并佩戴: " + entry.displayName())
                        .withStyle(ChatFormatting.GREEN));
            } else {
                player.sendSystemMessage(Component.literal("[称号] 兑换失败").withStyle(ChatFormatting.RED));
            }
        }

        private void renderAchievement() {
            List<TitleConfig.Entry> entries = achievementEntries();
            if (entries.isEmpty()) {
                container.setItem(TAB_COUNT, icon(Items.BARRIER, "暂无成就称号", List.of(
                        lore("在 vanillawhitelist-titles.json 里添加"),
                        lore("\"source\": \"achievement\" 的称号")), false));
                return;
            }
            long total = Math.max(0L, PlayerTotals.advancementCount(player.getUUID()));
            String equipped = manager.getSelected(player.getUUID()).orElse("");
            int from = state.page * PAGE_SIZE;
            for (int i = from; i < entries.size() && i < from + PAGE_SIZE; i++) {
                TitleConfig.Entry entry = entries.get(i);
                boolean owned = manager.isOwned(player.getUUID(), entry.id());
                long need = entry.requirement().count();
                List<Component> lore = new ArrayList<>();
                lore.add(lore("来源: 成就商店"));
                lore.add(lore("可见成就: " + total + " / " + need));
                if (owned) {
                    lore.add(lore(entry.id().equals(equipped) ? "状态: 佩戴中" : "状态: 已解锁，点击佩戴"));
                } else if (total >= need) {
                    lore.add(lore("已达标，点击兑换"));
                } else {
                    lore.add(lore("还差 " + (need - total) + " 个成就"));
                }
                container.setItem(TAB_COUNT + (i - from),
                        icon(Items.NETHER_STAR, entry.displayName(), lore, owned));
            }
        }

        private void renderGuild() {
            boolean installed = TitleHooks.subcommands().stream()
                    .anyMatch(e -> e != null && "guild".equals(e.name()));
            container.setItem(TAB_COUNT, icon(Items.WRITABLE_BOOK, installed ? "组织系统已启用" : "组织系统未启用",
                    List.of(lore(installed ? "使用 /playertitle guild 管理公会" : "等待 GuildService 安装"),
                            lore("组织前缀格式: [组织-玩家]")), installed));
        }

        private int depositFromInventory(ItemRequirement requirement) {
            Identifier id = Identifier.tryParse(requirement.itemId());
            if (id == null) return 0;
            Item item = BuiltInRegistries.ITEM.getValue(id);
            if (item == null || item == Items.AIR) return 0;
            long need = requirement.count() - manager.contribution(player.getUUID(), requirement.itemId());
            if (need <= 0) return 0;
            Inventory inventory = player.getInventory();
            int taken = 0;
            for (int i = 0; i < inventory.getContainerSize() && taken < need; i++) {
                ItemStack stack = inventory.getItem(i);
                if (stack.isEmpty() || !stack.is(item)) continue;
                int n = (int) Math.min(stack.getCount(), need - taken);
                stack.shrink(n);
                taken += n;
            }
            if (taken > 0) {
                manager.onContribute(player.getUUID(), requirement.itemId(), taken);
            }
            return taken;
        }

        private Item requirementItem(ItemRequirement requirement) {
            Identifier id = Identifier.tryParse(requirement.itemId());
            Item item = id == null ? null : BuiltInRegistries.ITEM.getValue(id);
            return item == null || item == Items.AIR ? Items.PAPER : item;
        }

        /** 让客户端按自己的语言显示物品名，例如 iron_ingot → 铁锭。 */
        private static Component displayName(ItemRequirement requirement) {
            Identifier id = Identifier.tryParse(requirement.itemId());
            Item item = id == null ? null : BuiltInRegistries.ITEM.getValue(id);
            if (item == null || item == Items.AIR) return Component.literal(requirement.itemId());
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
