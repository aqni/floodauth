package io.github.aqni.floodauth.gametest.mixin;

import com.google.common.base.Ticker;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import io.github.aqni.floodauth.profile.CachedFloodgateProfiles;
import io.github.aqni.floodauth.profile.FloodgateProfileGameTest;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = CachedFloodgateProfiles.class, remap = false)
abstract class ProfileCacheClockMixin {
  @ModifyExpressionValue(
      method = "<init>",
      at =
          @At(
              value = "INVOKE",
              target =
                  "Lcom/google/common/base/Ticker;systemTicker()Lcom/google/common/base/Ticker;"))
  private Ticker floodauth$testClock(Ticker ticker) {
    return FloodgateProfileGameTest.CACHE_CLOCK.orElse(ticker);
  }
}
