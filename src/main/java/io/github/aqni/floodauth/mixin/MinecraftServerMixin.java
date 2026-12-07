package io.github.aqni.floodauth.mixin;

import io.github.aqni.floodauth.profile.FloodgateProfiles;
import io.github.aqni.floodauth.profile.ServerProfileHolder;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(MinecraftServer.class)
abstract class MinecraftServerMixin implements ServerProfileHolder {
  @Unique
  private final FloodgateProfiles floodauth$profiles =
      ProfileConstruction.Factory.floodauth$newProfiles((MinecraftServer) (Object) this);

  @Override
  public final FloodgateProfiles floodauth$profiles() {
    return floodauth$profiles;
  }
}
