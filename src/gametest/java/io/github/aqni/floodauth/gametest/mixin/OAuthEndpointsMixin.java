package io.github.aqni.floodauth.gametest.mixin;

import io.github.aqni.floodauth.auth.XboxAuthorization;
import java.net.URI;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(XboxAuthorization.Endpoints.class)
abstract class OAuthEndpointsMixin {
  @Inject(method = "microsoft", at = @At("HEAD"), cancellable = true, remap = false)
  private static void localServices(CallbackInfoReturnable<XboxAuthorization.Endpoints> cir) {
    String base = System.getProperty("floodauth.test.oauthUrl");
    if (base == null) throw new IllegalStateException("OAuth fixture is not configured");
    cir.setReturnValue(
        new XboxAuthorization.Endpoints(
            URI.create(base + "/devicecode"),
            URI.create(base + "/token"),
            URI.create(base + "/user"),
            URI.create(base + "/xsts"),
            URI.create(base + "/profile")));
  }
}
