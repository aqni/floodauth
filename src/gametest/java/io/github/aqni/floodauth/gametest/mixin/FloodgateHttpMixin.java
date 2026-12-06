package io.github.aqni.floodauth.gametest.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Redirect linking and skin HTTP requests while retaining the installed Floodgate implementations.
 */
@Pseudo
@Mixin(targets = "org.geysermc.floodgate.core.util.HttpClient", remap = false)
abstract class FloodgateHttpMixin {
  @ModifyVariable(method = "request", at = @At("HEAD"), argsOnly = true)
  private String floodauth$localResponse(String url) {
    String skin = System.getProperty("floodauth.test.skinUrl");
    if (skin != null && url.startsWith("https://api.geysermc.org/v2/skin/"))
      return skin + url.substring("https://api.geysermc.org/v2/skin/".length());
    String local = System.getProperty("floodauth.test.linkUrl");
    String prefix = "https://api.geysermc.org/v2/link/bedrock/";
    return local != null && url.startsWith(prefix) ? local + url.substring(prefix.length()) : url;
  }
}
