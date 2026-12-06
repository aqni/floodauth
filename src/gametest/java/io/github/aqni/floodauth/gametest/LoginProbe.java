package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import com.mojang.authlib.GameProfile;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.crypto.Cipher;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.PacketListener;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.ClientboundShowDialogPacket;
import net.minecraft.network.protocol.common.ClientboundStoreCookiePacket;
import net.minecraft.network.protocol.common.ClientboundTransferPacket;
import net.minecraft.network.protocol.common.ServerboundCustomClickActionPacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.configuration.ClientConfigurationPacketListener;
import net.minecraft.network.protocol.configuration.ClientboundFinishConfigurationPacket;
import net.minecraft.network.protocol.configuration.ClientboundSelectKnownPacks;
import net.minecraft.network.protocol.configuration.ConfigurationProtocols;
import net.minecraft.network.protocol.configuration.ServerboundFinishConfigurationPacket;
import net.minecraft.network.protocol.configuration.ServerboundSelectKnownPacks;
import net.minecraft.network.protocol.cookie.ClientboundCookieRequestPacket;
import net.minecraft.network.protocol.cookie.ServerboundCookieResponsePacket;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.login.ClientLoginPacketListener;
import net.minecraft.network.protocol.login.ClientboundCustomQueryPacket;
import net.minecraft.network.protocol.login.ClientboundHelloPacket;
import net.minecraft.network.protocol.login.ClientboundLoginCompressionPacket;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.network.protocol.login.ClientboundLoginFinishedPacket;
import net.minecraft.network.protocol.login.LoginProtocols;
import net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.network.protocol.login.ServerboundKeyPacket;
import net.minecraft.network.protocol.login.ServerboundLoginAcknowledgedPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.dialog.ConfirmationDialog;
import net.minecraft.server.dialog.action.StaticAction;
import net.minecraft.server.network.EventLoopGroupHolder;
import net.minecraft.util.Crypt;

/**
 * Native Minecraft TCP/codecs/crypto, with explicit pauses at login and configuration boundaries.
 */
final class LoginProbe implements ClientLoginPacketListener, AutoCloseable {
  private final Connection connection;
  private final SocketAddress localAddress;
  private final byte[] ticket;
  private final boolean answerCookie;
  private final boolean premium;
  private final Consumer<String> join;
  private final byte[] method;
  private volatile boolean encrypted;
  volatile boolean vanillaChallenge;
  volatile boolean compressed;
  volatile boolean cookieRequested;
  volatile GameProfile profile;
  volatile boolean ready;
  volatile Component rejection;
  volatile Identifier checkAction;
  volatile ClientboundTransferPacket transfer;
  volatile boolean methodCleared;
  volatile byte[] issuedTicket;
  private volatile Throwable failure;

  private static final class LoginAttempt {
    final String username;
    UUID profileId = UUID.randomUUID();
    String host = "localhost";
    int port = 25566;
    boolean transferred;
    boolean answerCookie = true;
    byte[] method;
    byte[] ticket;
    boolean premium;
    Consumer<String> join;

    LoginAttempt(String username) {
      this.username = username;
    }

    LoginAttempt withTicket(byte[] value) {
      method = new byte[] {1};
      ticket = value;
      return this;
    }
  }

  LoginProbe(byte[] ticket) {
    this(new LoginAttempt("UntrustedProbe").withTicket(ticket));
  }

  LoginProbe(String username) {
    this(new LoginAttempt(username));
  }

  static LoginProbe waitingForCookie() {
    var attempt = new LoginAttempt("WaitingProbe").withTicket(null);
    attempt.answerCookie = false;
    return new LoginProbe(attempt);
  }

  static LoginProbe waitingForMethodCookie(String username) {
    var attempt = new LoginAttempt(username);
    attempt.answerCookie = false;
    return new LoginProbe(attempt);
  }

  static LoginProbe javaAccount(
      boolean onlineServer, boolean transferred, Consumer<String> join, byte[] method) {
    var attempt = new LoginAttempt(LoginObservations.JAVA.name());
    attempt.profileId = LoginObservations.JAVA.id();
    attempt.premium = onlineServer;
    attempt.transferred = transferred;
    attempt.join = join;
    attempt.method = method;
    return new LoginProbe(attempt);
  }

  static LoginProbe restore(byte[] ticket, boolean transferred, String host, GameProfile claimed) {
    var attempt = new LoginAttempt(claimed.name()).withTicket(ticket);
    attempt.profileId = claimed.id();
    attempt.transferred = transferred;
    attempt.host = host;
    return new LoginProbe(attempt);
  }

