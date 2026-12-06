package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.gametest.LoginObservations.check;
import static io.github.aqni.floodauth.gametest.ServerLoginProbe.field;

import com.google.gson.Gson;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.aqni.floodauth.FloodAuthMod;
import io.github.aqni.floodauth.auth.LoginTicket;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.protocol.LoginFlow;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.UserWhiteListEntry;

/**
 * Fixed test commands, present only in the gametest mod and bound to an ephemeral loopback port.
 */
public final class TestServerBootstrap implements DedicatedServerModInitializer {
  public static final PacketContext.Key<Runnable> AUTHENTICATOR_FINISHED =
      PacketContext.key(
          Identifier.fromNamespaceAndPath("floodauth-test", "authenticator_finished"));

  private static final Gson JSON =
      new com.google.gson.GsonBuilder()
          .registerTypeAdapter(
              com.mojang.authlib.properties.PropertyMap.class,
              new com.mojang.authlib.properties.PropertyMap.Serializer())
          .create();
  private static final List<LoginObservations.Operation> OPERATIONS = new CopyOnWriteArrayList<>();
  private static int nativeLoginTimeouts;

  public static void observeNativeLoginTimeout() {
    nativeLoginTimeouts++;
  }

  private final ServerLoginProbe login = new ServerLoginProbe();

  public static void recordOperation(String name, UUID uuid) {
    OPERATIONS.add(new LoginObservations.Operation(name, uuid));
  }

