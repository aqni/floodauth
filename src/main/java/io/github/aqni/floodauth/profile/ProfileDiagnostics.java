package io.github.aqni.floodauth.profile;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;

/** Counts and UUID only: never stringify profiles, property values, signatures or player names. */
public final class ProfileDiagnostics {
  private ProfileDiagnostics() {}

  public static void log(String stage, GameProfile profile) {
    if (LOGGER.isDebugEnabled())
      LOGGER.debug("Xbox profile: stage={}, {}", stage, summary(profile));
  }

  static String summary(GameProfile profile) {
    var textures = profile.properties().get("textures");
    return "id="
        + profile.id()
        + ", properties="
        + profile.properties().size()
        + ", textures="
        + textures.size()
        + ", signaturesPresent="
        + textures.stream().filter(Property::hasSignature).count();
  }
}
