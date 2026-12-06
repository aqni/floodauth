package io.github.aqni.floodauth.protocol;

import net.minecraft.resources.Identifier;

/** Wire format used to select and restore a transferred login. */
public final class LoginCookies {
  static final Identifier METHOD = Identifier.fromNamespaceAndPath("floodauth", "login_method");
  static final Identifier TICKET = Identifier.fromNamespaceAndPath("floodauth", "handoff");

  private LoginCookies() {}

  public static boolean owns(Identifier key) {
    return METHOD.equals(key) || TICKET.equals(key);
  }

  static boolean requestsRestore(byte[] value) {
    if (value == null || value.length == 0) return false;
    if (value.length == 1 && value[0] == 1) return true;
    throw new IllegalStateException("Invalid login method");
  }

  static byte[] restoreMarker() {
    return new byte[] {1};
  }
}
