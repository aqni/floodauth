package io.github.aqni.floodauth.auth;

import static org.junit.jupiter.api.Assertions.*;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.EncoderException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InvalidClassException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.io.StreamCorruptedException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.SignatureException;
import java.security.SignedObject;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.ClientboundStoreCookiePacket;
import org.junit.jupiter.api.Test;

class LoginTicketTest {
  private final AtomicLong now = new AtomicLong(1_000_000);
  private final InstantSource clock = () -> Instant.ofEpochMilli(now.get());
  private final Xuid identity = new Xuid(42);
  private final LoginTicket tickets = new LoginTicket(Duration.ofSeconds(30), clock);
  private final KeyPair keys = signingKeys(tickets);

  LoginTicketTest() throws Exception {}

  @Test
  void usesSignedObjectWithANativeRecordPayload() throws Exception {
    byte[] credential = tickets.sign(identity, "MockXbox");
    assertArrayEquals(credential, throughCookieCodec(credential));
    var signed = envelope(credential);
    assertEquals("Ed25519", signed.getAlgorithm());
    assertTrue(signed.verify(keys.getPublic(), Signature.getInstance("Ed25519")));
    assertEquals(payload(), signed.getObject());
    assertEquals(identity, tickets.verify(sign(payload())).xuid());
  }

  @Test
  void rejectsUnwrappedPayloadsAndThePreviousSignatureEnvelope() throws Exception {
    byte[] payload = serialize(payload());
    assertRejected(InvalidClassException.class, payload);
    var signature = Signature.getInstance("Ed25519");
    signature.initSign(keys.getPrivate());
    signature.update(payload);
    byte[] proof = signature.sign();
    byte[] legacy = Arrays.copyOf(payload, payload.length + proof.length);
    System.arraycopy(proof, 0, legacy, payload.length, proof.length);
    assertRejected(InvalidClassException.class, legacy);
  }

  @Test
  void rejectsNonEnvelopeRootsEvenWhenTheFilterAllowsThem() throws Exception {
    for (Object value : new Object[] {null, "wrong root", new byte[0]}) {
      assertEquals(
          "Expected SignedObject login ticket",
          assertRejected(InvalidObjectException.class, serialize(value)).getMessage());
    }
  }

  @Test
  void cookieProtocolAcceptsFiveKibibytesAndRejectsLargerPayloads() {
    byte[] maximum = new byte[5120];
    assertArrayEquals(maximum, throughCookieCodec(maximum));
    var buffer = Unpooled.buffer();
    try {
      byte[] oversized = new byte[5121];
      assertThrows(
          EncoderException.class,
          () -> ClientboundStoreCookiePacket.PAYLOAD_STREAM_CODEC.encode(buffer, oversized));
      buffer.clear();
      FriendlyByteBuf.writeByteArray(buffer, oversized);
      assertThrows(
          DecoderException.class,
          () -> ClientboundStoreCookiePacket.PAYLOAD_STREAM_CODEC.decode(buffer));
    } finally {
      buffer.release();
    }
  }

  @Test
  void acceptsValidCookieEnvelopesLargerThanThePreviousLocalLimit() throws Exception {
    var bytes = new ByteArrayOutputStream();
    try (var output =
        new ObjectOutputStream(bytes) {
          @Override
          protected void annotateClass(Class<?> type) throws IOException {
            if (type == SignedObject.class) write(new byte[1024]);
          }
        }) {
      output.writeObject(envelope(tickets.sign(identity, "MockXbox")));
    }
    byte[] credential = bytes.toByteArray();
    assertTrue(credential.length > 1024);
    assertEquals(identity, tickets.verify(throughCookieCodec(credential)).xuid());
  }

  @Test
  void expirationIsExclusiveAndDoesNotRefreshOnUse() throws Exception {
    byte[] credential = tickets.sign(identity, "MockXbox");
    now.addAndGet(29_999);
    assertEquals(identity, tickets.verify(credential).xuid());
    now.incrementAndGet();
    assertEquals(
        "Login ticket expired",
        assertRejected(GeneralSecurityException.class, credential).getMessage());
  }

