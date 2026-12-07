package com.vanillawhitelist.mixin;

import com.vanillawhitelist.title.TitleDisplay;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 接管 Tab 列表显示名。只在标题系统算出前缀时返回组件；
 * 没有前缀时直接放行，保持原版/tabinfo 的既有行为。
 */
@Mixin(ServerPlayer.class)
public class TitleDisplayMixin {

    @Inject(method = "getTabListDisplayName", at = @At("HEAD"), cancellable = true)
    private void vwl$titleTabName(CallbackInfoReturnable<Component> cir) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        Component component = TitleDisplay.componentFor(self);
        if (component != null) {
            cir.setReturnValue(component);
        }
    }
}
