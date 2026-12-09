package io.github.aqni.floodauth.gametest.mixin;

import io.github.aqni.floodauth.gametest.LoginObservations;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.network.protocol.login.ClientboundLoginFinishedPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientHandshakePacketListenerImpl.class)
abstract class ClientLoginMixin {
  @Inject(method = "handleDisconnect", at = @At("HEAD"))
  private void disconnected(ClientboundLoginDisconnectPacket packet, CallbackInfo ci) {
    LoginObservations.disconnectReason = packet.reason().getString();
  }

  @Inject(method = "handleLoginFinished", at = @At("HEAD"))
  private void observe(ClientboundLoginFinishedPacket packet, CallbackInfo ci) {
    LoginObservations.profiles.add(packet.gameProfile());
  }
}
