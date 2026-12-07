package io.github.aqni.floodauth.profile;

/** Implemented by MinecraftServer to expose its construction-time profile cache. */
public interface ServerProfileHolder {
  FloodgateProfiles floodauth$profiles();
}
