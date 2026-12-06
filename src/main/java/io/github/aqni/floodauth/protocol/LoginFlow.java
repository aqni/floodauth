package io.github.aqni.floodauth.protocol;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import module java.base;

import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.FloodAuthMod;
import io.github.aqni.floodauth.profile.ProfileResolution;
import io.github.aqni.floodauth.profile.XuidProfileResolver;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.ClientboundStoreCookiePacket;
import net.minecraft.network.protocol.common.ClientboundTransferPacket;
import net.minecraft.network.protocol.cookie.ClientboundCookieRequestPacket;
import net.minecraft.network.protocol.cookie.ServerboundCookieResponsePacket;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import net.minecraft.util.Util;

/**
 * Owns only FloodAuth's Login waits; vanilla owns encryption, Login transitions and admission.
 * Mutable flow state belongs to the server thread. The native authenticator only reads the
 * published method and submits Cookie requests/result acceptance back to that thread.
 */
public final class LoginFlow {
  private static final int SELECTION_SECONDS = 10;
  private static final int TICKET_SECONDS = 5;
  private static final int RESOLUTION_SECONDS = 10;

  private sealed interface State {}

  private enum Phase implements State {
    LOGIN,
    ADMITTED,
    CLOSED
  }

  private sealed interface Wait extends State {
    long deadline();
  }

  private record MethodCookie(ServerboundHelloPacket hello, long deadline) implements Wait {}

  private record TicketCookie(CompletableFuture<byte[]> reply, long deadline) implements Wait {}

  private record ProfileLookup(long deadline) implements Wait {}

  private final MinecraftServer server;
  private final Connection connection;
  private final ServerLoginPacketListenerImpl listener;
  private final FloodAuthMod mod;
  private ClientboundTransferPacket transfer;
  private State state = Phase.LOGIN;

  public LoginFlow(
      MinecraftServer server,
      Connection connection,
      ServerLoginPacketListenerImpl listener,
      FloodAuthMod mod) {
    this.server = server;
    this.connection = connection;
    this.listener = listener;
    this.mod = mod;
  }

  public static LoginFlow get(ServerLoginPacketListenerImpl listener) {
    return ((LoginAccess) listener).floodauth$flow();
  }

  public void setTransferDestination(ClientboundTransferPacket transfer) {
    this.transfer = transfer;
  }

  /** Returns true when vanilla may process this Hello. */
  public boolean select(ServerboundHelloPacket hello) {
    requireCurrent();
    if (state != Phase.LOGIN) throw new IllegalStateException("Unexpected Hello");
    if (LoginMethod.of(listener) != null) return true;
    state = new MethodCookie(hello, afterSeconds(SELECTION_SECONDS));
    connection.send(new ClientboundCookieRequestPacket(LoginCookies.METHOD));
    return false;
  }

  public void receiveCookie(ServerboundCookieResponsePacket packet) {
    requireCurrent();
    if (disconnectIfExpired(System.nanoTime())) return;
    if (state instanceof MethodCookie method && LoginCookies.METHOD.equals(packet.key())) {
      selectMethod(method, packet.payload());
    } else if (state instanceof TicketCookie ticket && LoginCookies.TICKET.equals(packet.key())) {
      state = new ProfileLookup(afterSeconds(RESOLUTION_SECONDS));
      ticket.reply().complete(packet.payload());
    } else {
      throw new IllegalStateException("Unexpected Cookie response");
    }
  }

  private void selectMethod(MethodCookie method, byte[] hint) {
    if (LoginCookies.requestsRestore(hint)) {
      resumeHello(method.hello(), LoginMethod.RESTORE);
    } else if (!server.usesAuthentication()) {
      resumeHello(method.hello(), LoginMethod.AUTHORIZATION);
    } else {
      var lookup = new ProfileLookup(method.deadline());
      state = lookup;
      var hello = method.hello();
      var resolver = server.services().nameToIdCache();
      CompletableFuture.supplyAsync(
              () ->
                  resolver
                      .get(hello.name())
                      .filter(profile -> profile.id().equals(hello.profileId()))
                      .isPresent(),
              Util.ioPool())
          .whenCompleteAsync(
              (found, error) -> {
                if (!current() || state != lookup || disconnectIfExpired(System.nanoTime())) return;
                try {
                  if (error != null) throw new CompletionException(error);
                  resumeHello(hello, found ? LoginMethod.MOJANG : LoginMethod.AUTHORIZATION);
                } catch (RuntimeException failure) {
                  fail(failure);
                }
              },
              server);
    }
  }

  private void resumeHello(ServerboundHelloPacket hello, LoginMethod selected) {
    state = Phase.LOGIN;
    ((LoginAccess) listener).floodauth$resumeHello(hello, selected);
  }

