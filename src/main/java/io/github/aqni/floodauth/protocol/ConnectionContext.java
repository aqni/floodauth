package io.github.aqni.floodauth.protocol;

import java.net.InetSocketAddress;
import net.minecraft.network.Connection;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;

public final class ConnectionContext {
  public enum Method {
    MOJANG,
    AUTHORIZATION,
    RESTORE
  }

  public interface Holder {
    ConnectionContext floodauth$context();
  }

  public InetSocketAddress destination;
  public volatile Method method;

  public static ConnectionContext of(Connection connection) {
    return ((Holder) connection).floodauth$context();
  }

  public static Method method(ServerLoginPacketListenerImpl listener) {
    return ((LoginAccess) listener).floodauth$method();
  }

  public static boolean customAuthentication(ServerLoginPacketListenerImpl listener) {
    var selected = method(listener);
    return selected == Method.AUTHORIZATION || selected == Method.RESTORE;
  }
}
