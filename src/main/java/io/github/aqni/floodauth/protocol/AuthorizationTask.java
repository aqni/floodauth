package io.github.aqni.floodauth.protocol;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import module java.base;

import io.github.aqni.floodauth.auth.LoginTicket;
import io.github.aqni.floodauth.auth.XboxAuthorization;
import io.github.aqni.floodauth.auth.XboxAuthorization.DeviceGrant;
import io.github.aqni.floodauth.mixin.ConfigurationAccess;
import net.fabricmc.fabric.api.networking.v1.ServerConfigurationConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.minecraft.core.Holder;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.common.ClientboundClearDialogPacket;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.ClientboundShowDialogPacket;
import net.minecraft.network.protocol.common.ClientboundStoreCookiePacket;
import net.minecraft.network.protocol.common.ClientboundTransferPacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ConfigurationTask;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.util.Util;

/** A Fabric early task: C1 transfers instead of completing into world configuration. */
public final class AuthorizationTask implements ConfigurationTask {
  private static final Identifier CHECK =
      Identifier.fromNamespaceAndPath("floodauth", "check_auth");
  private static final Identifier CANCEL = Identifier.fromNamespaceAndPath("floodauth", "cancel");
  private static final int DISCONNECT_PING = 0xF100DA;

  private sealed interface State {
    boolean expired();
  }

  private record Starting(FutureTask<DeviceGrant> task, long deadline) implements State {
    @Override
    public boolean expired() {
      return System.nanoTime() - deadline >= 0;
    }
  }

  private record Ready(DeviceGrant grant) implements State {
    @Override
    public boolean expired() {
      return grant.remaining().isZero();
    }
  }

  private record Checking(DeviceGrant grant, Future<XboxAuthorization.CheckResult> task)
      implements State {
    @Override
    public boolean expired() {
      return grant.remaining().isZero();
    }
  }

  private record Transferring(long deadline) implements State {
    @Override
    public boolean expired() {
      return System.nanoTime() - deadline >= 0;
    }
  }

  private record Disconnecting(DisconnectionDetails details, long deadline) implements State {
    @Override
    public boolean expired() {
      return deadline != 0 && System.nanoTime() - deadline >= 0;
    }
  }

  private final MinecraftServer server;
  private final Connection connection;
  private final ServerConfigurationPacketListenerImpl listener;
  private final XboxAuthorization authorizations;
  private final LoginTicket tickets;
  private State state;

  public static void register(XboxAuthorization authorizations, LoginTicket tickets) {
    ServerConfigurationConnectionEvents.BEFORE_CONFIGURE.register((listener, server) -> {
      if (ConnectionContext.method(listener) == ConnectionContext.Method.AUTHORIZATION)
        listener.addTask(new AuthorizationTask(server, listener, authorizations, tickets));
    });
    ServerConfigurationConnectionEvents.DISCONNECT.register((listener, server) -> {
      var task = get(listener);
      if (task != null) task.close();
    });
  }

  private AuthorizationTask(
      MinecraftServer server,
      ServerConfigurationPacketListenerImpl listener,
      XboxAuthorization authorizations,
      LoginTicket tickets) {
    this.server = server;
    this.listener = listener;
    this.connection = listener.getPacketContext().orElseThrow(PacketContext.CONNECTION);
    this.authorizations = authorizations;
    this.tickets = tickets;
    state = new Starting(new FutureTask<>(authorizations::begin), afterSeconds(10));
  }

  @Override
  public void start(Consumer<Packet<?>> sender) {
    server.execute(() -> {
      if (current() && state instanceof Starting starting) Util.ioPool().execute(starting.task());
    });
  }

  private boolean accepts() {
    var current = state;
    return !(current instanceof Transferring || current instanceof Disconnecting)
        && !current.expired()
        && current();
  }

  private void show(DeviceGrant grant, String status) {
    listener.send(
        new ClientboundShowDialogPacket(
            Holder.direct(AuthorizationDialog.create(grant.prompt(), status, CHECK, CANCEL))));
  }

  /** Called after vanilla's packet-thread check. */
  public void handleAction(Identifier action, boolean hasPayload) {
    if (!accepts()) return;
    if (hasPayload) reject("Unexpected authentication action");
    else if (action.equals(CANCEL)) reject("Authentication cancelled");
    else if (!action.equals(CHECK)) reject("Unknown authentication action");
    else if (state instanceof Ready ready) {
      listener.send(ClientboundClearDialogPacket.INSTANCE);
      var service = authorizations;
      var grant = ready.grant();
      state = new Checking(grant, submit(() -> service.check(grant)));
    }
  }

