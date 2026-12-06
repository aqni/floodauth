package io.github.aqni.floodauth.mixin;

import com.google.common.base.Ticker;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.profile.FloodgateProfiles;
import io.github.aqni.floodauth.profile.ProfileResolution;
import io.github.aqni.floodauth.profile.XuidProfileResolver;
import net.minecraft.server.players.ProfileResolver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Cache XUID profiles alongside vanilla's existing name/UUID resolution. */
@Mixin(ProfileResolver.Cached.class)
abstract class ProfileResolverMixin implements XuidProfileResolver {
  @Unique
  private final FloodgateProfiles floodauth$profiles =
      new FloodgateProfiles(this, Ticker.systemTicker());

  @Override
  public ProfileResolution floodauth$fetchByNameAndXuid(String name, Xuid xuid) {
    return floodauth$profiles.get(name, xuid);
  }
}
