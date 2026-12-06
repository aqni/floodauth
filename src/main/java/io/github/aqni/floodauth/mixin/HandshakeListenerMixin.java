package io.github.aqni.floodauth.mixin;

import module java.base;

import io.github.aqni.floodauth.protocol.ConnectionContext;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.handshake.ClientIntentionPacket;
import net.minecraft.server.network.ServerHandshakePacketListenerImpl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerHandshakePacketListenerImpl.class)
abstract class HandshakeListenerMixin {
  @Shadow @Final private Connection connection;

  @Inject(method = "beginLogin", at = @At("HEAD"))
  private void floodauth$destination(
      ClientIntentionPacket packet, boolean transferred, CallbackInfo ci) {
    connection
        .getPacketContext()
        .set(
            ConnectionContext.DESTINATION,
            InetSocketAddress.createUnresolved(packet.hostName(), packet.port()));
  }
}