  /** Vanilla owns task ticking and keep-alives; consume completion before checking expiration. */
  @Override
  public boolean tick() {
    if (!current()) {
      cancelTask();
      return false;
    }
    var current = state;
    try {
      // Consume a completed authorization even when delivery was queued past its deadline.
      if (current instanceof Starting starting && starting.task().isDone())
        ready(starting.task().get(), AuthorizationDialog.INSTRUCTIONS);
      else if (current instanceof Checking checking && checking.task().isDone())
        checked(checking.task().get());
      else if (current.expired()) {
        if (current instanceof Disconnecting ending) finishDisconnect(ending.details());
        else
          reject(
              current instanceof Ready || current instanceof Checking
                  ? "Device code expired"
                  : "Connection timed out");
      }
    } catch (GeneralSecurityException | IOException error) {
      LOGGER.error("Login ticket signing failed", error);
      reject("Cannot sign login ticket");
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      reject("Authentication operation interrupted");
    } catch (ExecutionException | RuntimeException error) {
      reject(error);
    }
    return false; // C1 transfers; it must never advance into world configuration.
  }

  private boolean current() {
    return listener.isAcceptingMessages()
        && connection.getPacketListener() == listener
        && get(listener) == this;
  }

  private void ready(DeviceGrant grant, String message) {
    if (grant.remaining().isZero()) {
      reject("Device code expired");
      return;
    }
    state = new Ready(grant);
    show(grant, message);
  }

  private void checked(XboxAuthorization.CheckResult result)
      throws GeneralSecurityException, IOException {
    switch (result) {
      case XboxAuthorization.Waiting(var reason, var next) ->
          ready(next, AuthorizationDialog.status(reason));
      case XboxAuthorization.Issued(var xuid, var gamertag) ->
          handoff(tickets.sign(xuid, gamertag));
    }
  }

  private void handoff(byte[] credential) {
    var address = listener.getPacketContext().orElseThrow(ConnectionContext.DESTINATION);
    state = new Transferring(afterSeconds(5));
    listener.send(
        new ClientboundStoreCookiePacket(LoginCookies.METHOD, LoginCookies.restoreMarker()));
    listener.send(new ClientboundStoreCookiePacket(LoginCookies.TICKET, credential));
    listener.send(
        new ClientboundTransferPacket(address.getHostString(), address.getPort()),
        future -> {
          if (!future.isSuccess())
            server.execute(() -> {
              if (current()) reject("Transfer write failed");
            });
        });
  }

  /** Returns true when native disconnect has been deferred. */
  public boolean disconnect(DisconnectionDetails details) {
    if (!server.isSameThread()) {
      server.execute(() -> listener.disconnect(details));
      return true;
    }
    if (state instanceof Disconnecting ending) return ending.deadline() != 0;
    cancelTask();
    state = new Disconnecting(details, afterSeconds(5));
    listener.send(ClientboundClearDialogPacket.INSTANCE);
    listener.send(new ClientboundPingPacket(DISCONNECT_PING));
    return true;
  }

  private void finishDisconnect(DisconnectionDetails details) {
    // Zero hands the remaining close sequence back to vanilla without another dialog round trip.
    state = new Disconnecting(details, 0);
    listener.disconnect(details);
  }

  public boolean handlePong(ServerboundPongPacket packet) {
    if (packet.getId() != DISCONNECT_PING) return false;
    PacketUtils.ensureRunningOnSameThread(packet, listener, server.packetProcessor());
    if (!(state instanceof Disconnecting ending)) return false;
    finishDisconnect(ending.details());
    return true;
  }

  private void close() {
    server.execute(this::cancelTask);
  }

  private void cancelTask() {
    if (state instanceof Starting starting) starting.task().cancel(true);
    else if (state instanceof Checking checking) checking.task().cancel(true);
  }

  private static <T> Future<T> submit(Callable<T> action) {
    var task = new FutureTask<>(action);
    Util.ioPool().execute(task);
    return task;
  }

  private static long afterSeconds(int seconds) {
    return System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
  }

  private void reject(Throwable error) {
    while ((error instanceof CompletionException || error instanceof ExecutionException)
        && error.getCause() != null) error = error.getCause();
    if (error instanceof XboxAuthorization.Failure || error instanceof CancellationException)
      LOGGER.debug("Authorization ended: reason={}", error.getMessage());
    else LOGGER.warn("Authorization failed: exception={}", error.getClass().getName());
    String message = error.getMessage();
    reject(message == null || message.isBlank() ? error.getClass().getSimpleName() : message);
  }

  private void reject(String reason) {
    listener.disconnect(Component.literal("FloodAuth: " + reason));
  }

  @Override
  public Type type() {
    return TYPE;
  }

  private static final Type TYPE = new Type("floodauth:authorization");

  public static AuthorizationTask get(ServerCommonPacketListenerImpl listener) {
    return listener instanceof ServerConfigurationPacketListenerImpl configuration
            && ((ConfigurationAccess) configuration).floodauth$currentTask()
                instanceof AuthorizationTask task
        ? task
        : null;
  }
}
