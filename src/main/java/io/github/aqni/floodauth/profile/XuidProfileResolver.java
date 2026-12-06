package io.github.aqni.floodauth.profile;

import io.github.aqni.floodauth.auth.Xuid;
import net.minecraft.server.players.ProfileResolver;

/** XUID resolution on the server's vanilla resolver, without Floodgate player registration. */
public interface XuidProfileResolver extends ProfileResolver {
  /** Resolve or reject a verified identity; run off the server thread, like fetchById. */
  ProfileResolution floodauth$fetchByNameAndXuid(String name, Xuid xuid);
}
