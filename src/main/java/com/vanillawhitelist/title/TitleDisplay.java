package com.vanillawhitelist.title;

import com.vanillawhitelist.VanillaWhitelistMod;
import com.vanillawhitelist.title.logic.GlitchDecorator;
import com.vanillawhitelist.title.logic.GradientPainter;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 称号显示层：把「组织 + 称号」渲染成逐字符着色的 Tab 前缀，并由 Mixin 接管
 * {@code ServerPlayer#getTabListDisplayName}。
 *
 * <p>与 tabinfo 组合而非抢占：若 tabinfo 已加载且能取到它缓存的显示名，
 * 我们只把前缀拼在它前面；反射失败则降级成「前缀 + 原版玩家名」。</p>
 *
 * <p>刷新节流在 {@link TitleManager#tick}（每 20 tick）。本类只收集变更，
 * 由 {@link #flush()} 合并成一个 PlayerInfoUpdate 包广播，避免 N×N 包。</p>
 */
public final class TitleDisplay {

    private static final Logger LOGGER = LoggerFactory.getLogger("vanillawhitelist");
    private static final Map<UUID, String> PREFIXES = new ConcurrentHashMap<>();
    private static final Set<UUID> PENDING = ConcurrentHashMap.newKeySet();
    private static final int[] FALLBACK_PALETTE = {0xFFFFFFFF};

    private static volatile boolean tabInfoAvailable =
            FabricLoader.getInstance().isModLoaded("tabinfo");
    private static volatile Method tabInfoMethod;
    private static volatile boolean tabInfoFailureLogged;

    private TitleDisplay() {
    }

    /** 由主类在服务器启动时调用；重复调用安全。 */
    public static void install() {
        PREFIXES.clear();
        PENDING.clear();
        tabInfoAvailable = FabricLoader.getInstance().isModLoaded("tabinfo");
        TitleHooks.setDisplayApplier(TitleDisplay::apply);
        TitleHooks.setDisplayFlusher(TitleDisplay::flush);
        if (tabInfoAvailable) {
            LOGGER.info("[title] 检测到 tabinfo，Tab 前缀将与其显示名组合");
        }
    }

    private static void apply(ServerPlayer player, String prefix) {
        UUID id = player.getUUID();
        if (prefix == null || prefix.isBlank()) {
            PREFIXES.remove(id);
        } else {
            PREFIXES.put(id, prefix);
        }
        PENDING.add(id);
    }

    /** 把本 tick 有变化的在线玩家合成一个包发出去。 */
    private static void flush() {
        if (PENDING.isEmpty()) return;
        MinecraftServer server = VanillaWhitelistMod.server();
        if (server == null) {
            PENDING.clear();
            return;
        }
        List<ServerPlayer> changed = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player != null && PENDING.contains(player.getUUID())) {
                changed.add(player);
            }
        }
        PENDING.clear();
        if (changed.isEmpty()) return;
        try {
            server.getPlayerList().broadcastAll(new ClientboundPlayerInfoUpdatePacket(
                    EnumSet.of(ClientboundPlayerInfoUpdatePacket.Action.UPDATE_DISPLAY_NAME), changed));
        } catch (RuntimeException e) {
            LOGGER.debug("[title] 广播 Tab 前缀失败: {}", e.toString());
        }
    }

    /**
     * 供 Mixin 调用：返回该玩家当前的 Tab 显示名；没有称号前缀时返回 null，
     * 让原版/tabinfo 继续走它们自己的逻辑。
     */
    public static Component componentFor(ServerPlayer player) {
        if (player == null) return null;
        String prefix = PREFIXES.get(player.getUUID());
        if (prefix == null || prefix.isBlank()) return null;

        TitleManager manager = TitleManager.get();
        int[] palette = FALLBACK_PALETTE;
        int mode = GradientPainter.MODE_STATIC;
        int speed = 0;
        TitleConfig.Entry entry = null;
        if (manager != null) {
            var selected = manager.getSelected(player.getUUID());
            if (selected.isPresent()) {
                entry = manager.config().findTitle(selected.get()).orElse(null);
                if (entry != null && entry.enabled()) {
                    palette = entry.palette();
                    mode = entry.style().mode();
                    speed = entry.spec().speed();
                }
            }
        }
        MinecraftServer server = VanillaWhitelistMod.server();
        long tick = server == null ? 0L : server.getTickCount();

        String visible = prefix;
        if (entry != null && entry.glitch() && entry.spec().glitchGlyphs() > 0) {
            try {
                visible = GlitchDecorator.decorate(prefix, player.getUUID().getMostSignificantBits(),
                        tick, entry.spec().glitchGlyphs());
            } catch (RuntimeException ignored) {
                visible = prefix;
            }
        }
        String text = visible + " ";
        MutableComponent out = Component.empty();
        int length = text.length();
        for (int i = 0; i < length; i++) {
            int color;
            try {
                color = GradientPainter.colorAt(i, length, tick, palette, mode, speed);
            } catch (RuntimeException e) {
                color = 0xFFFFFFFF;
            }
            out.append(Component.literal(String.valueOf(text.charAt(i)))
                    .withStyle(Style.EMPTY.withColor(TextColor.fromRgb(color))));
        }
        Component tabInfo = tabInfoName(player);
        if (tabInfo != null) {
            out.append(tabInfo);
        } else {
            out.append(Component.literal(player.getName().getString()));
        }
        return out;
    }

    /**
     * 反射读取 tabinfo 缓存的显示名。类/方法不存在或签名变化时永久降级，
     * 只记一次 debug 日志，绝不影响 Tab 列表本身。
     */
    private static Component tabInfoName(ServerPlayer player) {
        if (!tabInfoAvailable) return null;
        try {
            Method method = tabInfoMethod;
            if (method == null) {
                Class<?> service = Class.forName("com.tabinfo.PlayerTabService");
                method = service.getMethod("getCachedTabName", UUID.class);
                tabInfoMethod = method;
            }
            Object value = method.invoke(null, player.getUUID());
            return value instanceof Component component ? component : null;
        } catch (Throwable t) {
            tabInfoAvailable = false;
            if (!tabInfoFailureLogged) {
                tabInfoFailureLogged = true;
                LOGGER.debug("[title] tabinfo 接口不可用，降级为原版玩家名: {}", t.toString());
            }
            return null;
        }
    }
}
