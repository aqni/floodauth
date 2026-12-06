package io.github.aqni.floodauth.gametest.mixin;

import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.gametest.TestServerBootstrap;
import io.github.aqni.floodauth.protocol.ConnectionContext;
import io.github.aqni.floodauth.protocol.LoginFlow;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Observe actual vanilla entry points, including their calling thread. */
@Mixin(ServerLoginPacketListenerImpl.class)
abstract class LoginHandoffMixin {
  @Shadow @Final private MinecraftServer server;

  @Shadow
  public abstract boolean isAcceptingMessages();

  @Inject(method = "disconnect", at = @At("HEAD"))
  private void disconnect(Component reason, CallbackInfo ci) {
    var listener = (ServerLoginPacketListenerImpl) (Object) this;
    if (isAcceptingMessages() && ConnectionContext.customAuthentication(listener))
      check(
          LoginFlow.get(listener) != null,
          "Custom Login released its flow before native disconnect");
  }

  @Inject(
      method = {"onDisconnect", "handleLoginAcknowledgement"},
      at = @At("RETURN"))
  private void released(CallbackInfo ci) {
    var login = (ServerLoginPacketListenerImpl) (Object) this;
    check(LoginFlow.get(login) == null, "Finished Login retained its authentication flow");
  }

  @Inject(method = "startClientVerification", at = @At("HEAD"))
  private void verification(GameProfile profile, CallbackInfo ci) {
    if (ConnectionContext.customAuthentication((ServerLoginPacketListenerImpl) (Object) this))
      check(server.isSameThread(), "Custom Profile verification left the server thread");
    TestServerBootstrap.recordOperation("verification", profile.id());
  }

  @Inject(method = "finishLoginAndWaitForClient", at = @At("HEAD"))
  private void finished(GameProfile profile, CallbackInfo ci) {
    if (ConnectionContext.customAuthentication((ServerLoginPacketListenerImpl) (Object) this))
      check(server.isSameThread(), "Custom LoginFinished left the server thread");
  }
}
