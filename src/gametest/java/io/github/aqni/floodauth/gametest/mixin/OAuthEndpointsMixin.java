package io.github.aqni.floodauth.gametest.mixin;

import io.github.aqni.floodauth.auth.XboxAuthorization;
import io.github.aqni.floodauth.fixture.LocalAuthenticationClient;
import java.net.URI;
import net.lenni0451.commons.httpclient.HttpClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(XboxAuthorization.class)
abstract class OAuthEndpointsMixin {
  @Inject(method = "newClient", at = @At("HEAD"), cancellable = true, remap = false)
  private static void localServices(CallbackInfoReturnable<HttpClient> cir) {
    String base = System.getProperty("floodauth.test.oauthUrl");
    if (base == null) return;
    cir.setReturnValue(
        new LocalAuthenticationClient(service ->
            URI.create(
                base
                    + service.getRawPath()
                    + (service.getRawQuery() == null ? "" : "?" + service.getRawQuery()))));
  }
}
