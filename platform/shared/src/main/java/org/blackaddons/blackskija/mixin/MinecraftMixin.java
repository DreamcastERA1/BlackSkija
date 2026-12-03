package org.blackaddons.blackskija.mixin;

import net.minecraft.client.Minecraft;
import org.blackaddons.blackskija.backend.common.SkijaCompositor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public class MinecraftMixin {
    @Inject(method = "close", at = @At("HEAD"))
    private void blackskija$shutdown(CallbackInfo ci) {
        SkijaCompositor.INSTANCE.shutdown();
    }
}
