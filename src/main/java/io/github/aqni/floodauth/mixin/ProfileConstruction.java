package io.github.aqni.floodauth.mixin;

import io.github.aqni.floodauth.profile.CachedFloodgateProfiles;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Only server construction needs access to the private profile cache constructor. */
final class ProfileConstruction {
  private ProfileConstruction() {}

  @Mixin(value = CachedFloodgateProfiles.class, remap = false)
  public interface Factory {
    @Invoker("<init>")
    static CachedFloodgateProfiles floodauth$newProfiles(MinecraftServer server) {
      throw new AssertionError();
    }
  }
}
