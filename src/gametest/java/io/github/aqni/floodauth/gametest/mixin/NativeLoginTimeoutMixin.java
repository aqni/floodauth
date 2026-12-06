package io.github.aqni.floodauth.gametest.mixin;

import io.github.aqni.floodauth.gametest.TestServerBootstrap;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLoginPacketListenerImpl.class)
abstract class NativeLoginTimeoutMixin {
  @Inject(method = "disconnect", at = @At("HEAD"))
  private void observe(Component reason, CallbackInfo ci) {
    if (reason.getContents() instanceof TranslatableContents text
        && text.getKey().equals("multiplayer.disconnect.slow_login"))
      TestServerBootstrap.observeNativeLoginTimeout();
  }
}
