package io.github.aqni.floodauth.profile;

import io.github.aqni.floodauth.auth.Xuid;
import net.minecraft.server.MinecraftServer;

/** Cached Xbox identities and properties for one Minecraft server. */
public interface FloodgateProfiles {
  static FloodgateProfiles of(MinecraftServer server) {
    return (FloodgateProfiles) server;
  }

  default ProfileResolution get(String name, Xuid xuid) {
    return floodauth$lookup(new XboxProfileQuery((MinecraftServer) this, name, xuid));
  }

  /** Mixin bridge for applying a profile-package query to this server's private cache. */
  ProfileResolution floodauth$lookup(XboxProfileQuery query);
}
