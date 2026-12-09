package io.github.aqni.floodauth.protocol;

import net.minecraft.server.network.ServerLoginPacketListenerImpl;

public enum LoginMethod {
  MOJANG,
  AUTHORIZATION,
  RESTORE;

  public static LoginMethod of(ServerLoginPacketListenerImpl listener) {
    return ((LoginAccess) listener).floodauth$method();
  }

  public static boolean customAuthentication(ServerLoginPacketListenerImpl listener) {
    var method = of(listener);
    return method == AUTHORIZATION || method == RESTORE;
  }
}