  @Test
  void rejectsAnotherServerKey() throws Exception {
    byte[] credential = tickets.sign(identity, "MockXbox");
    var wrongKey = new LoginTicket(Duration.ofSeconds(30), clock);
    var error = assertThrows(SignatureException.class, () -> wrongKey.verify(credential));
    assertEquals("Invalid login ticket signature", error.getMessage());
    assertEquals(identity, tickets.verify(credential).xuid());
  }

  @Test
  void rejectsEveryTamperedPayloadAndSignatureByte() throws Exception {
    byte[] credential = tickets.sign(identity, "MockXbox");
    for (byte[] protectedBytes :
        new byte[][] {serialize(payload()), envelope(credential).getSignature()}) {
      int offset = indexOf(credential, protectedBytes);
      for (int i = 0; i < protectedBytes.length; i++) {
        byte[] modified = credential.clone();
        modified[offset + i] ^= 1;
        assertThrows(
            SignatureException.class,
            () -> tickets.verify(modified),
            "Modified byte " + (offset + i));
      }
    }
  }

  @Test
  void usesEd25519RegardlessOfAlgorithmMetadata() throws Exception {
    byte[] credential = tickets.sign(identity, "MockXbox");
    credential[indexOf(credential, "Ed25519".getBytes(StandardCharsets.UTF_8))] ^= 1;
    assertEquals(identity, tickets.verify(credential).xuid());
  }

  @Test
  void rejectsNullArgumentsAndMalformedCredentials() throws Exception {
    byte[] credential = tickets.sign(identity, "MockXbox");
    assertEquals("ticket", assertRejected(NullPointerException.class, null).getMessage());
    assertRejected(EOFException.class, new byte[0]);
    for (int length = 1; length < credential.length; length++) {
      assertRejected(IOException.class, Arrays.copyOf(credential, length));
    }
    assertEquals(
        "Trailing data in login ticket",
        assertRejected(
                StreamCorruptedException.class, Arrays.copyOf(credential, credential.length + 1))
            .getMessage());
  }

  @Test
  void rejectsExpiredCredentialsAndNonPositiveLifetimes() throws Exception {
    for (Instant expires : new Instant[] {clock.instant(), clock.instant().minusNanos(1)}) {
      assertEquals(
          "Login ticket expired",
          assertRejected(
                  GeneralSecurityException.class,
                  sign(new LoginTicket.Payload(expires, identity, "MockXbox")))
              .getMessage());
    }
    for (var lifetime :
        new Duration[] {Duration.ZERO, Duration.ofSeconds(-1), Duration.ofNanos(-1)}) {
      var error =
          assertThrows(IllegalArgumentException.class, () -> new LoginTicket(lifetime, clock));
      assertEquals("lifetime must be positive", error.getMessage());
    }
  }

  @Test
  void preservesSubMillisecondExpirationPrecision() throws Exception {
    var instant = new AtomicReference<>(Instant.ofEpochSecond(1, 123));
    InstantSource time = instant::get;
    var precise = new LoginTicket(Duration.ofNanos(1), time);
    byte[] credential = precise.sign(identity, "MockXbox");
    assertEquals(identity, precise.verify(credential).xuid());
    instant.updateAndGet(value -> value.plusNanos(1));
    var error = assertThrows(GeneralSecurityException.class, () -> precise.verify(credential));
    assertEquals("Login ticket expired", error.getMessage());
  }

  @Test
  void clockRollbackDoesNotInvalidateAnUnexpiredTicket() throws Exception {
    byte[] credential = tickets.sign(identity, "MockXbox");
    now.decrementAndGet();
    assertEquals(identity, tickets.verify(credential).xuid());
  }

  @Test
  void acceptsLifetimesBeyondThirtySecondsAndExpiresAtTheConfiguredTime() throws Exception {
    var longLived = new LoginTicket(Duration.ofMinutes(5), clock);
    byte[] credential = longLived.sign(identity, "MockXbox");
    now.addAndGet(299_999);
    assertEquals(identity, longLived.verify(credential).xuid());
    now.incrementAndGet();
    var error = assertThrows(GeneralSecurityException.class, () -> longLived.verify(credential));
    assertEquals("Login ticket expired", error.getMessage());
  }

