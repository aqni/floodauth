package io.github.aqni.floodauth.profile;

import io.github.aqni.floodauth.auth.Xuid;
import net.minecraft.server.MinecraftServer;

/** Cached Xbox identities and properties for one Minecraft server. */
public interface FloodgateProfiles {
  static FloodgateProfiles of(MinecraftServer server) {
    return (FloodgateProfiles) server;
  }

  ProfileResolution get(String gamertag, Xuid xuid);
}
