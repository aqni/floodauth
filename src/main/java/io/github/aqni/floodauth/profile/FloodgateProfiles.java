package io.github.aqni.floodauth.profile;

import com.google.common.cache.Cache;
import io.github.aqni.floodauth.auth.Xuid;
import net.minecraft.server.MinecraftServer;

/** Cached Xbox identities and properties for one Minecraft server. */
public interface FloodgateProfiles {
  static FloodgateProfiles of(MinecraftServer server) {
    return (FloodgateProfiles) server;
  }

  ProfileResolution get(String name, Xuid xuid);

  interface ServerCache extends FloodgateProfiles {
    @Override
    default ProfileResolution get(String name, Xuid xuid) {
      return floodauth$lookup(new XboxProfileQuery((MinecraftServer) this, name, xuid));
    }

    ProfileResolution floodauth$lookup(Query query);

    /** Only the profile package can supply an operation on the server's private cache. */
    sealed interface Query permits XboxProfileQuery {
      ProfileResolution cachedIn(Cache<Query, ProfileResolution> cache);
    }
  }
}
