package io.github.aqni.floodauth.profile;

import com.mojang.authlib.GameProfile;

/** A resolved identity or a normal policy rejection; operational failures remain exceptions. */
public sealed interface ProfileResolution {
  record Resolved(GameProfile profile) implements ProfileResolution {}

  record Rejected(String reason) implements ProfileResolution {}
}
