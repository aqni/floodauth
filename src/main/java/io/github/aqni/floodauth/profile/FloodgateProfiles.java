package io.github.aqni.floodauth.profile;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import com.google.common.base.Ticker;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.util.concurrent.UncheckedExecutionException;
import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.mixin.FloodgateAccess;
import io.github.aqni.floodauth.mixin.FloodgateModAccess;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import net.minecraft.server.MinecraftServer;
import org.geysermc.floodgate.api.FloodgateApi;
import org.geysermc.floodgate.core.addon.data.HandshakeDataImpl;
import org.geysermc.floodgate.core.util.Constants;
import org.geysermc.floodgate.core.util.LanguageManager;
import org.geysermc.floodgate.mod.FloodgateMod;
import org.geysermc.floodgate.util.BedrockData;

/** Cached Xbox identities and properties for one Minecraft server. */
public final class FloodgateProfiles {
  private record Key(String gamertag, Xuid xuid) {}

  private final MinecraftServer server;
  private final Cache<Key, ProfileResolution> cache;

  public FloodgateProfiles(MinecraftServer server) {
    this(server, Ticker.systemTicker());
  }

  FloodgateProfiles(MinecraftServer server, Ticker ticker) {
    this.server = server;
    this.cache =
        CacheBuilder.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(10))
            .maximumSize(256)
            .ticker(ticker)
            .build();
  }

  public static FloodgateProfiles of(MinecraftServer server) {
    return ((Owner) server).floodauth$profiles();
  }

  public ProfileResolution get(String gamertag, Xuid xuid) {
    var key = new Key(gamertag, xuid);
    try {
      var result = cache.get(key, () -> resolve(gamertag, xuid));
      // A player may link their account and retry immediately after rejection.
      if (result instanceof ProfileResolution.Rejected) cache.asMap().remove(key, result);
      return result;
    } catch (ExecutionException error) {
      throw new UncheckedExecutionException(error.getCause());
    }
  }

  private ProfileResolution resolve(String gamertag, Xuid xuid) {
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
    if (linked != null) {
      var profile = new GameProfile(linked.getJavaUniqueId(), linked.getJavaUsername());
      return new ProfileResolution.Resolved(
          profile.id().version() == 4 ? linkedProfile(profile) : profile);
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
  private GameProfile linkedProfile(GameProfile profile) {
    try {
      return server.services().profileResolver().fetchById(profile.id()).orElse(profile);
    } catch (RuntimeException error) {
      LOGGER.warn(
          "Linked profile properties unavailable: id={}, exception={}, fallback=true",
          profile.id(),
          error.getClass().getName());
      return profile;
    }
  }

  public interface Owner {
    FloodgateProfiles floodauth$profiles();
  }
}