  @Override
  public void onInitializeServer() {
    // Loading this test mod during an ordinary runServer must not change that server.
    String portFile = System.getProperty("floodauth.test.controlFile");
    if (portFile == null) return;
    net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents.QUERY_START.register(
        (listener, server, sender, synchronizer) -> {
          try {
            var profile = (com.mojang.authlib.GameProfile) field(listener, "authenticatedProfile");
            recordOperation("query", profile.id());
          } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
          }
        });
    net.fabricmc.fabric.api.networking.v1.ServerConfigurationConnectionEvents.CONFIGURE.register(
        (listener, server) -> {
          check(
              LoginFlow.get(listener) == null,
              "Configuration retained LoginFlow after the early event");
          recordOperation("configuration-event", listener.getOwner().id());
        });
    ServerLifecycleEvents.SERVER_STARTED.register(server -> {
      net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents.DISCONNECT.register(
          (listener, owner) ->
              owner.execute(() ->
                  check(
                      LoginFlow.get(listener) == null,
                      "Disconnected Login retained its authentication flow")));
      var mod =
          FabricLoader.getInstance()
              .getEntrypointContainers("server", DedicatedServerModInitializer.class)
              .stream()
              .filter(entry -> entry.getProvider().getMetadata().getId().equals("floodauth"))
              .map(entry -> (FloodAuthMod) entry.getEntrypoint())
              .findFirst()
              .orElseThrow();
      var tickets = mod.tickets();
      check(tickets != null, "Server-only FloodAuth did not initialize");
      for (var profile :
          List.of(
              LoginObservations.FINAL,
              LinkApiFixture.LINKED,
              LinkApiFixture.FALLBACK,
              LoginObservations.JAVA)) {
        server.getPlayerList().getWhiteList().add(new UserWhiteListEntry(new NameAndId(profile)));
      }
      // Control requests submit work to the server. Advertise the port once it drains that queue.
      server.schedule(
          server.wrapRunnable(() -> {
            try {
              var control = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
              control.createContext("/", exchange -> handle(server, tickets, exchange));
              control.start();
              ServerLifecycleEvents.SERVER_STOPPED.register(s -> control.stop(0));
              Files.writeString(
                  Path.of(portFile), Integer.toString(control.getAddress().getPort()));
            } catch (java.io.IOException error) {
              throw new java.io.UncheckedIOException(error);
            }
          }));
    });
  }

  private void handle(MinecraftServer server, LoginTicket tickets, HttpExchange exchange)
      throws java.io.IOException {
    try {
      String input = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      String response =
          switch (exchange.getRequestURI().getPath()) {
            case "/state" ->
                server
                    .submit(() -> JSON.toJson(login.snapshot(server, OPERATIONS)))
                    .get(5, TimeUnit.SECONDS);
            case "/profile" ->
                JSON.toJson(
                    server
                        .services()
                        .profileResolver()
                        .fetchById(UUID.fromString(input))
                        .orElse(null));
            case "/invalidate-xuid-cache" -> {
              ((com.google.common.cache.Cache<?, ?>)
                      field(server.services().profileResolver(), "floodauth$profileCacheByXuid"))
                  .invalidateAll();
              yield "";
            }
            case "/require-link" -> {
              var linking =
                  ((io.github.aqni.floodauth.mixin.FloodgateAccess)
                          org.geysermc.floodgate.api.FloodgateApi.getInstance())
                      .config()
                      .getPlayerLink();
              var required = linking.getClass().getDeclaredField("requireLink");
              required.setAccessible(true);
              required.setBoolean(linking, Boolean.parseBoolean(input));
              ((com.google.common.cache.Cache<?, ?>)
                      field(server.services().profileResolver(), "floodauth$profileCacheByXuid"))
                  .invalidateAll();
              yield "";
            }
            case "/floodgate-player-count" ->
                server
                    .submit(() ->
                        Integer.toString(
                            org.geysermc.floodgate.api.FloodgateApi.getInstance().getPlayerCount()))
                    .get(5, TimeUnit.SECONDS);
            case "/native-login-timeouts" ->
                server.submit(() -> Integer.toString(nativeLoginTimeouts)).get(5, TimeUnit.SECONDS);
            case "/delay-result-delivery" -> {
              server
                  .submit(() -> {
                    try {
                      TimeUnit.SECONDS.sleep(Integer.parseInt(input));
                    } catch (InterruptedException error) {
                      Thread.currentThread().interrupt();
                      throw new AssertionError(error);
                    }
                  })
                  .get(10, TimeUnit.SECONDS);
              yield "";
            }
            case "/expire-native-login" -> {
              server
                  .submit(() -> ServerLoginProbe.expireNativeLogin(server))
                  .get(5, TimeUnit.SECONDS);
              yield "";
            }
            case "/expire-authentication" -> {
              server.submit(login::expireAuthentication).get(5, TimeUnit.SECONDS);
              yield "";
            }
            case "/ticket" -> {
              boolean named = !input.matches("[0-9]+");
              long xuid = named ? LinkApiFixture.XUID : Long.parseLong(input);
              check(
                  xuid == LinkApiFixture.XUID || xuid >= 50 && xuid <= 57,
                  "Unknown fixture identity");
              yield server
                  .submit(() -> {
                    var profile =
                        new com.mojang.authlib.GameProfile(new UUID(0, xuid), ".MockXbox");
                    server
                        .getPlayerList()
                        .getWhiteList()
                        .add(new UserWhiteListEntry(new NameAndId(profile)));
                    try {
                      return Base64.getEncoder()
                          .encodeToString(tickets.sign(new Xuid(xuid), named ? input : "MockXbox"));
                    } catch (java.security.GeneralSecurityException | java.io.IOException error) {
                      throw new java.util.concurrent.CompletionException(error);
                    }
                  })
                  .get(5, TimeUnit.SECONDS);
            }
            case "/inspect-ticket" -> {
              var ticket = tickets.verify(Base64.getDecoder().decode(input));
              var json = new com.google.gson.JsonObject();
              json.addProperty("xuid", ticket.xuid().toString());
              json.addProperty("gamertag", ticket.gamertag());
              yield json.toString();
            }
            default -> throw new IllegalArgumentException("Unknown test command");
          };
      byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, bytes.length);
      try (var output = exchange.getResponseBody()) {
        output.write(bytes);
      }
    } catch (Exception | AssertionError error) {
      error.printStackTrace();
      exchange.sendResponseHeaders(500, -1);
    } finally {
      exchange.close();
    }
  }
}
