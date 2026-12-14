package io.github.aqni.floodauth.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import org.spongepowered.asm.mixin.Mixin;

/** Keep handshake reads behind vanilla and Floodgate child initialization. */
@Mixin(targets = "org.geysermc.floodgate.mod.inject.ModInjector$1", remap = false)
abstract class FloodgateChannelInitializerMixin {
  @WrapMethod(method = "channelRead")
  private void floodauth$initializeBeforeReading(
      ChannelHandlerContext context, Object message, Operation<Void> original) {
    if (!(message instanceof Channel channel) || !channel.config().isAutoRead()) {
      original.call(context, message);
      return;
    }
    channel.config().setAutoRead(false);
    try {
      original.call(context, message);
    } finally {
      // Floodgate queued its initializer on this same event loop before returning.
      channel.eventLoop().execute(() -> channel.config().setAutoRead(true));
    }
  }
}
