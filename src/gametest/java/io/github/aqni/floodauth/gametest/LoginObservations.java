package io.github.aqni.floodauth.gametest;

import com.mojang.authlib.GameProfile;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.resources.Identifier;

/** Client protocol observations and the data records returned by the server test endpoint. */
public final class LoginObservations {
  public static final String TEXTURE_VALUE = "eyJ0ZXh0dXJlcyI6e319";
  public static final String TEXTURE_SIGNATURE = "test-signature";
  public static final com.mojang.authlib.properties.PropertyMap PROPERTIES =
      new com.mojang.authlib.properties.PropertyMap(
          com.google.common.collect.ImmutableMultimap.of(
              "textures",
              new com.mojang.authlib.properties.Property(
                  "textures", TEXTURE_VALUE, TEXTURE_SIGNATURE)));
  public static final Identifier COOKIE = Identifier.fromNamespaceAndPath("floodauth", "handoff");
  public static final Identifier METHOD =
      Identifier.fromNamespaceAndPath("floodauth", "login_method");
  public static final GameProfile JAVA =
      new GameProfile(UUID.fromString("12345678-1234-4234-8234-123456789abc"), "JavaProbe");
  public static final GameProfile FINAL =
      new GameProfile(UUID.fromString("00000000-0000-0000-0000-00000000002a"), ".MockXbox");

  public record Operation(String name, UUID uuid) {}

  public record ServerState(
      List<Operation> operations,
      int activeSessions,
      Map<UUID, String> players,
      int authConnections,
      boolean authenticationConfiguration,
      boolean checking,
      boolean checkingObsolete,
      boolean resolving,
      boolean queryObsolete,
      boolean resolutionHandled,
      String resolutionDisconnectReason,
      boolean dedicated,
      boolean online,
      boolean transfers,
      String environment,
      long pid) {}

  public static final List<GameProfile> profiles = new CopyOnWriteArrayList<>();
  public static final List<String> packets = new CopyOnWriteArrayList<>();
  public static volatile byte[] ticket;

  private LoginObservations() {}

  public static void reset() {
    profiles.clear();
    packets.clear();
    ticket = null;
  }

  public static void check(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
