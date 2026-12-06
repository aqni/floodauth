package io.github.aqni.floodauth.gametest.mixin;

import com.mojang.authlib.services.MinecraftServicesDiscoveryService;
import com.mojang.authlib.services.response.discovery.Service;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Keeps native discovery, caching and session verification; replaces only their HTTP endpoints. */
@Mixin(value = MinecraftServicesDiscoveryService.class, remap = false)
abstract class SessionEndpointMixin {
  @Inject(method = "getUrl", at = @At("HEAD"), cancellable = true)
  private void localSession(Service service, String key, CallbackInfoReturnable<String> cir) {
    if (service == Service.SESSION && key.equals("verify")) {
      cir.setReturnValue(System.getProperty("floodauth.test.oauthUrl") + "/session/verify");
    } else if (service == Service.SESSION && key.equals("getProfileById")) {
      cir.setReturnValue(System.getProperty("floodauth.test.oauthUrl") + "/appearance/{profileId}");
    } else if (service == Service.PROFILES && key.equals("getByName")) {
      cir.setReturnValue(System.getProperty("floodauth.test.oauthUrl") + "/java/{name}");
    }
  }
}
