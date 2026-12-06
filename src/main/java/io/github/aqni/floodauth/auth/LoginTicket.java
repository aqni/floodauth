package io.github.aqni.floodauth.auth;

import module java.base;

import java.security.Signature;

/** Signed serialized credentials. Cookie codecs enforce the transport size limit. */
public final class LoginTicket {
  private static final String SIGNATURE_ALGORITHM = "Ed25519";

  public record Payload(Instant expires, Xuid xuid, String gamertag) implements Serializable {}

  private final KeyPair keys;
  private final Duration lifetime;
  private final InstantSource clock;

  public LoginTicket(Duration lifetime) throws GeneralSecurityException {
    this(lifetime, InstantSource.system());
  }

  LoginTicket(Duration lifetime, InstantSource clock) throws GeneralSecurityException {
    this.lifetime = Objects.requireNonNull(lifetime, "lifetime");
    this.clock = Objects.requireNonNull(clock, "clock");
    if (!lifetime.isPositive()) throw new IllegalArgumentException("lifetime must be positive");
    this.keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
  }

  public byte[] sign(Xuid xuid, String gamertag) throws GeneralSecurityException, IOException {
    if (xuid == null) throw new InvalidObjectException("Invalid login ticket XUID");
    if (gamertag == null
        || gamertag.isBlank()
        || gamertag.length() > 64
        || gamertag.indexOf('\0') >= 0)
      throw new InvalidObjectException("Invalid login ticket Gamertag");

    var value = new Payload(clock.instant().plus(lifetime), xuid, gamertag);
    var signed =
        new SignedObject(value, keys.getPrivate(), Signature.getInstance(SIGNATURE_ALGORITHM));
    var bytes = new ByteArrayOutputStream();
    try (var output = new ObjectOutputStream(bytes)) {
      output.writeObject(signed);
    }
    return bytes.toByteArray();
  }

  public Payload verify(byte[] ticket)
      throws GeneralSecurityException, IOException, ClassNotFoundException {
    Objects.requireNonNull(ticket, "ticket");
    var bytes = new ByteArrayInputStream(ticket);
    try (var input = new ObjectInputStream(bytes)) {
      // Only the SignedObject envelope is unauthenticated. Its payload is opened after signature
      // verification.
      input.setObjectInputFilter(
          ObjectInputFilter.merge(
              ObjectInputFilter.Config.createFilter(
                  "maxdepth=4;maxrefs=32;maxarray=" + ticket.length),
              ObjectInputFilter.allowFilter(
                  type -> type == SignedObject.class || type == byte[].class,
                  ObjectInputFilter.Status.REJECTED)));
      if (!(input.readObject() instanceof SignedObject signed))
        throw new InvalidObjectException("Expected SignedObject login ticket");
      if (bytes.available() != 0)
        throw new StreamCorruptedException("Trailing data in login ticket");

      if (!signed.verify(keys.getPublic(), Signature.getInstance(SIGNATURE_ALGORITHM)))
        throw new SignatureException("Invalid login ticket signature");
      // getObject() creates its own stream; only authenticated content may reach it.
      if (!(signed.getObject() instanceof Payload value))
        throw new InvalidObjectException("Unexpected login ticket payload");
      if (!value.expires().isAfter(clock.instant()))
        throw new GeneralSecurityException("Login ticket expired");
      return value;
    }
  }
}
