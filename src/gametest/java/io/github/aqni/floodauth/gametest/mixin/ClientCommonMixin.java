package io.github.aqni.floodauth.gametest.mixin;

import io.github.aqni.floodauth.gametest.LoginObservations;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundStoreCookiePacket;
import net.minecraft.network.protocol.common.ClientboundTransferPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientCommonPacketListenerImpl.class)
abstract class ClientCommonMixin {
  @Inject(method = "handleDisconnect", at = @At("TAIL"))
  private void disconnected(ClientboundDisconnectPacket packet, CallbackInfo ci) {
    LoginObservations.disconnectReason = packet.reason().getString();
  }

  @Inject(method = "handleStoreCookie", at = @At("TAIL"))
  private void cookie(ClientboundStoreCookiePacket packet, CallbackInfo ci) {
    if (packet.key().equals(LoginObservations.COOKIE)) {
      LoginObservations.ticket = packet.payload().clone();
      LoginObservations.packets.add("cookie");
    }
  }

  @Inject(method = "handleTransfer", at = @At("TAIL"))
  private void transfer(ClientboundTransferPacket packet, CallbackInfo ci) {
    LoginObservations.check(
        packet.host().equals("localhost") && packet.port() == 25566,
        "Transfer must return to the host and port of the original client handshake");
    LoginObservations.packets.add("transfer");
  }
}
