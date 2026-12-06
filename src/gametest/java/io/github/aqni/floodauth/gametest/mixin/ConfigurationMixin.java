package io.github.aqni.floodauth.gametest.mixin;

import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.gametest.TestServerBootstrap;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerConfigurationPacketListenerImpl.class)
abstract class ConfigurationMixin {
  @Shadow @Final private GameProfile gameProfile;

  @Inject(method = "returnToWorld", at = @At("HEAD"))
  private void normalConfiguration(CallbackInfo ci) {
    TestServerBootstrap.recordOperation("configuration", gameProfile.id());
  }
}
