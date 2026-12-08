package io.github.aqni.floodauth.mixin;

import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.profile.CachedFloodgateProfiles;
import io.github.aqni.floodauth.profile.FloodgateProfiles;
import io.github.aqni.floodauth.profile.ProfileResolution;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(MinecraftServer.class)
abstract class MinecraftServerMixin implements FloodgateProfiles {
  @Unique
  private final FloodgateProfiles floodauth$profiles =
      new CachedFloodgateProfiles((MinecraftServer) (Object) this);

  @Override
  public final ProfileResolution get(String gamertag, Xuid xuid) {
    return floodauth$profiles.get(gamertag, xuid);
  }
}
