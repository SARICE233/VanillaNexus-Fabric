package com.vanillawhitelist.title;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.vanillawhitelist.VanillaWhitelistMod;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.EntityHitResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 控制台特权（腐竹 fuzhu / 疼痛 pain）。
 *
 * <p>锁只能由服务端控制台下发，玩家执行会被拒绝。被锁玩家登录时获得一根带
 * 光效的附魔木棍：腐竹连续两次左键同一目标可传送到世界出生点，左键非玩家生物
 * 直接抹除；疼痛右键实体施加 15 秒黑暗+缓慢（Yarn 的 MOVEMENT_SLOWDOWN，Mojmap
 * 名 SLOWNESS）并召唤闪电。</p>
 */
public final class PrivilegeService {

    private static final Logger LOGGER = LoggerFactory.getLogger("vanillawhitelist");
    public static final String ROLE_FUZHU = "fuzhu";
    public static final String ROLE_PAIN = "pain";
    private static final String STICK_NAME = "特权之棍";
    private static final long DOUBLE_CLICK_MS = 3000L;
    private static final int EFFECT_TICKS = 300;

    private static final Set<UUID> FUZHU = ConcurrentHashMap.newKeySet();
    private static final Set<UUID> PAIN = ConcurrentHashMap.newKeySet();
    private static final Map<UUID, UUID> LAST_TARGET = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> LAST_HIT_AT = new ConcurrentHashMap<>();
    private static boolean installed;

    private PrivilegeService() {
    }

