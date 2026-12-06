package io.github.aqni.floodauth.gametest.mixin;

import com.google.common.base.Ticker;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import io.github.aqni.floodauth.profile.FloodgateProfileGameTest;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = MinecraftServer.class, priority = 1100)
abstract class ProfileCacheClockMixin {
  @ModifyExpressionValue(
      method = "floodauth$newProfileCache",
      remap = false,
      at =
          @At(
              value = "INVOKE",
              target =
                  "Lcom/google/common/base/Ticker;systemTicker()Lcom/google/common/base/Ticker;"))
  private Ticker floodauth$testClock(Ticker ticker) {
    return FloodgateProfileGameTest.CACHE_CLOCK.orElse(ticker);
  }
}