  static LoginProbe xboxTransferred() {
    var attempt = new LoginAttempt("XboxTransfer");
    attempt.host = "another.example";
    attempt.transferred = true;
    return new LoginProbe(attempt);
  }

  static LoginProbe advertisedAddress(String host, int port) {
    var attempt = new LoginAttempt("AddressProbe");
    attempt.host = host;
    attempt.port = port;
    return new LoginProbe(attempt);
  }

  private LoginProbe(LoginAttempt attempt) {
    ticket = attempt.ticket;
    answerCookie = attempt.answerCookie;
    premium = attempt.premium;
    join = attempt.join;
    method = attempt.method;
    connection = new Connection(PacketFlow.CLIENTBOUND);
    var transport =
        Connection.connect(
            new InetSocketAddress("127.0.0.1", 25566),
            EventLoopGroupHolder.remote(false),
            connection);
    localAddress = transport.syncUninterruptibly().channel().localAddress();
    connection.initiateServerboundPlayConnection(
        attempt.host,
        attempt.port,
        LoginProtocols.SERVERBOUND,
        LoginProtocols.CLIENTBOUND,
        this,
        attempt.transferred);
    connection.send(new ServerboundHelloPacket(attempt.username, attempt.profileId));
  }

  @Override
  public void handleHello(ClientboundHelloPacket packet) {
    try {
      check(packet.shouldAuthenticate() == premium, "Incorrect authentication method selected");
      vanillaChallenge = packet.shouldAuthenticate();
      var key = Crypt.generateSecretKey();
      if (premium && join != null)
        join.accept(
            new java.math.BigInteger(
                    Crypt.digestData(packet.getServerId(), packet.getPublicKey(), key))
                .toString(16));
      var decrypt = Crypt.getCipher(Cipher.DECRYPT_MODE, key);
      var encrypt = Crypt.getCipher(Cipher.ENCRYPT_MODE, key);
      connection.send(
          new ServerboundKeyPacket(key, packet.getPublicKey(), packet.getChallenge()),
          PacketSendListener.thenRun(() -> {
            connection.setEncryptionKey(decrypt, encrypt);
            encrypted = true;
          }));
    } catch (Exception | AssertionError error) {
      failure = error;
      close();
    }
  }

  @Override
  public void handleRequestCookie(ClientboundCookieRequestPacket packet) {
    if (packet.key().equals(LoginObservations.METHOD)) {
      check(!encrypted, "Routing hint should precede key exchange");
      if (!answerCookie && method == null) {
        cookieRequested = true;
        return;
      }
      connection.send(new ServerboundCookieResponsePacket(packet.key(), method));
      return;
    }
    check(packet.key().equals(LoginObservations.COOKIE), "Unexpected probe Cookie request");
    check(encrypted, "Bearer ticket was requested before encryption");
    cookieRequested = true;
    if (answerCookie) connection.send(new ServerboundCookieResponsePacket(packet.key(), ticket));
  }

  @Override
  public void handleLoginFinished(ClientboundLoginFinishedPacket packet) {
    profile = packet.gameProfile();
  }

  @Override
  public void handleDisconnect(ClientboundLoginDisconnectPacket packet) {
    rejection = packet.reason();
    connection.disconnect(packet.reason());
  }

  @Override
  public void handleCompression(ClientboundLoginCompressionPacket packet) {
    check(!compressed, "Login compression was enabled twice");
    connection.setupCompression(packet.getCompressionThreshold(), false);
    compressed = true;
  }

  @Override
  public void handleCustomQuery(ClientboundCustomQueryPacket packet) {
    connection.send(new ServerboundCustomQueryAnswerPacket(packet.transactionId(), null));
  }

  @Override
  public void onDisconnect(DisconnectionDetails details) {
    if (rejection == null) {
      rejection = details.reason();
      org.slf4j.LoggerFactory.getLogger("floodauth-test")
          .info(
              "Probe {} closed without a disconnect packet: {} (encrypted={}, cookieRequested={}, compressed={})",
              localAddress,
              details.reason().getString(),
              encrypted,
              cookieRequested,
              compressed);
    }
  }

  @Override
  public boolean isAcceptingMessages() {
    return connection.isConnected();
  }

  void configure() {
    check(profile != null, "LoginFinished is required before Configuration");
    connection.setupInboundProtocol(
        ConfigurationProtocols.CLIENTBOUND,
        listener(ClientConfigurationPacketListener.class, ConnectionProtocol.CONFIGURATION));
    connection.send(ServerboundLoginAcknowledgedPacket.INSTANCE);
    connection.setupOutboundProtocol(ConfigurationProtocols.SERVERBOUND);
  }

