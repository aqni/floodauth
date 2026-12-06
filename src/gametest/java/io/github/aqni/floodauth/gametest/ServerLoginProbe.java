package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import io.github.aqni.floodauth.auth.XboxAuthorization;
import io.github.aqni.floodauth.protocol.AuthorizationTask;
import io.github.aqni.floodauth.protocol.ConnectionContext;
import io.github.aqni.floodauth.protocol.LoginFlow;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.geysermc.floodgate.api.FloodgateApi;

/** Inspects the live dedicated-server listeners without retaining disconnected players. */
final class ServerLoginProbe {
  private WeakReference<Connection> lastChecking;
  private WeakReference<Connection> lastResolution;
  private boolean resolutionHandled;

  static void deliverIssuedAfterExpiry(MinecraftServer server) {
    try {
      var listener =
          server.getConnection().getConnections().stream()
              .map(connection -> connection.getPacketListener())
              .map(candidate ->
                  candidate instanceof ServerCommonPacketListenerImpl common
                      ? AuthorizationTask.get(common)
                      : null)
              .filter(Objects::nonNull)
              .findFirst()
              .orElseThrow();
      var state = field(listener, "state");
      var task = (Future<?>) component(state, "task");
      var grant = (XboxAuthorization.DeviceGrant) component(state, "grant");
      check(grant.remaining().compareTo(Duration.ofSeconds(5)) <= 0, "Expected a short test grant");
      check(
          task.get(5, TimeUnit.SECONDS) instanceof XboxAuthorization.Issued,
          "Authorization did not finish before expiration");
      // Hold result delivery on the server thread until this already successful grant expires.
      Thread.sleep(grant.remaining().plusMillis(100));
      check(grant.remaining().isZero(), "Grant did not expire before result delivery");
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted delayed result delivery", error);
    } catch (ReflectiveOperationException | ExecutionException | TimeoutException error) {
      throw new AssertionError("Could not delay result delivery", error);
    }
  }

  static void expireNativeLogin(MinecraftServer server) {
    var listener =
        server.getConnection().getConnections().stream()
            .filter(Connection::isConnected)
            .map(connection -> connection.getPacketListener())
            .filter(ServerLoginPacketListenerImpl.class::isInstance)
            .findFirst()
            .orElseThrow();
    try {
      var tick = ServerLoginPacketListenerImpl.class.getDeclaredField("tick");
      tick.setAccessible(true);
      tick.setInt(listener, 600);
    } catch (ReflectiveOperationException error) {
      throw new AssertionError(error);
    }
  }

  void expireAuthentication() {
    var connection = lastResolution == null ? null : lastResolution.get();
    check(connection != null && connection.isConnected(), "Expected the pending identity lookup");
    var flow = LoginFlow.get((ServerLoginPacketListenerImpl) connection.getPacketListener());
    try {
      var deadline = flow.getClass().getDeclaredField("deadline");
      deadline.setAccessible(true);
      deadline.setLong(flow, System.nanoTime() - 1);
      ((CompletableFuture<?>) field(flow, "authentication"))
          .completeExceptionally(new TimeoutException("Connection timed out"));
    } catch (ReflectiveOperationException error) {
      throw new AssertionError("Could not expire Login authentication", error);
    }
  }

  LoginObservations.ServerState snapshot(
      MinecraftServer server, List<LoginObservations.Operation> operations) {
    for (var player : server.getPlayerList().getPlayers()) {
      check(
          LoginFlow.get(player.connection) == null,
          "PLAY retained the Login listener through its context");
      check(
          !FloodgateApi.getInstance().isFloodgatePlayer(player.getUUID()),
          "Java player was registered in Floodgate");
      check(
          player.getUUID().equals(player.getGameProfile().id()),
          "Server entity/Profile UUID mismatch");
    }
    record Pending(Connection connection, boolean configuration, String phase) {}
    var sessions =
        server.getConnection().getConnections().stream()
            .filter(Connection::isConnected)
            .map(connection -> {
              var listener = connection.getPacketListener();
              if (listener instanceof ServerLoginPacketListenerImpl login) {
                check(
                    login.getClass() == ServerLoginPacketListenerImpl.class,
                    "Login listener was replaced by a subclass");
                return activeState(login) ? new Pending(connection, false, phase(login)) : null;
              }
              if (listener instanceof ServerConfigurationPacketListenerImpl auth
                  && AuthorizationTask.get(auth) != null
                  && activeState(auth)) {
                check(
                    auth.getClass() == ServerConfigurationPacketListenerImpl.class,
                    "C1 Configuration listener was replaced by a subclass");
                check(LoginFlow.get(auth) == null, "C1 authorization retained LoginFlow");
                return new Pending(connection, true, phase(auth));
              }
              return null;
            })
            .filter(Objects::nonNull)
            .toList();
    sessions.stream()
        .filter(p -> p.phase().equals("CHECKING"))
        .findFirst()
        .ifPresent(p -> lastChecking = new WeakReference<>(p.connection()));
    sessions.stream()
        .filter(p -> p.phase().equals("RESOLVING"))
        .findFirst()
        .ifPresent(p -> observeResolution(server, p.connection()));
    var resolvingConnection = lastResolution == null ? null : lastResolution.get();
    var disconnect =
        resolvingConnection == null ? null : resolvingConnection.getDisconnectionDetails();
    return new LoginObservations.ServerState(
        List.copyOf(operations),
        sessions.size(),
        server.getPlayerList().getPlayers().stream()
            .collect(Collectors.toMap(p -> p.getUUID(), p -> p.getGameProfile().name())),
        (int)
            sessions.stream()
                .filter(p -> !p.phase().equals("CHECKING") && !p.phase().equals("RESOLVING"))
                .count(),
        sessions.stream().anyMatch(Pending::configuration),
        sessions.stream().anyMatch(p -> p.phase().equals("CHECKING")),
        obsolete(lastChecking),
        sessions.stream().anyMatch(p -> p.phase().equals("RESOLVING")),
        obsolete(lastResolution),
        resolutionHandled,
        disconnect == null ? null : disconnect.reason().getString(),
        server.isDedicatedServer(),
        server.usesAuthentication(),
        server.acceptsTransfers(),
        FabricLoader.getInstance().getEnvironmentType().name(),
        ProcessHandle.current().pid());
  }

