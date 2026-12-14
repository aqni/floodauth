package io.github.aqni.floodauth.gametest.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Redirect the installed Floodgate account-linking client to the test service. */
@Pseudo
@Mixin(targets = "org.geysermc.floodgate.core.util.HttpClient", remap = false)
abstract class FloodgateHttpMixin {
  @ModifyVariable(method = "request", at = @At("HEAD"), argsOnly = true)
  private String floodauth$localResponse(String url) {
    String local = System.getProperty("floodauth.test.linkUrl");
    String prefix = "https://api.geysermc.org/v2/link/bedrock/";
    return local != null && url.startsWith(prefix) ? local + url.substring(prefix.length()) : url;
  }
}
