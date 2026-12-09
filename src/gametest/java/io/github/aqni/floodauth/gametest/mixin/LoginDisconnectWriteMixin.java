package io.github.aqni.floodauth.gametest.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.netty.channel.ChannelFutureListener;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(Connection.class)
abstract class LoginDisconnectWriteMixin {
  @WrapMethod(method = "sendPacket")
  private void deferLinkRejection(
      Packet<?> packet, ChannelFutureListener listener, boolean flush, Operation<Void> write) {
    if (packet instanceof ClientboundLoginDisconnectPacket kick
        && kick.reason().getString().contains("https://link.geysermc.org/")
        && System.getProperty("floodauth.test.controlFile") != null
        && ((Connection) (Object) this).getPacketListener()
            instanceof ServerLoginPacketListenerImpl login) {
      var server =
          ((PacketContextProvider) login)
              .getPacketContext()
              .orElseThrow(PacketContext.SERVER_INSTANCE);
      // Leave the write pending when the rejection handler returns, independent of network speed.
      server.schedule(server.wrapRunnable(() -> write.call(packet, listener, flush)));
    } else {
      write.call(packet, listener, flush);
    }
  }
}
