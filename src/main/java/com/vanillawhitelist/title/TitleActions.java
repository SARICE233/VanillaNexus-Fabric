package com.vanillawhitelist.title;

import com.vanillawhitelist.PlayerTotals;
import com.vanillawhitelist.title.logic.ItemRequirement;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * 称号 GUI 的服务端动作。富客户端 GUI 与后续复用方都走这里，
 * 保证“能否佩戴/能否兑换”的校验只在服务端一处。
 */
public final class TitleActions {

    private TitleActions() {
    }

    /** 佩戴已拥有的称号。返回给玩家看的中文结果。 */
    public static String equip(ServerPlayer player, String titleId) {
        TitleManager manager = TitleManager.get();
        if (manager == null || player == null) return "称号系统未初始化";
        TitleConfig.Entry entry = find(manager, titleId);
        if (entry == null) return "称号不存在: " + titleId;
        if (!entry.enabled()) return "称号已被禁用";
        if (!manager.isOwned(player.getUUID(), entry.id())) return "尚未解锁: " + entry.displayName();
        return manager.equip(player.getUUID(), entry.id())
                ? "已佩戴: " + entry.displayName()
                : "佩戴失败";
    }

    /** 兑换/佩戴：矿物称号先提交背包物品，成就称号校验可见成就数。 */
    public static String unlockOrEquip(ServerPlayer player, String titleId) {
        TitleManager manager = TitleManager.get();
        if (manager == null || player == null) return "称号系统未初始化";
        TitleConfig.Entry entry = find(manager, titleId);
        if (entry == null) return "称号不存在: " + titleId;
        if (!entry.enabled()) return "称号已被禁用";
        if (manager.isOwned(player.getUUID(), entry.id())) {
            return manager.equip(player.getUUID(), entry.id())
                    ? "已佩戴: " + entry.displayName()
                    : "佩戴失败";
        }
        ItemRequirement requirement = entry.requirement();
        if (requirement == null) return "称号缺少解锁条件";
        if (TitleDefaults.SOURCE_ACHIEVEMENT.equalsIgnoreCase(entry.source())) {
            long total = Math.max(0L, PlayerTotals.advancementCount(player.getUUID()));
            if (total < requirement.count()) {
                return "成就进度 " + total + " / " + requirement.count()
                        + "，还差 " + (requirement.count() - total);
            }
        } else {
            long contributed = manager.contribution(player.getUUID(), requirement.itemId());
            if (contributed < requirement.count()) {
                int taken = depositFromInventory(player, manager, requirement);
                contributed = manager.contribution(player.getUUID(), requirement.itemId());
                if (contributed < requirement.count()) {
                    return "已提交 " + taken + " 个，进度 " + contributed + " / " + requirement.count();
                }
            }
        }
        if (manager.unlock(player.getUUID(), entry.id())) {
            manager.equip(player.getUUID(), entry.id());
            return "已解锁并佩戴: " + entry.displayName();
        }
        return manager.isOwned(player.getUUID(), entry.id()) ? "已解锁，请点击佩戴" : "解锁失败";
    }

    /** 只提交背包中的矿物，用于“提交”按钮。 */
    public static String deposit(ServerPlayer player, String titleId) {
        TitleManager manager = TitleManager.get();
        if (manager == null || player == null) return "称号系统未初始化";
        TitleConfig.Entry entry = find(manager, titleId);
        if (entry == null) return "称号不存在: " + titleId;
        if (TitleDefaults.SOURCE_ACHIEVEMENT.equalsIgnoreCase(entry.source())) {
            return "成就称号不需要提交物品";
        }
        ItemRequirement requirement = entry.requirement();
        if (requirement == null) return "称号缺少解锁条件";
        int taken = depositFromInventory(player, manager, requirement);
        long contributed = manager.contribution(player.getUUID(), requirement.itemId());
        if (contributed >= requirement.count() && !manager.isOwned(player.getUUID(), entry.id())) {
            manager.unlock(player.getUUID(), entry.id());
            manager.equip(player.getUUID(), entry.id());
            return "已提交 " + taken + " 个并解锁: " + entry.displayName();
        }
        return "已提交 " + taken + " 个，进度 " + contributed + " / " + requirement.count();
    }

    private static TitleConfig.Entry find(TitleManager manager, String id) {
        return id == null ? null : manager.config().findTitle(id).orElse(null);
    }

    private static int depositFromInventory(ServerPlayer player, TitleManager manager,
                                            ItemRequirement requirement) {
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
        if (taken > 0) manager.onContribute(player.getUUID(), requirement.itemId(), taken);
        return taken;
    }
}
