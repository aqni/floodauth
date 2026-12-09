package io.github.aqni.floodauth.gametest.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

@Mixin(targets = "io.github.aqni.floodauth.profile.FloodgateSkin", remap = false)
abstract class SkinEndpointMixin {
  @ModifyConstant(
      method = "<clinit>",
      constant = @Constant(stringValue = "https://api.geysermc.org/v2/skin/"))
  private static String localEndpoint(String endpoint) {
    return System.getProperty("floodauth.test.skinUrl", endpoint);
  }
}
