package io.github.aqni.floodauth.protocol;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import module java.base;

import io.github.aqni.floodauth.auth.LoginTicket;
import io.github.aqni.floodauth.auth.XboxAuthorization;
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

/** The sole vanilla Configuration task for a connection awaiting Xbox authorization. */
public final class AuthorizationTask implements ConfigurationTask {
  private static final Identifier CANCEL = Identifier.fromNamespaceAndPath("floodauth", "cancel");
  private static final int DISCONNECT_PING = 0xF100DA;

  private sealed interface State {}

  private record Authorizing(long deadline, String timeoutReason) implements State {}

  private record Transferring(long deadline) implements State {}

  private record ClearingDialog(DisconnectionDetails reason, long deadline) implements State {}

  private enum Closed implements State {
    INSTANCE
  }

  private final MinecraftServer server;
  private final Connection connection;
  private final ServerConfigurationPacketListenerImpl listener;
  private final FutureTask<XboxAuthorization.Issued> authorization;
  private final LoginTicket tickets;
  private State state = new Authorizing(afterSeconds(10), "Connection timed out");

  AuthorizationTask(
      MinecraftServer server,
      Connection connection,
      ServerConfigurationPacketListenerImpl listener,
      XboxAuthorization authorizations,
      LoginTicket tickets) {
    this.server = server;
    this.listener = listener;
    this.connection = connection;
    this.tickets = tickets;
    authorization =
        new FutureTask<>(
            () -> authorizations.authorize(prompt -> server.execute(() -> showPrompt(prompt))));
  }

  @Override
  public void start(Consumer<Packet<?>> sender) {
    server.execute(() -> {
      if (current() && state instanceof Authorizing)
        Thread.ofVirtual().name("FloodAuth Xbox authorization").start(authorization);
    });
  }

  /** Called after vanilla's packet-thread check. */
  public void handleAction(Identifier action, boolean hasPayload) {
    if (!(state instanceof Authorizing auth)
        || System.nanoTime() - auth.deadline() >= 0
        || !current()) return;
    if (hasPayload) reject("Unexpected authentication action");
    else if (action.equals(CANCEL)) reject("Authentication cancelled");
    else reject("Unknown authentication action");
  }

  /** Vanilla owns task ticking and keep-alives; consume completion before checking expiration. */
  @Override
  public boolean tick() {
    if (!current()) {
      authorization.cancel(true);
      return false;
    }
    try {
      // A verified identity may have been ready before a delayed server tick.
      long now = System.nanoTime();
      switch (state) {
        case Authorizing auth -> {
          switch (authorization.state()) {
            case SUCCESS -> {
              var issued = authorization.resultNow();
              handoff(tickets.sign(issued.xuid(), issued.gamertag()));
            }
            case FAILED -> reject(authorization.exceptionNow());
            case CANCELLED -> reject("Authentication cancelled");
            case RUNNING -> {
              if (now - auth.deadline() >= 0) reject(auth.timeoutReason());
            }
          }
        }
        case Transferring transfer -> {
          if (now - transfer.deadline() >= 0) reject("Connection timed out");
        }
        case ClearingDialog closing -> {
          if (now - closing.deadline() >= 0) finishDisconnect(closing);
        }
        case Closed ignored -> {}
      }
    } catch (GeneralSecurityException | IOException error) {
      LOGGER.error("Login ticket signing failed", error);
      reject("Cannot sign login ticket");
    } catch (RuntimeException error) {
      reject(error);
    }
    return false; // C1 transfers; it must never advance into world configuration.
  }

  private boolean current() {
    return listener.isAcceptingMessages()
        && connection.getPacketListener() == listener
        && get(listener) == this;
  }

  private void showPrompt(XboxAuthorization.Prompt prompt) {
    if (!current() || !(state instanceof Authorizing)) return;
    state = new Authorizing(prompt.expiresAtNanos(), "Device code expired");
    if (System.nanoTime() - prompt.expiresAtNanos() < 0) {
      listener.send(
          new ClientboundShowDialogPacket(
              Holder.direct(AuthorizationDialog.create(prompt, CANCEL))));
    }
  }

  private void handoff(byte[] credential) {
    var address = Objects.requireNonNull(ConnectionContext.of(connection).destination);
    state = new Transferring(afterSeconds(5));
    listener.send(
        new ClientboundStoreCookiePacket(LoginCookies.METHOD, LoginCookies.restoreMarker()));
    listener.send(new ClientboundStoreCookiePacket(LoginCookies.TICKET, credential));
    listener.send(
        new ClientboundTransferPacket(address.getHostString(), address.getPort()),
        future -> {
          if (!future.isSuccess())
            server.execute(() -> {
              if (current() && state instanceof Transferring) reject("Transfer write failed");
            });
        });
  }

  /** Returns true when native disconnect has been deferred. */
  public boolean disconnect(DisconnectionDetails details) {
    if (!server.isSameThread()) {
      server.execute(() -> {
        if (current()) listener.disconnect(details);
      });
      return true;
    }
    if (state == Closed.INSTANCE) return false;
    if (state instanceof ClearingDialog) return true;
    authorization.cancel(true);
    state = new ClearingDialog(details, afterSeconds(5));
    listener.send(ClientboundClearDialogPacket.INSTANCE);
    listener.send(new ClientboundPingPacket(DISCONNECT_PING));
    return true;
  }

  private void finishDisconnect(ClearingDialog closing) {
    state = Closed.INSTANCE;
    listener.disconnect(closing.reason());
  }

  public boolean handlePong(ServerboundPongPacket packet) {
    if (packet.getId() != DISCONNECT_PING) return false;
    PacketUtils.ensureRunningOnSameThread(packet, listener, server.packetProcessor());
    if (!(state instanceof ClearingDialog closing)) return false;
    finishDisconnect(closing);
    return true;
  }

  private static long afterSeconds(int seconds) {
    return System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
  }

  private void reject(Throwable error) {
    if (error instanceof XboxAuthorization.Failure || error instanceof CancellationException)
      LOGGER.debug("Authorization ended: reason={}", error.getMessage());
    else LOGGER.warn("Authorization failed: exception={}", error.getClass().getName());
    reject(
        error instanceof XboxAuthorization.Failure ? error.getMessage() : "Authentication failed");
  }

  private void reject(String reason) {
    listener.disconnect(Component.literal("FloodAuth: " + reason));
  }

  @Override
  public Type type() {
    return TYPE;
  }

  private static final Type TYPE = new Type("floodauth:authorization");

  public interface Owner {
    void floodauth$startAuthorization(AuthorizationTask task);

    AuthorizationTask floodauth$authorizationTask();
  }

  public void close() {
    authorization.cancel(true);
  }

  public static AuthorizationTask get(ServerCommonPacketListenerImpl listener) {
    return listener instanceof Owner owner ? owner.floodauth$authorizationTask() : null;
  }
}
