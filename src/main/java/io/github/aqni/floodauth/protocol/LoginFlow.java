package io.github.aqni.floodauth.protocol;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import module java.base;

import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.FloodAuthMod;
import io.github.aqni.floodauth.profile.ProfileDiagnostics;
import io.github.aqni.floodauth.profile.ProfileResolution;
import io.github.aqni.floodauth.profile.XuidProfileResolver;
import io.github.aqni.floodauth.protocol.ConnectionContext.Method;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.ClientboundStoreCookiePacket;
import net.minecraft.network.protocol.cookie.ClientboundCookieRequestPacket;
import net.minecraft.network.protocol.cookie.ServerboundCookieResponsePacket;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.resources.Identifier;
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

  private record CookieRequest(Identifier key, CompletableFuture<byte[]> response) {}

  private final MinecraftServer server;
  private final Connection connection;
  private final ServerLoginPacketListenerImpl listener;
  private final FloodAuthMod mod;
  private boolean disconnecting;
  private long deadline;
  private CompletableFuture<Method> selection;
  private CookieRequest cookie;
  private final CompletableFuture<GameProfile> authentication = new CompletableFuture<>();

  public LoginFlow(
      MinecraftServer server,
      Connection connection,
      ServerLoginPacketListenerImpl listener,
      FloodAuthMod mod) {
    this.server = server;
    this.connection = connection;
    this.listener = listener;
    this.mod = mod;
    authentication.whenCompleteAsync(this::accept, server);
  }

  public static LoginFlow get(ServerLoginPacketListenerImpl listener) {
    return ((LoginAccess) listener).floodauth$flow();
  }

  /** Returns true when vanilla may process this Hello. */
  public boolean select(ServerboundHelloPacket hello) {
    requireCurrent();
    if (selection != null) throw new IllegalStateException("Unexpected Hello");
    if (ConnectionContext.of(connection).method != null) return true;
    var resolver = server.services().nameToIdCache();
    boolean online = server.usesAuthentication();
    deadline = afterSeconds(SELECTION_SECONDS);
    selection =
        requestCookie(LoginCookies.METHOD)
            .thenCompose(hint -> {
              if (LoginCookies.requestsRestore(hint)) {
                return CompletableFuture.completedFuture(Method.RESTORE);
              }
              if (!online) return CompletableFuture.completedFuture(Method.AUTHORIZATION);
              // Only name discovery may block; Cookie routing stays on the server thread.
              return CompletableFuture.supplyAsync(
                  () ->
                      resolver
                              .get(hello.name())
                              .filter(profile -> profile.id().equals(hello.profileId()))
                              .isPresent()
                          ? Method.MOJANG
                          : Method.AUTHORIZATION,
                  Util.ioPool());
            });
    selection
        .orTimeout(SELECTION_SECONDS, TimeUnit.SECONDS)
        .whenCompleteAsync(
            (selected, error) -> {
              if (!current()) return;
              try {
                if (error != null) throw new CompletionException(error);
                checkDeadline();
                selection = null;
                deadline = 0;
                ConnectionContext.of(connection).method = selected;
                listener.handleHello(hello);
              } catch (RuntimeException failure) {
                fail(failure);
              }
            },
            server);
    return false;
  }

  public void receiveCookie(ServerboundCookieResponsePacket packet) {
    requireCurrent();
    checkDeadline();
    if (cookie == null || !cookie.key().equals(packet.key()))
      throw new IllegalStateException("Unexpected Cookie response");
    var pending = cookie;
    cookie = null;
    // The restored identity gets a fresh bounded resolution phase after Cookie delivery.
    if (pending.key().equals(LoginCookies.TICKET)) {
      deadline = afterSeconds(RESOLUTION_SECONDS);
      authentication.orTimeout(RESOLUTION_SECONDS, TimeUnit.SECONDS);
    }
    pending.response().complete(packet.payload());
  }

  private CompletableFuture<byte[]> requestCookie(Identifier key) {
    requireCurrent();
    if (cookie != null) throw new IllegalStateException("Cookie request already pending");
    var response = new CompletableFuture<byte[]>();
    cookie = new CookieRequest(key, response);
    connection.send(new ClientboundCookieRequestPacket(key));
    return response;
  }

  /** Called only by vanilla's authentication thread; no mutable flow state is written here. */
  public ProfileResolution authenticate(String name) {
    var method = ConnectionContext.of(connection).method;
    if (method == Method.AUTHORIZATION)
      return new ProfileResolution.Resolved(UUIDUtil.createOfflineProfile(name));
    if (method != Method.RESTORE)
      throw new IllegalStateException("No custom authentication selected");
    try {
      var encoded =
          server
              .submit(() -> {
                requireCurrent();
                deadline = afterSeconds(TICKET_SECONDS);
                return requestCookie(LoginCookies.TICKET);
              })
              .thenCompose(response -> response)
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

  /** Completing the result resumes its single server-thread acceptance callback. */
  public void authenticated(GameProfile profile) {
    authentication.complete(profile);
  }

  /** Policy refusals disconnect normally, without entering the exception logging path. */
  public void reject(String reason) {
    server.execute(() -> {
      if (current()) disconnect(reason);
    });
  }

  private void accept(GameProfile profile, Throwable error) {
    if (!current()) return;
    try {
      if (error != null) throw new CompletionException(error);
      checkDeadline();
      deadline = 0;
      if (ConnectionContext.of(connection).method == Method.RESTORE)
        ProfileDiagnostics.log("accepted", profile);
      ((LoginAccess) listener).floodauth$acceptProfile(profile);
    } catch (RuntimeException failure) {
      fail(failure);
    }
  }

  public void fail(Throwable error) {
    server.execute(() -> {
      if (!current()) return;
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
    disconnecting = true;
    connection.setReadOnly();
    var message = Component.literal("FloodAuth: " + reason);
    // Keep the socket open until the Login disconnect packet has been written.
    connection.send(
        new ClientboundLoginDisconnectPacket(message),
        PacketSendListener.thenRun(() -> connection.disconnect(message)));
  }

  /** Releases Login resources and starts C1's task if this connection needs Xbox authorization. */
  public boolean finishLogin(ServerConfigurationPacketListenerImpl configuration) {
    close();
    var method = ConnectionContext.of(connection).method;
    if (method == Method.AUTHORIZATION) {
      ((AuthorizationTask.Owner) configuration)
          .floodauth$startAuthorization(
              new AuthorizationTask(
                  server, connection, configuration, mod.authorizations(), mod.tickets()));
      return true;
    }
    if (method == Method.RESTORE) {
      ProfileDiagnostics.log("configuration", configuration.getOwner());
      configuration.send(new ClientboundStoreCookiePacket(LoginCookies.METHOD, new byte[0]));
    }
    return false;
  }

  public void close() {
    authentication.cancel(false);
    deadline = 0;
    if (selection != null) selection.cancel(true);
    selection = null;
    if (cookie != null) {
      var pending = cookie;
      cookie = null;
      pending.response().completeExceptionally(new CancellationException("Connection closed"));
    }
  }

  private boolean current() {
    return !disconnecting
        && get(listener) == this
        && listener.isAcceptingMessages()
        && connection.getPacketListener() == listener;
  }

  private void requireCurrent() {
    if (!current()) throw new CancellationException("Connection closed");
  }

  private void checkDeadline() {
    if (deadline != 0 && System.nanoTime() - deadline >= 0)
      throw new IllegalStateException("Connection timed out");
  }

  private static long afterSeconds(int seconds) {
    return System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
  }
}
