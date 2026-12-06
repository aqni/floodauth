package io.github.aqni.floodauth.auth;

import java.io.Serializable;

/** Unsigned 64-bit Xbox account identifier; value stores the raw bits. */
public record Xuid(long value) implements Serializable {
  public static Xuid parse(String value) {
    return new Xuid(Long.parseUnsignedLong(value));
  }

  @Override
  public String toString() {
    return Long.toUnsignedString(value);
  }
}
