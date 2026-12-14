package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import org.geysermc.floodgate.api.inject.InjectorAddon;
import org.geysermc.floodgate.mod.inject.ModInjector;

public final class FloodgateInjectionGameTest {
  @GameTest
  public void installsAddonsBeforeTheAcceptedChannelCanReadItsHandshake(GameTestHelper context) {
    var events = new ArrayList<String>();
    var injector = new ModInjector();
    injector.addAddon(
        new InjectorAddon() {
          @Override
          public boolean shouldInject() {
            return true;
          }

          @Override
          public void onInject(Channel channel, boolean proxy) {
            events.add("inject");
            channel
                .pipeline()
                .addFirst(
                    new ChannelInboundHandlerAdapter() {
                      @Override
                      public void channelRead(ChannelHandlerContext context, Object message) {
                        events.add("handshake");
                        context.fireChannelRead(message);
                      }
                    });
          }

          @Override
          public void onChannelClosed(Channel channel) {
            events.add("close");
          }

          @Override
          public void onRemoveInject(Channel channel) {}
        });
    var child = new EmbeddedChannel();
    var parent =
        new EmbeddedChannel(
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext context, Object message) {
                events.add("accept");
                // Simulate a worker reading immediately when the parent registers the child.
                var accepted = (EmbeddedChannel) message;
                accepted
                    .pipeline()
                    .addLast(
                        new ChannelOutboundHandlerAdapter() {
                          private boolean pending = true;

                          @Override
                          public void read(ChannelHandlerContext context) {
                            if (pending) {
                              pending = false;
                              accepted.writeInbound("hello");
                            }
                            context.read();
                          }
                        });
                if (accepted.config().isAutoRead()) accepted.read();
              }
            });
    try {
      injector.injectClient(parent.newSucceededFuture());
      parent.writeInbound(child);
      child.runPendingTasks();
      check(
          events.equals(List.of("accept", "inject", "handshake")),
          "Initialization order: " + events);
      check("hello".equals(child.readInbound()), "Handshake was lost");
      check(child.config().isAutoRead(), "Accepted channel remained paused");
      check(injector.injectedClients().contains(child), "Accepted channel was not tracked");
      child.close();
      check(
          events.equals(List.of("accept", "inject", "handshake", "close")),
          "Close callbacks: " + events);
      check(!injector.injectedClients().contains(child), "Closed channel was retained");
    } finally {
      child.finishAndReleaseAll();
      parent.finishAndReleaseAll();
    }
    context.succeed();
  }
}
