package io.github.aqni.floodauth.protocol;

import com.mojang.authlib.GameProfile;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;

/** Narrow bridge between the native authenticator, the connection flow and vanilla Login. */
public interface LoginAccess {
  LoginFlow floodauth$flow();

  LoginMethod floodauth$method();

  void floodauth$resumeHello(ServerboundHelloPacket hello, LoginMethod method);

  void floodauth$acceptProfile(GameProfile profile);
}
