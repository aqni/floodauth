package io.github.aqni.floodauth.mixin;

import io.github.aqni.floodauth.profile.FloodgateProfiles;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(MinecraftServer.class)
abstract class MinecraftServerMixin implements FloodgateProfiles.Owner {
  @Unique
  private final FloodgateProfiles floodauth$profiles =
      FloodgateProfiles.Owner.create((MinecraftServer) (Object) this);

  @Override
  public FloodgateProfiles floodauth$profiles() {
    return floodauth$profiles;
  }
}
