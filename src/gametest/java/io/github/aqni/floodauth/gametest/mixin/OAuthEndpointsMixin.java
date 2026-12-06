package io.github.aqni.floodauth.gametest.mixin;

import io.github.aqni.floodauth.auth.XboxAuthorization;
import java.net.URI;
import java.util.function.UnaryOperator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(XboxAuthorization.class)
abstract class OAuthEndpointsMixin {
  @Inject(method = "microsoftEndpoints", at = @At("HEAD"), cancellable = true, remap = false)
  private static void localServices(CallbackInfoReturnable<UnaryOperator<URI>> cir) {
    String base = System.getProperty("floodauth.test.oauthUrl");
    if (base == null) return;
    cir.setReturnValue(service ->
        URI.create(
            base
                + service.getRawPath()
                + (service.getRawQuery() == null ? "" : "?" + service.getRawQuery())));
  }
}
