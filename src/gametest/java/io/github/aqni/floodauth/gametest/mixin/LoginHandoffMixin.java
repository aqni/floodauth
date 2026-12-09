package io.github.aqni.floodauth.gametest.mixin;

import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.gametest.TestServerBootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A closed socket cannot report a late attempt to verify a profile. */
@Mixin(ServerLoginPacketListenerImpl.class)
abstract class LoginHandoffMixin {
  @Shadow @Final private MinecraftServer server;

  @Inject(
      method = {"startClientVerification", "finishLoginAndWaitForClient"},
      at = @At("HEAD"))
  private void thread(GameProfile profile, CallbackInfo ci) {
    if (!server.isSameThread())
      TestServerBootstrap.recordOperation("off-thread login", profile.id());
  }

  @Inject(method = "startClientVerification", at = @At("HEAD"))
  private void verification(GameProfile profile, CallbackInfo ci) {
    TestServerBootstrap.recordOperation("verification", profile.id());
  }
}
