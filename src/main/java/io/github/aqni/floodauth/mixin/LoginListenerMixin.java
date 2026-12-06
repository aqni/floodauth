package io.github.aqni.floodauth.mixin;

import module java.base;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.protocol.ConnectionContext;
import io.github.aqni.floodauth.protocol.LoginAccess;
import io.github.aqni.floodauth.protocol.LoginCookies;
import io.github.aqni.floodauth.protocol.LoginFlow;
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.cookie.ServerboundCookieResponsePacket;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import net.minecraft.util.StringUtil;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adapts native Login events to the connection's authentication flow. */
@Mixin(ServerLoginPacketListenerImpl.class)
abstract class LoginListenerMixin implements LoginAccess, PacketContextProvider {
  @Shadow @Final private MinecraftServer server;
  @Shadow @Final private Connection connection;

  @Shadow
  public abstract boolean isAcceptingMessages();

  @Shadow private GameProfile authenticatedProfile;

  @Invoker("startClientVerification")
  protected abstract void floodauth$startVerification(GameProfile profile);

  @Invoker("finishLoginAndWaitForClient")
  protected abstract void floodauth$finishLogin(GameProfile profile);

  @WrapMethod(method = "handleHello")
  private void floodauth$selectLogin(ServerboundHelloPacket packet, Operation<Void> original) {
    var flow = LoginFlow.get(this);
    if (flow == null) {
      original.call(packet);
      return;
    }
    PacketUtils.ensureRunningOnSameThread(
        packet, (ServerLoginPacketListenerImpl) (Object) this, server.packetProcessor());
    if (!floodauth$current()) return;
    if (!StringUtil.isValidPlayerName(packet.name())) {
      original.call(packet);
      return;
    }
    try {
      if (flow.select(packet)) original.call(packet);
    } catch (RuntimeException error) {
      flow.fail(error);
    }
  }

  @ModifyExpressionValue(
      method = "handleHello",
      at =
          @At(
              value = "INVOKE",
              target = "Lnet/minecraft/server/MinecraftServer;usesAuthentication()Z"))
  private boolean floodauth$requireEncryption(boolean original) {
    return LoginFlow.get(this) != null || original;
  }

  @ModifyArg(
      method = "handleHello",
      at =
          @At(
              value = "INVOKE",
              target =
                  "Lnet/minecraft/network/protocol/login/ClientboundHelloPacket;<init>(Ljava/lang/String;[B[BZ)V"),
      index = 3)
  private boolean floodauth$selectAuthentication(boolean original) {
    var method = ConnectionContext.method(this);
    return method == null ? original : method == ConnectionContext.Method.MOJANG;
  }

  @Override
  @Unique
  public void floodauth$acceptProfile(GameProfile profile) {
    if (ConnectionContext.method(this) == ConnectionContext.Method.AUTHORIZATION) {
      authenticatedProfile = profile;
      // C1 never enters VERIFYING. Compression is optional and left disabled here.
      floodauth$finishLogin(profile);
    } else {
      floodauth$startVerification(profile);
    }
  }

  @Inject(method = "handleCookieResponse", at = @At("HEAD"), cancellable = true)
  private void floodauth$receiveCredential(
      ServerboundCookieResponsePacket packet, CallbackInfo ci) {
    if (!LoginCookies.owns(packet.key())) return;
    if (!floodauth$current()) {
      ci.cancel();
      return;
    }
    var flow = LoginFlow.get(this);
    if (flow == null) return;
    PacketUtils.ensureRunningOnSameThread(
        packet, (ServerLoginPacketListenerImpl) (Object) this, server.packetProcessor());
    try {
      flow.receiveCookie(packet);
    } catch (RuntimeException error) {
      flow.fail(error);
    }
    ci.cancel();
  }

  @Unique
  private boolean floodauth$current() {
    return isAcceptingMessages() && connection.getPacketListener() == (Object) this;
  }
}
