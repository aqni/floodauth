package io.github.aqni.floodauth.gametest.mixin;

import io.github.aqni.floodauth.gametest.TestServerBootstrap;
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.server.network.ServerLoginPacketListenerImpl$1")
abstract class LoginAuthenticatorMixin {
  @Shadow @Final private ServerLoginPacketListenerImpl this$0;

  @Inject(method = "run", at = @At("RETURN"))
  private void finished(CallbackInfo ci) {
    var finished =
        ((PacketContextProvider) this$0)
            .getPacketContext()
            .get(TestServerBootstrap.AUTHENTICATOR_FINISHED);
    if (finished != null) finished.run();
  }
}
