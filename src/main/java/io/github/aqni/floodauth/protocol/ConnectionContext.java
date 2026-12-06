package io.github.aqni.floodauth.protocol;

import java.net.InetSocketAddress;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider;
import net.minecraft.resources.Identifier;

/** Shared connection metadata, independent of Login waits and Configuration tasks. */
public final class ConnectionContext {
  public enum Method {
    MOJANG,
    AUTHORIZATION,
    RESTORE
  }

  public static final PacketContext.Key<InetSocketAddress> DESTINATION =
      PacketContext.key(Identifier.fromNamespaceAndPath("floodauth", "destination"));
  static final PacketContext.Key<Method> METHOD =
      PacketContext.key(Identifier.fromNamespaceAndPath("floodauth", "method"));

  private ConnectionContext() {}

  public static Method method(PacketContextProvider listener) {
    return listener.getPacketContext().get(METHOD);
  }

  /**
   * Routing survives removal of the live flow, so late custom results never become Mojang results.
   */
  public static boolean customAuthentication(PacketContextProvider listener) {
    var method = method(listener);
    return method == Method.AUTHORIZATION || method == Method.RESTORE;
  }
}