  @Test
  void rejectsMalformedEnvelopesAndUnreadableAuthenticatedPayloads() throws Exception {
    byte[] credential = tickets.sign(identity, "MockXbox");
    credential[0] ^= 1;
    var malformed = assertRejected(StreamCorruptedException.class, credential);
    assertEquals("invalid stream header: ADED0005", malformed.getMessage());
    assertRejected(StreamCorruptedException.class, new byte[] {0, 1, 2, 3});
    var unreadable = assertRejected(IOException.class, sign(new Unreadable()));
    assertEquals("Unreadable test payload", unreadable.getMessage());
    assertInstanceOf(IllegalStateException.class, unreadable.getCause());
    assertEquals("Underlying test failure", unreadable.getCause().getMessage());
    assertEquals(
        "Unexpected login ticket payload",
        assertRejected(InvalidObjectException.class, sign("a".repeat(2048))).getMessage());
  }

  @Test
  void rejectsTrailingEnvelopeBytesObjectsAndBlockData() throws Exception {
    byte[] payload = tickets.sign(identity, "MockXbox");
    for (byte tail : new byte[] {0, 0x79}) { // Includes the serialization TC_RESET token.
      byte[] appended = Arrays.copyOf(payload, payload.length + 1);
      appended[payload.length] = tail;
      assertEquals(
          "Trailing data in login ticket",
          assertRejected(StreamCorruptedException.class, appended).getMessage());
    }
    for (boolean object : new boolean[] {false, true}) {
      var bytes = new ByteArrayOutputStream();
      try (var output = new ObjectOutputStream(bytes)) {
        output.writeObject(envelope(payload));
        if (object) output.writeObject("extra");
        else output.writeInt(42);
      }
      assertEquals(
          "Trailing data in login ticket",
          assertRejected(StreamCorruptedException.class, bytes.toByteArray()).getMessage());
    }
  }

  @Test
  void neverDeserializesPayloadsWithInvalidSignatures() throws Exception {
    var signed =
        new SignedObject(new Unexpected(), keys.getPrivate(), Signature.getInstance("Ed25519"));
    assertTrue(signed.verify(keys.getPublic(), Signature.getInstance("Ed25519")));
    Unexpected.read = false;
    signed.getObject();
    assertTrue(Unexpected.read);
    Unexpected.read = false;

    byte[] credential = serialize(signed);
    credential[indexOf(credential, signed.getSignature())] ^= 1;
    assertRejected(SignatureException.class, credential);
    assertFalse(Unexpected.read);

    var wrongKey =
        new SignedObject(new Unexpected(), keys().getPrivate(), Signature.getInstance("Ed25519"));
    assertRejected(SignatureException.class, serialize(wrongKey));
    assertFalse(Unexpected.read);
  }

  @Test
  void rejectsSignedArraysNullAndWrongRootTypes() throws Exception {
    for (Object value :
        new Object[] {
          null, "wrong root", UUID.randomUUID(), new byte[0], new Object[] {new Object[] {"nested"}}
        }) {
      assertEquals(
          "Unexpected login ticket payload",
          assertRejected(InvalidObjectException.class, sign((Serializable) value)).getMessage());
    }
  }

  @Test
  void rejectsUnauthenticatedObjectsBeforeTheirReadObjectRuns() throws Exception {
    Unexpected.read = false;
    assertRejected(InvalidClassException.class, serialize(new Unexpected()));
    assertFalse(Unexpected.read);
  }

  @Test
  void rejectsUnauthenticatedTypesOutsideTheEnvelopeWhitelist() throws Exception {
    for (Object value :
        new Object[] {UUID.randomUUID(), new int[0], new byte[0][], new String[0], new Object[0]}) {
      assertRejected(InvalidClassException.class, serialize(value));
    }
  }

  @Test
  void rejectsArrayLengthsLargerThanTheReceivedEnvelopeBeforeAllocation() throws Exception {
    byte[] credential = tickets.sign(identity, "MockXbox");
    int content = indexOf(credential, serialize(payload()));
    java.nio.ByteBuffer.wrap(credential, content - Integer.BYTES, Integer.BYTES)
        .putInt(Integer.MAX_VALUE);
    assertRejected(InvalidClassException.class, credential);
  }

