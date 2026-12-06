package io.github.aqni.floodauth.profile;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.mixin.FloodgateAccess;
import io.github.aqni.floodauth.mixin.FloodgateModAccess;
import net.minecraft.server.players.ProfileResolver;
import org.geysermc.floodgate.api.FloodgateApi;
import org.geysermc.floodgate.core.addon.data.HandshakeDataImpl;
import org.geysermc.floodgate.core.util.Constants;
import org.geysermc.floodgate.core.util.LanguageManager;
import org.geysermc.floodgate.mod.FloodgateMod;
import org.geysermc.floodgate.util.BedrockData;

/** Blocking identity and property resolution without Floodgate player registration. */
public final class FloodgateProfiles {
  private FloodgateProfiles() {}

  public static ProfileResolution resolve(String gamertag, Xuid xuid, ProfileResolver resolver) {
    var api = FloodgateApi.getInstance();
    var config = ((FloodgateAccess) api).config();

    var linking = api.getPlayerLink();
    var linked =
        linking.isEnabled()
            ? linking
                .getLinkedPlayer(api.createJavaPlayerId(xuid.value()))
                .exceptionally(error -> {
                  LOGGER.warn(
                      "Linked account lookup failed: xuid={}, exception={}",
                      xuid,
                      error.getClass().getName());
                  return null;
                })
                .join()
            : null;
    if (linked != null) {
      var profile = new GameProfile(linked.getJavaUniqueId(), linked.getJavaUsername());
      return new ProfileResolution.Resolved(
          profile.id().version() == 4 ? linkedProfile(profile, resolver) : profile);
    }
    if (config.getPlayerLink().isRequireLink()) {
      return linkRequired();
    }

    // Only naming/XUID projection is used; no handshake handler receives this data.
    var data = BedrockData.of("", gamertag, xuid.toString(), 0, "", 0, 0, "", null, false, -1, "");
    var identity = new HandshakeDataImpl(null, true, data, config, null, null);
    return new ProfileResolution.Resolved(
        new GameProfile(
            identity.getCorrectUniqueId(),
            identity.getCorrectUsername(),
            FloodgateSkin.properties(xuid)));
  }

  private static ProfileResolution.Rejected linkRequired() {
    var language =
        ((FloodgateModAccess) FloodgateMod.INSTANCE).injector().getInstance(LanguageManager.class);
    // Java Login has no client locale yet; use Floodgate's configured default.
    String key = "floodgate.core.not_linked";
    String reason = language.getString(key, language.getDefaultLocale(), Constants.LINK_INFO_URL);
    // Some bundled locales omit this key; LanguageManager only falls back to the default locale.
    if (reason.startsWith(key)) reason = language.getString(key, "en_US", Constants.LINK_INFO_URL);
    return new ProfileResolution.Rejected(reason);
  }

  /**
   * Vanilla owns the secure property lookup and cache; failures retain Floodgate's base identity.
   */
  private static GameProfile linkedProfile(GameProfile profile, ProfileResolver resolver) {
    try {
      return resolver.fetchById(profile.id()).orElse(profile);
    } catch (RuntimeException error) {
      LOGGER.warn(
          "Linked profile properties unavailable: id={}, exception={}, fallback=true",
          profile.id(),
          error.getClass().getName());
      return profile;
    }
  }
}