    /** 由主类在服务器启动时调用；重复调用安全。 */
    public static void install() {
        FUZHU.clear();
        PAIN.clear();
        LAST_TARGET.clear();
        LAST_HIT_AT.clear();
        TitleHooks.registerSubcommand("lock", "控制台特权：fuzhu / pain（仅控制台可执行）", true,
                PrivilegeService::buildTree);
        if (!installed) {
            installed = true;
            ServerPlayConnectionEvents.JOIN.register((listener, sender, server) -> onJoin(listener.player));
            ServerPlayConnectionEvents.DISCONNECT.register((listener, server) -> {
                UUID id = listener.player.getUUID();
                FUZHU.remove(id);
                PAIN.remove(id);
                LAST_TARGET.remove(id);
                LAST_HIT_AT.remove(id);
            });
            AttackEntityCallback.EVENT.register(PrivilegeService::onAttack);
            UseEntityCallback.EVENT.register(PrivilegeService::onUse);
        }
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildTree(String name) {
        return Commands.literal(name)
                .then(Commands.literal(ROLE_FUZHU)
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(ctx -> grant(ctx, ROLE_FUZHU))))
                .then(Commands.literal(ROLE_PAIN)
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(ctx -> grant(ctx, ROLE_PAIN))))
                .then(Commands.literal("remove")
                        .then(Commands.argument("player", StringArgumentType.word())
                                .executes(PrivilegeService::revoke)));
    }

    private static int grant(CommandContext<CommandSourceStack> ctx, String role) {
        CommandSourceStack src = ctx.getSource();
        if (!isConsole(src)) {
            src.sendFailure(Component.literal("[特权] 仅控制台可执行 fuzhu/pain 锁定"));
            return 0;
        }
        ServerPlayer target = target(src, StringArgumentType.getString(ctx, "player"));
        if (target == null) {
            src.sendFailure(Component.literal("[特权] 目标玩家必须在线"));
            return 0;
        }
        TitleManager manager = TitleManager.get();
        if (manager == null || !manager.grantLock(target.getUUID(), role)) {
            src.sendFailure(Component.literal("[特权] 下发失败"));
            return 0;
        }
        if (ROLE_FUZHU.equals(role)) {
            FUZHU.add(target.getUUID());
        } else {
            PAIN.add(target.getUUID());
        }
        giveStick(target);
        target.sendSystemMessage(Component.literal("[特权] 你被授予了 " + role + " 特权")
                .withStyle(ChatFormatting.LIGHT_PURPLE));
        src.sendSuccess(() -> Component.literal("[特权] 已为 " + target.getName().getString() + " 下发 " + role), true);
        return 1;
    }

    private static int revoke(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack src = ctx.getSource();
        if (!isConsole(src)) {
            src.sendFailure(Component.literal("[特权] 仅控制台可移除锁定"));
            return 0;
        }
        ServerPlayer target = target(src, StringArgumentType.getString(ctx, "player"));
        if (target == null) {
            src.sendFailure(Component.literal("[特权] 目标玩家必须在线"));
            return 0;
        }
        TitleManager manager = TitleManager.get();
        if (manager != null) {
            manager.revokeLock(target.getUUID(), ROLE_FUZHU);
            manager.revokeLock(target.getUUID(), ROLE_PAIN);
        }
        FUZHU.remove(target.getUUID());
        PAIN.remove(target.getUUID());
        src.sendSuccess(() -> Component.literal("[特权] 已移除 " + target.getName().getString() + " 的全部特权"), true);
        return 1;
    }

    private static void onJoin(ServerPlayer player) {
        TitleManager manager = TitleManager.get();
        if (manager == null) return;
        boolean fuzhu = manager.hasLock(player.getUUID(), ROLE_FUZHU);
        boolean pain = manager.hasLock(player.getUUID(), ROLE_PAIN);
        if (fuzhu) FUZHU.add(player.getUUID());
        if (pain) PAIN.add(player.getUUID());
        // 腐竹与疼痛都通过同一根附魔木棍施法
        if (fuzhu || pain) giveStick(player);
    }

    private static InteractionResult onAttack(Player player, Level level, InteractionHand hand,
                                              Entity target, EntityHitResult hitResult) {
        if (!(player instanceof ServerPlayer attacker)) return InteractionResult.PASS;
        if (hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
        if (!FUZHU.contains(attacker.getUUID()) || !holdingStick(attacker)) return InteractionResult.PASS;
        if (target == attacker) return InteractionResult.PASS;

        if (target instanceof ServerPlayer victim) {
            UUID id = attacker.getUUID();
            UUID previous = LAST_TARGET.put(id, victim.getUUID());
            long now = System.currentTimeMillis();
            Long last = LAST_HIT_AT.put(id, now);
            if (victim.getUUID().equals(previous) && last != null && now - last <= DOUBLE_CLICK_MS) {
                LAST_TARGET.remove(id);
                LAST_HIT_AT.remove(id);
                teleportToSpawn(victim);
                attacker.sendSystemMessage(Component.literal("[特权] 已将 " + victim.getName().getString()
                        + " 传送回出生点").withStyle(ChatFormatting.LIGHT_PURPLE));
                return InteractionResult.SUCCESS;
            }
            attacker.sendSystemMessage(Component.literal("[特权] 3 秒内再次左键 " + victim.getName().getString()
                    + " 可将其传送回出生点").withStyle(ChatFormatting.GRAY));
            return InteractionResult.SUCCESS;
        }
        if (target instanceof LivingEntity living) {
            living.discard();
            attacker.sendSystemMessage(Component.literal("[特权] 已抹除该生物").withStyle(ChatFormatting.LIGHT_PURPLE));
            return InteractionResult.SUCCESS;
        }
        return InteractionResult.PASS;
    }

    private static InteractionResult onUse(Player player, Level level, InteractionHand hand,
                                           Entity target, EntityHitResult hitResult) {
        if (!(player instanceof ServerPlayer attacker)) return InteractionResult.PASS;
        if (hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
        if (!PAIN.contains(attacker.getUUID()) || !holdingStick(attacker)) return InteractionResult.PASS;
        if (!(target instanceof LivingEntity living)) return InteractionResult.PASS;
        if (target == attacker) return InteractionResult.PASS;

        living.addEffect(new MobEffectInstance(MobEffects.DARKNESS, EFFECT_TICKS, 0, false, false, true));
        living.addEffect(new MobEffectInstance(MobEffects.SLOWNESS, EFFECT_TICKS, 1, false, false, true));
        if (living.level() instanceof ServerLevel serverLevel) {
            LightningBolt bolt = EntityType.LIGHTNING_BOLT.create(serverLevel, EntitySpawnReason.COMMAND);
            if (bolt != null) {
                bolt.snapTo(living.getX(), living.getY(), living.getZ());
                serverLevel.addFreshEntity(bolt);
            }
        }
        return InteractionResult.SUCCESS;
    }

    private static void teleportToSpawn(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        ServerLevel overworld = server.overworld();
        LevelData.RespawnData spawn = overworld.getRespawnData();
        BlockPos pos = spawn.pos();
        player.teleportTo(overworld, pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5,
                Set.<Relative>of(), spawn.yaw(), spawn.pitch(), false);
    }

    private static ServerPlayer target(CommandSourceStack src, String name) {
        try {
            return src.getServer().getPlayerList().getPlayerByName(name);
        } catch (Exception e) {
            return null;
        }
    }

    /** 控制台（或命令方块等无实体源）不视为玩家；玩家执行 fuzhu/pain 一律拒绝。 */
    private static boolean isConsole(CommandSourceStack src) {
        return src.getEntity() == null;
    }

    private static boolean holdingStick(ServerPlayer player) {
        return isStick(player.getMainHandItem());
    }

    private static boolean isStick(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.is(Items.STICK)) return false;
        Component name = stack.get(DataComponents.CUSTOM_NAME);
        return name != null && STICK_NAME.equals(name.getString());
    }

    private static void giveStick(ServerPlayer player) {
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            if (isStick(player.getInventory().getItem(i))) return;
        }
        ItemStack stick = createStick();
        if (!player.getInventory().add(stick)) {
            player.drop(stick, false);
        }
        player.sendSystemMessage(Component.literal("[特权] 已发放特权木棍").withStyle(ChatFormatting.LIGHT_PURPLE));
    }

    private static ItemStack createStick() {
        ItemStack stick = new ItemStack(Items.STICK);
        stick.set(DataComponents.CUSTOM_NAME, Component.literal(STICK_NAME).withStyle(ChatFormatting.LIGHT_PURPLE));
        stick.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        try {
            MinecraftServer server = VanillaWhitelistMod.server();
            if (server != null) {
                var enchantments = server.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
                stick.enchant(enchantments.getOrThrow(Enchantments.UNBREAKING), 1);
            }
        } catch (RuntimeException e) {
            LOGGER.debug("[privilege] 附魔木棍失败（保留光效）: {}", e.toString());
        }
        return stick;
    }
}
