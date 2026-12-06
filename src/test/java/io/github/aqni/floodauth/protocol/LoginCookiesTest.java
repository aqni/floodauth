package io.github.aqni.floodauth.protocol;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class LoginCookiesTest {
  @Test
  void onlyTheRestoreMarkerSelectsTicketLogin() {
    assertFalse(LoginCookies.requestsRestore(null));
    assertFalse(LoginCookies.requestsRestore(new byte[0]));
    assertArrayEquals(new byte[] {1}, LoginCookies.restoreMarker());
    assertTrue(LoginCookies.requestsRestore(LoginCookies.restoreMarker()));
    for (byte[] invalid : new byte[][] {{0}, {2}, {1, 0}}) {
      var failure =
          assertThrows(IllegalStateException.class, () -> LoginCookies.requestsRestore(invalid));
      assertEquals("Invalid login method", failure.getMessage());
    }
  }
}
