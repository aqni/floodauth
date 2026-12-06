package io.github.aqni.floodauth.protocol;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import module java.base;

import io.github.aqni.floodauth.auth.LoginTicket;
import io.github.aqni.floodauth.auth.XboxAuthorization;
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

/** A Fabric early task: C1 transfers instead of completing into world configuration. */
public final class AuthorizationTask implements ConfigurationTask {
  private static final Identifier CANCEL = Identifier.fromNamespaceAndPath("floodauth", "cancel");
  private static final int DISCONNECT_PING = 0xF100DA;

  private enum Phase {
    REQUESTING_CODE,
    WAITING_FOR_XBOX,
    TRANSFERRING,
    CLEARING_DIALOG,
    CLOSED
  }

  private final MinecraftServer server;
  private final Connection connection;
  private final ServerConfigurationPacketListenerImpl listener;
  private final FutureTask<XboxAuthorization.Issued> authorization;
  private final LoginTicket tickets;
  private Phase phase = Phase.REQUESTING_CODE;
  private long deadline = afterSeconds(10);
  private DisconnectionDetails disconnectReason;

  public static void register(XboxAuthorization authorizations, LoginTicket tickets) {
    ServerConfigurationConnectionEvents.BEFORE_CONFIGURE.register((listener, server) -> {
      if (ConnectionContext.method(listener) == ConnectionContext.Method.AUTHORIZATION)
        listener.addTask(new AuthorizationTask(server, listener, authorizations, tickets));
    });
    ServerConfigurationConnectionEvents.DISCONNECT.register((listener, server) -> {
      var task = get(listener);
      if (task != null) task.authorization.cancel(true);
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
    this.tickets = tickets;
    authorization =
        new FutureTask<>(
            () -> authorizations.authorize(prompt -> server.execute(() -> showPrompt(prompt))));
  }

  @Override
  public void start(Consumer<Packet<?>> sender) {
    server.execute(() -> {
      if (current() && phase == Phase.REQUESTING_CODE)
        Thread.ofVirtual().name("FloodAuth Xbox authorization").start(authorization);
    });
  }

  private boolean authorizing() {
    return phase == Phase.REQUESTING_CODE || phase == Phase.WAITING_FOR_XBOX;
  }

  /** Called after vanilla's packet-thread check. */
  public void handleAction(Identifier action, boolean hasPayload) {
    if (!authorizing() || System.nanoTime() - deadline >= 0 || !current()) return;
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
      if (authorizing() && authorization.isDone()) {
        var issued = authorization.get();
        handoff(tickets.sign(issued.xuid(), issued.gamertag()));
      } else if (System.nanoTime() - deadline >= 0) {
        switch (phase) {
          case REQUESTING_CODE, TRANSFERRING -> reject("Connection timed out");
          case WAITING_FOR_XBOX -> reject("Device code expired");
          case CLEARING_DIALOG -> finishDisconnect();
          case CLOSED -> {}
        }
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

  private void showPrompt(XboxAuthorization.Prompt prompt) {
    if (!current() || phase != Phase.REQUESTING_CODE) return;
    phase = Phase.WAITING_FOR_XBOX;
    deadline = prompt.expiresAtNanos();
    if (System.nanoTime() - deadline < 0) {
      listener.send(
          new ClientboundShowDialogPacket(
              Holder.direct(AuthorizationDialog.create(prompt, CANCEL))));
    }
  }

  private void handoff(byte[] credential) {
    var address = listener.getPacketContext().orElseThrow(ConnectionContext.DESTINATION);
    phase = Phase.TRANSFERRING;
    deadline = afterSeconds(5);
    listener.send(
        new ClientboundStoreCookiePacket(LoginCookies.METHOD, LoginCookies.restoreMarker()));
    listener.send(new ClientboundStoreCookiePacket(LoginCookies.TICKET, credential));
    listener.send(
        new ClientboundTransferPacket(address.getHostString(), address.getPort()),
        future -> {
          if (!future.isSuccess())
            server.execute(() -> {
              if (current() && phase == Phase.TRANSFERRING) reject("Transfer write failed");
            });
        });
  }

  /** Returns true when native disconnect has been deferred. */
  public boolean disconnect(DisconnectionDetails details) {
    if (!server.isSameThread()) {
      server.execute(() -> listener.disconnect(details));
      return true;
    }
    if (phase == Phase.CLOSED) return false;
    if (phase == Phase.CLEARING_DIALOG) return true;
    authorization.cancel(true);
    phase = Phase.CLEARING_DIALOG;
    disconnectReason = details;
    deadline = afterSeconds(5);
    listener.send(ClientboundClearDialogPacket.INSTANCE);
    listener.send(new ClientboundPingPacket(DISCONNECT_PING));
    return true;
  }

  private void finishDisconnect() {
    phase = Phase.CLOSED;
    listener.disconnect(disconnectReason);
  }

  public boolean handlePong(ServerboundPongPacket packet) {
    if (packet.getId() != DISCONNECT_PING) return false;
    PacketUtils.ensureRunningOnSameThread(packet, listener, server.packetProcessor());
    if (phase != Phase.CLEARING_DIALOG) return false;
    finishDisconnect();
    return true;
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

  public static AuthorizationTask get(ServerCommonPacketListenerImpl listener) {
    return listener instanceof ServerConfigurationPacketListenerImpl configuration
            && ((ConfigurationAccess) configuration).floodauth$currentTask()
                instanceof AuthorizationTask task
        ? task
        : null;
  }
}
