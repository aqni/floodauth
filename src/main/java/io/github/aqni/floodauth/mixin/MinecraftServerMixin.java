package io.github.aqni.floodauth.mixin;

import com.google.common.base.Ticker;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.mojang.datafixers.util.Pair;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.profile.FloodgateProfiles;
import io.github.aqni.floodauth.profile.ProfileResolution;
import io.github.aqni.floodauth.profile.XboxProfileQuery;
import java.time.Duration;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(MinecraftServer.class)
abstract class MinecraftServerMixin implements FloodgateProfiles {
  @Unique
  private final Cache<Pair<String, Xuid>, ProfileResolution> floodauth$profiles =
      floodauth$newProfileCache();

  @Unique
  private Cache<Pair<String, Xuid>, ProfileResolution> floodauth$newProfileCache() {
    return CacheBuilder.newBuilder()
        .expireAfterAccess(Duration.ofMinutes(10))
        .maximumSize(256)
        .ticker(Ticker.systemTicker())
        .build();
  }

  @Override
  public final ProfileResolution floodauth$lookup(XboxProfileQuery query) {
    return query.cachedIn(floodauth$profiles);
  }
}
