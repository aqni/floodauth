package io.github.aqni.floodauth.auth;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import module java.base;

import net.lenni0451.commons.gson.elements.GsonObject;
import net.lenni0451.commons.httpclient.HttpClient;
import net.lenni0451.commons.httpclient.HttpResponse;
import net.raphimc.minecraftauth.MinecraftAuth;
import net.raphimc.minecraftauth.msa.data.MsaConstants;
import net.raphimc.minecraftauth.msa.exception.MsaRequestException;
import net.raphimc.minecraftauth.msa.model.MsaApplicationConfig;
import net.raphimc.minecraftauth.msa.model.MsaDeviceCode;
import net.raphimc.minecraftauth.msa.service.impl.DeviceCodeMsaAuthService;
import net.raphimc.minecraftauth.xbl.data.XblConstants;
import net.raphimc.minecraftauth.xbl.model.XblUserToken;
import net.raphimc.minecraftauth.xbl.model.XblXstsToken;
import net.raphimc.minecraftauth.xbl.request.XblUserAuthenticateRequest;
import net.raphimc.minecraftauth.xbl.request.XblUserProfileSettingsRequest;
import net.raphimc.minecraftauth.xbl.request.XblXstsAuthorizeRequest;

/** The SDK owns the device-code flow and HTTP protocol; callers own execution and cancellation. */
public final class XboxAuthorization {
  public static final String SCOPE = MsaConstants.SCOPE_NO_OFFLINE_ACCESS;
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
  private static final Set<String> VERIFICATION_HOSTS =
      Set.of("microsoft.com", "www.microsoft.com", "login.microsoftonline.com", "login.live.com");

  static HttpClient newClient() {
    return MinecraftAuth.createHttpClient("FloodAuth");
  }

  public record Prompt(String userCode, URI verificationUri, long expiresAtNanos) {}

  public record Issued(Xuid xuid, String gamertag) {}

  /** SDK exceptions can contain credentials; only local messages cross this boundary. */
  public static final class Failure extends RuntimeException {
    private Failure(String message) {
      super(message);
    }
  }

  private final MsaApplicationConfig application;
  private final Supplier<HttpClient> clients;
  private final LongSupplier clock;
  private final int requestTimeoutMs;

  public XboxAuthorization(String clientId) {
    this(clientId, XboxAuthorization::newClient, System::nanoTime, REQUEST_TIMEOUT);
  }

  XboxAuthorization(
      String clientId, Supplier<HttpClient> clients, LongSupplier clock, Duration requestTimeout) {
    // Use the SDK's default Live environment, matching its device-code grant implementation.
    application = new MsaApplicationConfig(UUID.fromString(clientId).toString(), SCOPE);
    if (!requestTimeout.isPositive())
      throw new IllegalArgumentException("requestTimeout must be positive");
    requestTimeoutMs = Math.clamp(requestTimeout.toMillis(), 1, Integer.MAX_VALUE);
    this.clients = clients;
    this.clock = clock;
  }

  public Issued authorize(Consumer<Prompt> showPrompt) throws InterruptedException {
    ensureNotInterrupted();
    var client = clients.get().setConnectTimeout(requestTimeoutMs).setReadTimeout(requestTimeoutMs);
    String stage = "devicecode";
    try {
      var service = new DeviceCodeMsaAuthService(client, application, unused -> {}, 3_600_000);
      long requestedAt = clock.getAsLong();
      var code = service.requestDeviceCode();
      var prompt = prompt(code, requestedAt);
      ensureNotInterrupted();
      showPrompt.accept(prompt);
      stage = "token";
      var token = service.getToken(code);
      ensureActive(prompt);
      stage = "xbox-user";
      var user = client.executeAndHandle(new XblUserAuthenticateRequest(application, token));
      ensureActive(prompt);
      stage = "xsts";
      var request = new IdentityRequest(user);
      var xsts = client.executeAndHandle(request);
      ensureActive(prompt);
      stage = "profile";
      var profile =
          client.executeAndHandle(new XblUserProfileSettingsRequest(xsts, "me", "Gamertag"));
      ensureActive(prompt);
      var xuid = Xuid.parse(profile.getId());
      if (request.claimedXuid != null && !request.claimedXuid.equals(xuid))
        throw new Failure("Xbox identity mismatch");
      var gamertag = profile.getSettings().get("Gamertag");
      if (gamertag == null || gamertag.isBlank()) throw new Failure("Xbox Gamertag is missing");
      return new Issued(xuid, gamertag);
    } catch (TimeoutException error) {
      throw new Failure("Device code expired");
    } catch (IOException | RuntimeException error) {
      // The SDK's HTTP implementation wraps interrupted requests in IOException.
      for (Throwable cause = error; cause != null; cause = cause.getCause()) {
        if (cause instanceof InterruptedException interrupted) throw interrupted;
      }
      ensureNotInterrupted();
      if (error instanceof Failure failure) throw failure;
      LOGGER.warn(
          "Authentication failed: stage={}, exception={}", stage, error.getClass().getName());
      if (error instanceof MsaRequestException msa) {
        throw new Failure(
            switch (msa.getError()) {
              case "authorization_declined", "access_denied" -> "Authorization declined";
              case "expired_token", "code_expired" -> "Device code expired";
              default -> "Microsoft authorization failed";
            });
      }
      throw new Failure("Authentication service unavailable");
    }
  }

  private Prompt prompt(MsaDeviceCode code, long requestedAt) {
    URI uri = URI.create(code.getVerificationUri());
    if (!"https".equals(uri.getScheme())
        || uri.getUserInfo() != null
        || uri.getFragment() != null
        || !VERIFICATION_HOSTS.contains(uri.getHost()))
      throw new Failure("Invalid Microsoft verification URL");
    long remaining = code.getExpireTimeMs() - System.currentTimeMillis();
    if (remaining <= 0
        || remaining > 3_600_000
        || code.getIntervalMs() <= 0
        || code.getIntervalMs() > 3_600_000) throw new Failure("Invalid authorization lifetime");
    return new Prompt(
        code.getUserCode(), uri, requestedAt + TimeUnit.MILLISECONDS.toNanos(remaining));
  }

  private void ensureActive(Prompt prompt) throws InterruptedException {
    ensureNotInterrupted();
    if (clock.getAsLong() - prompt.expiresAtNanos() >= 0) throw new Failure("Device code expired");
  }

  private static void ensureNotInterrupted() throws InterruptedException {
    if (Thread.interrupted())
      throw new InterruptedException("Authentication operation interrupted");
  }

  /** Retain the optional identity claim which the SDK's token model does not expose. */
  private static final class IdentityRequest extends XblXstsAuthorizeRequest {
    private Xuid claimedXuid;

    private IdentityRequest(XblUserToken user) throws MalformedURLException {
      super(null, user, null, XblConstants.XBL_XSTS_RELYING_PARTY);
    }

    @Override
    public XblXstsToken handle(HttpResponse response, GsonObject json) {
      var claims = json.reqObject("DisplayClaims").reqArray("xui").getObject(0);
      if (claims.has("xid")) claimedXuid = Xuid.parse(claims.reqString("xid"));
      return super.handle(response, json);
    }
  }
}
