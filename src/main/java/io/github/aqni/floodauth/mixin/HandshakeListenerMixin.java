package io.github.aqni.floodauth.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import io.github.aqni.floodauth.protocol.LoginFlow;
import net.minecraft.network.protocol.common.ClientboundTransferPacket;
import net.minecraft.network.protocol.handshake.ClientIntentionPacket;
import net.minecraft.server.network.ServerHandshakePacketListenerImpl;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ServerHandshakePacketListenerImpl.class)
abstract class HandshakeListenerMixin {
  @ModifyExpressionValue(
      method = "beginLogin",
      at =
          @At(value = "NEW", target = "net/minecraft/server/network/ServerLoginPacketListenerImpl"))
  private ServerLoginPacketListenerImpl floodauth$destination(
      ServerLoginPacketListenerImpl login, ClientIntentionPacket packet, boolean transferred) {
    var flow = LoginFlow.get(login);
    if (flow != null)
      flow.setTransferDestination(new ClientboundTransferPacket(packet.hostName(), packet.port()));
    return login;
  }
}