  private void observeResolution(MinecraftServer server, Connection connection) {
    if (lastResolution != null && lastResolution.refersTo(connection)) return;
    var observed = new WeakReference<>(connection);
    lastResolution = observed;
    resolutionHandled = false;
    var listener = (ServerLoginPacketListenerImpl) connection.getPacketListener();
    // Queue the marker behind any server-thread work submitted by this authenticator.
    listener
        .getPacketContext()
        .set(
            TestServerBootstrap.AUTHENTICATOR_FINISHED,
            () ->
                server.execute(() -> {
                  if (lastResolution == observed) resolutionHandled = true;
                }));
  }

  /** Observations do not register or retain production connections. */
  private static boolean obsolete(WeakReference<Connection> reference) {
    if (reference == null) return false;
    var connection = reference.get();
    return connection == null
        || !connection.isConnected()
        || !(connection.getPacketListener() instanceof ServerConfigurationPacketListenerImpl
            || connection.getPacketListener() instanceof ServerLoginPacketListenerImpl)
        || !activeState(connection.getPacketListener());
  }

  static Object field(Object owner, String name) throws ReflectiveOperationException {
    var field = owner.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(owner);
  }

  private static Object component(Object record, String name) throws ReflectiveOperationException {
    var accessor = record.getClass().getDeclaredMethod(name);
    accessor.setAccessible(true);
    return accessor.invoke(record);
  }

  private static String phase(Object owner) {
    try {
      if (owner == null) return "Native";
      if (owner instanceof ServerConfigurationPacketListenerImpl configuration)
        return phase(AuthorizationTask.get(configuration));
      if (owner instanceof ServerLoginPacketListenerImpl login) {
        var flow = LoginFlow.get(login);
        if (flow == null) return "Native";
        if (ConnectionContext.method(login) == ConnectionContext.Method.AUTHORIZATION)
          return "Authorizing";
        return field(login, "state").toString().equals("AUTHENTICATING")
                && field(flow, "cookie") == null
                && (long) field(flow, "deadline") != 0
            ? "RESOLVING"
            : "Native";
      }
      var name = field(owner, "state").getClass().getSimpleName();
      return switch (name) {
        case "Starting" -> "STARTING";
        case "AwaitingPoll" -> "ACTIVE";
        case "Checking" -> "CHECKING";
        default -> name;
      };
    } catch (ReflectiveOperationException error) {
      throw new AssertionError(error);
    }
  }

  private static boolean activeState(Object owner) {
    if (owner instanceof ServerConfigurationPacketListenerImpl configuration)
      return activeState(AuthorizationTask.get(configuration));
    String phase = phase(owner);
    if (phase.equals("Authorizing")) return true;
    if (!List.of("STARTING", "ACTIVE", "CHECKING", "RESOLVING").contains(phase)) return false;
    try {
      var flow = owner instanceof ServerLoginPacketListenerImpl login ? LoginFlow.get(login) : null;
      if (owner instanceof ServerLoginPacketListenerImpl && flow == null) return false;
      long deadline = flow != null ? (long) field(flow, "deadline") : 0;
      return owner instanceof ServerLoginPacketListenerImpl
          ? System.nanoTime() - deadline < 0
          : !(boolean) component(field(owner, "state"), "expired");
    } catch (ReflectiveOperationException error) {
      throw new AssertionError(error);
    }
  }
}
