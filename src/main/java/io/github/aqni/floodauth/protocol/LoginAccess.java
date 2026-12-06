package io.github.aqni.floodauth.protocol;

import com.mojang.authlib.GameProfile;

/** Narrow bridge between the native authenticator, the connection flow and vanilla Login. */
public interface LoginAccess {
  void floodauth$acceptProfile(GameProfile profile);
}
