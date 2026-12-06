package io.github.aqni.floodauth.mixin;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.profile.FloodgateProfiles;
import io.github.aqni.floodauth.profile.ProfileResolution;
import io.github.aqni.floodauth.profile.XuidProfileResolver;
import java.time.Duration;
import net.minecraft.server.players.ProfileResolver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Cache XUID profiles alongside vanilla's existing name/UUID resolution. */
@Mixin(ProfileResolver.Cached.class)
abstract class ProfileResolverMixin implements XuidProfileResolver {
  private record NameAndXuid(String name, Xuid xuid) {}

  @Unique
  private final LoadingCache<NameAndXuid, ProfileResolution> floodauth$profileCacheByXuid =
      CacheBuilder.newBuilder()
          .expireAfterAccess(Duration.ofMinutes(10))
          .maximumSize(256)
          .build(
              CacheLoader.from(
                  identity -> FloodgateProfiles.resolve(identity.name(), identity.xuid(), this)));

  @Override
  public ProfileResolution floodauth$fetchByNameAndXuid(String name, Xuid xuid) {
    var key = new NameAndXuid(name, xuid);
    boolean cached = floodauth$profileCacheByXuid.getIfPresent(key) != null;
    var result = floodauth$profileCacheByXuid.getUnchecked(key);
    LOGGER.debug(
        "Xbox profile resolution: xuid={}, cacheHit={}, expireAfterAccessSeconds=600, rejected={}",
        xuid,
        cached,
        result instanceof ProfileResolution.Rejected);
    // A player may link their account and retry immediately after rejection.
    if (result instanceof ProfileResolution.Rejected)
      floodauth$profileCacheByXuid.asMap().remove(key, result);
    return result;
  }
}