  @Test
  void concurrentVerificationsDoNotConsumeTheCredential() throws Exception {
    byte[] credential = tickets.sign(identity, "MockXbox");
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var calls =
          IntStream.range(0, 32)
              .<Callable<LoginTicket.Payload>>mapToObj(i -> () -> tickets.verify(credential))
              .toList();
      for (var result : workers.invokeAll(calls)) assertEquals(identity, result.get().xuid());
    }
  }

  private LoginTicket.Payload payload() {
    return new LoginTicket.Payload(clock.instant().plusSeconds(30), identity, "MockXbox");
  }

  @Test
  void signsGamertagAndTheOriginalUnsignedXuid() throws Exception {
    for (var xuid : new Xuid[] {new Xuid(0), new Xuid(-1)}) {
      var credential = tickets.sign(xuid, "Long Gamer Tag12");
      var identity = tickets.verify(throughCookieCodec(credential));
      assertEquals(xuid, identity.xuid());
      assertEquals("Long Gamer Tag12", identity.gamertag());
      assertEquals(clock.instant().plusSeconds(30), identity.expires());
    }
  }

  @Test
  void rejectsMalformedIdentityFieldsBeforeSigning() {
    var error = assertThrows(InvalidObjectException.class, () -> tickets.sign(null, "MockXbox"));
    assertEquals("Invalid login ticket XUID", error.getMessage());
    for (var gamertag : new String[] {null, "", " ", "a".repeat(65), "Mock\0Xbox"}) {
      var invalid =
          assertThrows(InvalidObjectException.class, () -> tickets.sign(identity, gamertag));
      assertEquals("Invalid login ticket Gamertag", invalid.getMessage());
    }
  }

  private <T extends Exception> T assertRejected(Class<T> type, byte[] ticket) {
    return assertThrows(type, () -> tickets.verify(ticket));
  }

  private static byte[] throughCookieCodec(byte[] payload) {
    var buffer = Unpooled.buffer();
    try {
      ClientboundStoreCookiePacket.PAYLOAD_STREAM_CODEC.encode(buffer, payload);
      return ClientboundStoreCookiePacket.PAYLOAD_STREAM_CODEC.decode(buffer);
    } finally {
      buffer.release();
    }
  }

  private static byte[] serialize(Object value) throws IOException {
    var bytes = new ByteArrayOutputStream();
    try (var output = new ObjectOutputStream(bytes)) {
      output.writeObject(value);
    }
    return bytes.toByteArray();
  }

  private static final class Unexpected implements Serializable {
    private static boolean read;

    private void readObject(ObjectInputStream input) throws IOException, ClassNotFoundException {
      read = true;
      input.defaultReadObject();
    }
  }

  private static final class Unreadable implements Serializable {
    private void readObject(ObjectInputStream input) throws IOException {
      throw new IOException(
          "Unreadable test payload", new IllegalStateException("Underlying test failure"));
    }
  }

  private static SignedObject envelope(byte[] ticket) throws IOException, ClassNotFoundException {
    try (var input = new ObjectInputStream(new ByteArrayInputStream(ticket))) {
      return (SignedObject) input.readObject();
    }
  }

  private static int indexOf(byte[] bytes, byte[] target) {
    for (int i = 0; i <= bytes.length - target.length; i++) {
      if (Arrays.equals(bytes, i, i + target.length, target, 0, target.length)) return i;
    }
    throw new AssertionError("Serialized field not found");
  }

  private byte[] sign(Serializable payload) throws Exception {
    return serialize(
        new SignedObject(payload, keys.getPrivate(), Signature.getInstance("Ed25519")));
  }

  // Malformed authenticated payload tests need the internally generated key, without a production
  // accessor.
  private static KeyPair signingKeys(LoginTicket tickets) throws ReflectiveOperationException {
    var field = LoginTicket.class.getDeclaredField("keys");
    field.setAccessible(true);
    return (KeyPair) field.get(tickets);
  }

  private static KeyPair keys() {
    try {
      return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    } catch (Exception error) {
      throw new AssertionError(error);
    }
  }
}
