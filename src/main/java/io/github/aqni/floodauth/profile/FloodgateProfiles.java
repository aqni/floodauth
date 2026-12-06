package io.github.aqni.floodauth.profile;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import com.google.common.base.Ticker;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.mixin.FloodgateAccess;
import io.github.aqni.floodauth.mixin.FloodgateModAccess;
import java.time.Duration;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.ProfileResolver;
import org.geysermc.floodgate.api.FloodgateApi;
import org.geysermc.floodgate.core.addon.data.HandshakeDataImpl;
import org.geysermc.floodgate.core.util.Constants;
import org.geysermc.floodgate.core.util.LanguageManager;
import org.geysermc.floodgate.mod.FloodgateMod;
import org.geysermc.floodgate.util.BedrockData;

/** Cached Xbox identities and properties for one Minecraft server. */
public final class FloodgateProfiles {
  public interface Owner {
    Slot floodauth$profileSlot();
  }

  /** Each MinecraftServer owns one slot for its lifetime. */
  public static final class Slot {
    private FloodgateProfiles profiles;

    private synchronized FloodgateProfiles get(MinecraftServer server, Ticker ticker) {
      if (profiles == null) profiles = new FloodgateProfiles(server, ticker);
      return profiles;
    }
  }

  public static FloodgateProfiles of(MinecraftServer server) {
    return of(server, Ticker.systemTicker());
  }

  static FloodgateProfiles of(MinecraftServer server, Ticker ticker) {
    return ((Owner) server).floodauth$profileSlot().get(server, ticker);
  }

  private record NameAndXuid(String name, Xuid xuid) {}

  private final LoadingCache<NameAndXuid, ProfileResolution> profiles;

  private FloodgateProfiles(MinecraftServer server, Ticker ticker) {
    profiles =
        CacheBuilder.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(10))
            .maximumSize(256)
            .ticker(ticker)
            .build(
                CacheLoader.from(
                    key -> resolve(key.name(), key.xuid(), server.services().profileResolver())));
  }

  public ProfileResolution get(String name, Xuid xuid) {
    var key = new NameAndXuid(name, xuid);
    var result = profiles.getUnchecked(key);
    // A player may link their account and retry immediately after rejection.
    if (result instanceof ProfileResolution.Rejected) profiles.asMap().remove(key, result);
    return result;
  }

  /** Load the current Floodgate identity and properties without consulting the XUID cache. */
  private static ProfileResolution resolve(String gamertag, Xuid xuid, ProfileResolver resolver) {
    LOGGER.debug("Resolving Xbox profile: xuid={}", xuid);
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
    if (config.getPlayerLink().isRequireLink() && linked == null) {
      return linkRequired();
    }

    // Only naming/XUID projection is used; no handshake handler receives this data.
    var data = BedrockData.of("", gamertag, xuid.toString(), 0, "", 0, 0, "", null, false, -1, "");
    var identity = new HandshakeDataImpl(null, true, data, config, linked, null);

    var id = identity.getCorrectUniqueId();
    var name = identity.getCorrectUsername();
    if (linked == null) {
      return new ProfileResolution.Resolved(
          new GameProfile(id, name, FloodgateSkin.properties(xuid)));
    }
    var profile = new GameProfile(id, name);
    return new ProfileResolution.Resolved(
        id.version() == 4 ? linkedProfile(profile, resolver) : profile);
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
