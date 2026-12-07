package io.github.aqni.floodauth.mixin;

import com.google.common.base.Ticker;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import io.github.aqni.floodauth.profile.FloodgateProfiles;
import io.github.aqni.floodauth.profile.ProfileResolution;
import java.time.Duration;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(MinecraftServer.class)
abstract class MinecraftServerMixin implements FloodgateProfiles.ServerCache {
  @Unique
  private final Cache<Query, ProfileResolution> floodauth$profiles = floodauth$newProfileCache();

  @Unique
  private Cache<Query, ProfileResolution> floodauth$newProfileCache() {
    return CacheBuilder.newBuilder()
        .expireAfterAccess(Duration.ofMinutes(10))
        .maximumSize(256)
        .ticker(Ticker.systemTicker())
        .build();
  }

  @Override
  public final ProfileResolution floodauth$lookup(Query query) {
    return query.cachedIn(floodauth$profiles);
  }
}