  /** Called only by vanilla's authentication thread; no mutable flow state is written here. */
  public ProfileResolution authenticate(String name) {
    var method = LoginMethod.of(listener);
    if (method == LoginMethod.AUTHORIZATION)
      return new ProfileResolution.Resolved(UUIDUtil.createOfflineProfile(name));
    if (method != LoginMethod.RESTORE)
      throw new IllegalStateException("No custom authentication selected");
    try {
      long deadline = afterSeconds(TICKET_SECONDS);
      var encoded =
          server
              .submit(() -> {
                requireCurrent();
                if (state != Phase.LOGIN)
                  throw new IllegalStateException("Unexpected ticket request");
                if (System.nanoTime() - deadline >= 0)
                  throw new IllegalStateException("Connection timed out");
                var reply = new CompletableFuture<byte[]>();
                state = new TicketCookie(reply, deadline);
                connection.send(new ClientboundCookieRequestPacket(LoginCookies.TICKET));
                return reply;
              })
              .thenCompose(reply -> reply)
              .get(TICKET_SECONDS, TimeUnit.SECONDS);
      if (encoded == null) throw new IllegalStateException("Missing login ticket");
      var ticket = mod.tickets().verify(encoded);
      return ((XuidProfileResolver) server.services().profileResolver())
          .floodauth$fetchByNameAndXuid(ticket.gamertag(), ticket.xuid());
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new CompletionException(error);
    } catch (TimeoutException error) {
      throw new IllegalStateException("Connection timed out", error);
    } catch (ExecutionException
        | GeneralSecurityException
        | IOException
        | ClassNotFoundException error) {
      throw new CompletionException(error);
    }
  }

  public void authenticated(GameProfile profile) {
    server.execute(() -> {
      if (!current() || disconnectIfExpired(System.nanoTime())) return;
      var method = LoginMethod.of(listener);
      if (!(state instanceof ProfileLookup && method == LoginMethod.RESTORE)
          && !(state == Phase.LOGIN && method == LoginMethod.AUTHORIZATION)) return;
      state = Phase.ADMITTED;
      try {
        ((LoginAccess) listener).floodauth$acceptProfile(profile);
      } catch (RuntimeException error) {
        fail(error);
      }
    });
  }

  /** Policy refusals disconnect normally, without entering the exception logging path. */
  public void reject(String reason) {
    server.execute(() -> {
      if (current() && !disconnectIfExpired(System.nanoTime())) disconnect(reason);
    });
  }

  public void fail(Throwable error) {
    server.execute(() -> {
      if (!current() || disconnectIfExpired(System.nanoTime())) return;
      var failure = error;
      while ((failure instanceof CompletionException
              || failure instanceof ExecutionException
              || failure instanceof com.google.common.util.concurrent.UncheckedExecutionException)
          && failure.getCause() != null) failure = failure.getCause();
      if (failure instanceof CancellationException || failure instanceof TimeoutException)
        LOGGER.debug("Login ended: exception={}", failure.getClass().getName());
      else LOGGER.warn("Login failed: exception={}", failure.getClass().getName());
      String detail =
          failure instanceof TimeoutException ? "Connection timed out" : failure.getMessage();
      disconnect(detail == null || detail.isBlank() ? failure.getClass().getSimpleName() : detail);
    });
  }

  private void disconnect(String reason) {
    close();
    connection.setReadOnly();
    var message = Component.literal("FloodAuth: " + reason);
    // Keep the socket open until the Login disconnect packet has been written.
    connection.send(
        new ClientboundLoginDisconnectPacket(message),
        PacketSendListener.thenRun(() -> connection.disconnect(message)));
  }

  /** Releases Login resources and starts C1's task if this connection needs Xbox authorization. */
  public boolean finishLogin(ServerConfigurationPacketListenerImpl configuration) {
    if (state == Phase.CLOSED) return true;
    close();
    var method = LoginMethod.of(listener);
    if (method == LoginMethod.AUTHORIZATION) {
      if (transfer == null) {
        configuration.disconnect(Component.literal("FloodAuth: Missing transfer destination"));
        return true;
      }
      ((AuthorizationTask.Owner) configuration)
          .floodauth$startAuthorization(
              new AuthorizationTask(
                  server,
                  connection,
                  configuration,
                  mod.authorizations(),
                  mod.tickets(),
                  transfer));
      return true;
    }
    if (method == LoginMethod.RESTORE) {
      configuration.send(new ClientboundStoreCookiePacket(LoginCookies.METHOD, new byte[0]));
    }
    return false;
  }

  public void close() {
    var previous = state;
    state = Phase.CLOSED;
    if (previous instanceof TicketCookie ticket) ticket.reply().cancel(false);
  }

  /** Vanilla Login ticks also bound FloodAuth waits when no further packets arrive. */
  public boolean disconnectIfExpired(long now) {
    if (!(state instanceof Wait wait) || now - wait.deadline() < 0 || !current()) return false;
    disconnect("Connection timed out");
    return true;
  }

  private boolean current() {
    return state != Phase.CLOSED
        && get(listener) == this
        && listener.isAcceptingMessages()
        && connection.getPacketListener() == listener;
  }

  private void requireCurrent() {
    if (!current()) throw new CancellationException("Connection closed");
  }

  private static long afterSeconds(int seconds) {
    return System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
  }
}
