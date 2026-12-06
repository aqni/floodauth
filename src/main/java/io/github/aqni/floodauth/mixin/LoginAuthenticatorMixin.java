package io.github.aqni.floodauth.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.minecraft.SessionService;
import com.mojang.authlib.services.ProfileResult;
import io.github.aqni.floodauth.profile.ProfileResolution;
import io.github.aqni.floodauth.protocol.ConnectionContext;
import io.github.aqni.floodauth.protocol.LoginFlow;
import java.net.InetAddress;
import java.util.Set;
import java.util.concurrent.CancellationException;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keep Mojang authentication native; hand custom results to the server-owned flow. */
@Mixin(targets = "net.minecraft.server.network.ServerLoginPacketListenerImpl$1")
abstract class LoginAuthenticatorMixin {
  @Shadow @Final private ServerLoginPacketListenerImpl this$0;

  @WrapOperation(
      method = "run",
      at =
          @At(
              value = "INVOKE",
              target =
                  "Lcom/mojang/authlib/minecraft/SessionService;hasJoinedServer(Ljava/lang/String;Ljava/lang/String;Ljava/net/InetAddress;)Lcom/mojang/authlib/services/ProfileResult;"))
  private ProfileResult floodauth$authenticationSource(
      SessionService sessions,
      String name,
      String digest,
      InetAddress address,
      Operation<ProfileResult> original,
      @Cancellable CallbackInfo ci) {
    if (!ConnectionContext.customAuthentication(this$0))
      return original.call(sessions, name, digest, address);
    var authentication = LoginFlow.get(this$0);
    if (authentication == null) throw new CancellationException("Connection closed");
    return switch (authentication.authenticate(name)) {
      case ProfileResolution.Resolved(var profile) -> new ProfileResult(profile, Set.of());
      case ProfileResolution.Rejected(var reason) -> {
        authentication.reject(reason);
        // Stop the native authenticator before its null-profile fallback or admission.
        ci.cancel();
        yield null;
      }
    };
  }

  @WrapOperation(
      method = "run",
      at =
          @At(
              value = "INVOKE",
              target =
                  "Lnet/minecraft/server/network/ServerLoginPacketListenerImpl;startClientVerification(Lcom/mojang/authlib/GameProfile;)V"))
  private void floodauth$handoff(
      ServerLoginPacketListenerImpl listener, GameProfile profile, Operation<Void> original) {
    if (!ConnectionContext.customAuthentication(listener)) {
      original.call(listener, profile);
      return;
    }
    var authentication = LoginFlow.get(listener);
    if (authentication != null) authentication.authenticated(profile);
  }

  @WrapMethod(method = "run")
  private void floodauth$authenticationFailure(Operation<Void> original) {
    if (!ConnectionContext.customAuthentication(this$0)) {
      original.call();
      return;
    }
    var authentication = LoginFlow.get(this$0);
    if (authentication == null) return;
    try {
      original.call();
    } catch (RuntimeException error) {
      authentication.fail(error);
    }
  }
}
