package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.FloodAuthConfig.FILE_NAME;
import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import com.google.gson.Gson;
import com.mojang.authlib.GameProfile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

/** Reuses Loom's launch configuration/classpath; owns exactly one isolated server process. */
final class TestServer implements AutoCloseable {
  private static final Gson JSON =
      new com.google.gson.GsonBuilder()
          .registerTypeAdapter(
              com.mojang.authlib.properties.PropertyMap.class,
              new com.mojang.authlib.properties.PropertyMap.Serializer())
          .create();
  private final Path directory;
  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private Process process;
  private URI control;

  TestServer(
      ClientGameTestContext context, OAuthFixture oauth, LinkApiFixture links, boolean online) {
    directory =
        Path.of(online ? "dedicated-server-online" : "dedicated-server-offline").toAbsolutePath();
    try {
      Files.createDirectories(directory);
      Files.createDirectories(directory.resolve("config"));
      // Exercise native profile discovery on every isolated run, without a previous run's name
      // cache.
      Files.deleteIfExists(directory.resolve("usercache.json"));
      Files.writeString(
          directory.resolve("config").resolve(FILE_NAME),
          """
          # Omitted settings must come from the bundled Properties defaults.
          enabled=true
          clientId=%s
          """
              .formatted(OAuthFixture.CLIENT_ID));
      Files.copy(Path.of("eula.txt"), directory.resolve("eula.txt"));
      Files.writeString(
          directory.resolve("server.properties"),
          """
          server-ip=127.0.0.1
          server-port=25566
          online-mode=%s
          accepts-transfers=true
          enforce-secure-profile=true
          white-list=true
          max-players=4
          view-distance=2
          simulation-distance=2
          level-name=gametest-world
          level-type=minecraft:flat
          pause-when-empty-seconds=-1
          """
              .formatted(online));
      var portFile = directory.resolve("control-port");
      // DLI consumes its system properties; the original JVM arguments retain Loom's config path.
      String launchConfig =
          java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
              .filter(a -> a.startsWith("-Dfabric.dli.config="))
              .findFirst()
              .orElseThrow();
      var arguments =
          List.of(
              launchConfig,
              "-Dfabric.dli.env=server",
              "-Dfabric.dli.main=net.fabricmc.loader.impl.launch.knot.KnotServer",
              "-Dfloodauth.test.oauthUrl=" + oauth.baseUrl(),
              "-Dfloodauth.test.linkUrl=" + links.url(),
              "-Dfloodauth.test.skinUrl=" + oauth.skins.url(),
              "-Dfloodauth.test.controlFile=" + portFile,
              "--enable-native-access=ALL-UNNAMED",
              "--sun-misc-unsafe-memory-access=allow",
              "-cp",
              System.getProperty("java.class.path"),
              "net.fabricmc.devlaunchinjector.Main",
              "nogui");
      // Windows command lines cannot hold Minecraft's full classpath. Java argument files can.
      var argumentFile = directory.resolve("launch.args");
      Files.writeString(
          argumentFile,
          arguments.stream()
              .map(a -> "\"" + a.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
              .collect(java.util.stream.Collectors.joining("\n")));
      process =
          new ProcessBuilder(
                  ProcessHandle.current().info().command().orElseThrow(), "@" + argumentFile)
              .directory(directory.toFile())
              .redirectErrorStream(true)
              .redirectOutput(directory.resolve("server.log").toFile())
              .start();
      long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
      context.waitFor(
          c -> {
            check(
                process.isAlive(),
                "Dedicated server exited; see " + directory.resolve("server.log"));
            check(System.nanoTime() < deadline, "Dedicated server startup timed out");
            return Files.exists(portFile);
          },
          ClientGameTestContext.NO_TIMEOUT);
      control = URI.create("http://127.0.0.1:" + Files.readString(portFile));
      var state = state();
      check(
          state.pid() == process.pid()
              && state.pid() != ProcessHandle.current().pid()
              && state.environment().equals("SERVER")
              && state.dedicated()
              && state.online() == online
              && state.transfers(),
          "Unexpected isolated server environment or online-mode");
      org.slf4j.LoggerFactory.getLogger("floodauth-test")
          .info(
              "Independent login server ready: clientPid={}, serverPid={}, online-mode={}",
              ProcessHandle.current().pid(),
              state.pid(),
              online);
    } catch (Exception | AssertionError error) {
      try {
        close();
      } catch (Exception | AssertionError cleanup) {
        error.addSuppressed(cleanup);
      }
      throw new AssertionError("Could not start isolated test server", error);
    }
  }

  LoginObservations.ServerState state() {
    return JSON.fromJson(request("/state", ""), LoginObservations.ServerState.class);
  }

  int floodgatePlayers() {
    return Integer.parseInt(request("/floodgate-player-count", ""));
  }

  GameProfile profile(UUID id) {
    return JSON.fromJson(request("/profile", id.toString()), GameProfile.class);
  }

  void invalidateXuidCache() {
    request("/invalidate-xuid-cache", "");
  }

  void requireLink(boolean required) {
    request("/require-link", Boolean.toString(required));
  }

  String log() {
    try {
      return Files.readString(directory.resolve("server.log"));
    } catch (java.io.IOException error) {
      throw new java.io.UncheckedIOException(error);
    }
  }

  byte[] ticket() {
    return ticket(LinkApiFixture.XUID);
  }

  byte[] ticket(long xuid) {
    return ticket(Long.toString(xuid));
  }

  byte[] ticket(String gamertagOrXuid) {
    return Base64.getDecoder().decode(request("/ticket", gamertagOrXuid));
  }

  com.google.gson.JsonObject inspectTicket(byte[] ticket) {
    return com.google.gson.JsonParser.parseString(
            request("/inspect-ticket", Base64.getEncoder().encodeToString(ticket)))
        .getAsJsonObject();
  }

  void expireAuthentication() {
    request("/expire-authentication", "");
  }

  void deliverIssuedAfterExpiry() {
    request("/deliver-issued-after-expiry", "");
  }

  void expireNativeLogin() {
    request("/expire-native-login", "");
  }

  int nativeLoginTimeouts() {
    return Integer.parseInt(request("/native-login-timeouts", ""));
  }

  void waitFor(ClientGameTestContext context, Predicate<LoginObservations.ServerState> predicate) {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    do {
      var state = state();
      if (predicate.test(state)) return;
      check(System.nanoTime() < deadline, "Timed out waiting for dedicated server state: " + state);
      context.waitTick();
    } while (true);
  }

  void verifyPlayerFiles(UUID temporary) {
    var data = directory.resolve("gametest-world/players/data");
    check(
        Files.exists(data.resolve(LoginObservations.FINAL.id() + ".dat"))
            && Files.exists(data.resolve(LinkApiFixture.LINKED.id() + ".dat")),
        "Missing final player data");
    check(!Files.exists(data.resolve(temporary + ".dat")), "Authentication identity was persisted");
  }

  private String request(String path, String body) {
    try {
      var response =
          http.send(
              HttpRequest.newBuilder(control.resolve(path))
                  .timeout(Duration.ofSeconds(10))
                  .POST(HttpRequest.BodyPublishers.ofString(body))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      check(
          response.statusCode() == 200,
          "Test server command failed: " + path + "; see " + directory.resolve("server.log"));
      return response.body();
    } catch (java.io.IOException error) {
      throw new java.io.UncheckedIOException(error);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new AssertionError(error);
    }
  }

  @Override
  public void close() {
    try {
      if (process != null && process.isAlive()) {
        process.outputWriter().append("stop\n").flush();
        check(process.waitFor(15, TimeUnit.SECONDS), "Dedicated server did not stop");
      }
      if (process != null && control != null)
        check(process.exitValue() == 0, "Dedicated server exited unsuccessfully");
    } catch (java.io.IOException error) {
      throw new java.io.UncheckedIOException(error);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new AssertionError(error);
    } finally {
      if (process != null && process.isAlive()) process.destroyForcibly();
      http.close();
    }
  }
}