  void helloAgain() {
    connection.send(new ServerboundHelloPacket("UnexpectedProbe", UUID.randomUUID()));
  }

  void finishConfigurationEarly() {
    connection.send(ServerboundFinishConfigurationPacket.INSTANCE);
  }

  void checkAuthorization() {
    connection.send(new ServerboundCustomClickActionPacket(checkAction, Optional.empty()));
  }

  void invalidAuthorizationAction(boolean withPayload) {
    connection.send(
        new ServerboundCustomClickActionPacket(
            withPayload ? checkAction : Identifier.fromNamespaceAndPath("floodauth", "unknown"),
            withPayload ? Optional.of(new net.minecraft.nbt.CompoundTag()) : Optional.empty()));
  }

  void enterWorld(RegistryAccess registries) {
    check(ready, "Configuration must finish before acknowledging it");
    connection.setupInboundProtocol(
        GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(registries)),
        listener(ClientGamePacketListener.class, ConnectionProtocol.PLAY));
    connection.send(ServerboundFinishConfigurationPacket.INSTANCE);
    connection.setupOutboundProtocol(
        GameProtocols.SERVERBOUND_TEMPLATE.bind(
            RegistryFriendlyByteBuf.decorator(registries),
            new GameProtocols.Context() {
              public boolean hasInfiniteMaterials() {
                return false;
              }

              public boolean canUseCommandBlocks() {
                return false;
              }
            }));
  }

  // No rendered world is needed by these extra clients. Use native packet listeners and codecs;
  // ignore presentation packets, but answer liveness and registry negotiation normally.
  private <T extends PacketListener> T listener(Class<T> type, ConnectionProtocol protocol) {
    return type.cast(
        Proxy.newProxyInstance(
            type.getClassLoader(),
            new Class<?>[] {type},
            (proxy, method, args) -> {
              if (method.getName().equals("protocol")) return protocol;
              if (method.getName().equals("flow")) return PacketFlow.CLIENTBOUND;
              if (method.getName().equals("isAcceptingMessages")) return connection.isConnected();
              if (method.getName().equals("onDisconnect")) {
                onDisconnect((DisconnectionDetails) args[0]);
                return null;
              }
              if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
              if (args != null && args.length == 1) {
                switch (args[0]) {
                  case ClientboundSelectKnownPacks ignored ->
                      connection.send(new ServerboundSelectKnownPacks(List.of()));
                  case ClientboundFinishConfigurationPacket ignored -> ready = true;
                  case ClientboundKeepAlivePacket packet ->
                      connection.send(new ServerboundKeepAlivePacket(packet.getId()));
                  case ClientboundPingPacket packet ->
                      connection.send(new ServerboundPongPacket(packet.getId()));
                  case ClientboundShowDialogPacket packet -> {
                    var dialog = (ConfirmationDialog) packet.dialog().value();
                    var action = (StaticAction) dialog.yesButton().action().orElseThrow();
                    checkAction = ((ClickEvent.Custom) action.value()).id();
                  }
                  case ClientboundStoreCookiePacket packet -> {
                    if (packet.key().equals(LoginObservations.METHOD)) {
                      methodCleared = packet.payload().length == 0;
                      break;
                    }
                    check(
                        packet.key().equals(LoginObservations.COOKIE),
                        "Unexpected stored probe Cookie");
                    issuedTicket = packet.payload().clone();
                  }
                  case ClientboundTransferPacket packet -> {
                    check(issuedTicket != null, "Transfer preceded Store Cookie");
                    transfer = packet;
                  }
                  case ClientboundDisconnectPacket packet -> {
                    rejection = packet.reason();
                    connection.disconnect(packet.reason());
                  }
                  default -> {}
                }
              }
              return null;
            }));
  }

  void await(ClientGameTestContext context, BooleanSupplier condition) {
    context.waitFor(
        c -> {
          tick();
          return condition.getAsBoolean();
        },
        1200);
  }

  void awaitProfile(ClientGameTestContext context) {
    await(context, () -> profile != null || rejection != null);
    check(
        rejection == null,
        "Login probe was rejected: "
            + rejection
            + " (encrypted="
            + encrypted
            + ", ticketRequested="
            + cookieRequested
            + ", compressed="
            + compressed
            + ")");
  }

  void awaitRejection(ClientGameTestContext context) {
    await(context, () -> rejection != null);
  }

  void tick() {
    connection.tick();
    if (failure != null) throw new AssertionError("Native probe failed", failure);
  }

  @Override
  public void close() {
    connection.disconnect(Component.literal("Probe finished"));
  }
}
