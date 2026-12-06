package io.github.aqni.floodauth.auth;

import static io.github.aqni.floodauth.auth.XboxHttp.Stage.*;

import module java.base;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.github.aqni.floodauth.auth.XboxHttp.Response;
import net.lenni0451.commons.gson.elements.GsonObject;
import net.lenni0451.commons.httpclient.content.impl.URLEncodedFormContent;
import net.lenni0451.commons.httpclient.requests.impl.PostRequest;
import net.raphimc.minecraftauth.msa.data.MsaConstants;
import net.raphimc.minecraftauth.msa.data.MsaEnvironment;
import net.raphimc.minecraftauth.msa.model.MsaApplicationConfig;
import net.raphimc.minecraftauth.msa.model.MsaToken;
import net.raphimc.minecraftauth.msa.request.MsaDeviceCodeRequest;
import net.raphimc.minecraftauth.xbl.data.XblConstants;
import net.raphimc.minecraftauth.xbl.request.XblUserAuthenticateRequest;
import net.raphimc.minecraftauth.xbl.request.XblUserProfileSettingsRequest;
import net.raphimc.minecraftauth.xbl.request.XblXstsAuthorizeRequest;

/** Bounded synchronous Xbox operations; callers choose the executor and own their results. */
public final class XboxAuthorization {
  public static final String SCOPE = MsaConstants.SCOPE_NO_OFFLINE_ACCESS;
  private static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code";
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration OPERATION_TIMEOUT = Duration.ofSeconds(10);
  private static final Set<String> VERIFICATION_HOSTS =
      Set.of("microsoft.com", "www.microsoft.com", "login.microsoftonline.com", "login.live.com");
  private static final Set<String> OAUTH_ERRORS =
      Set.of(
          "authorization_pending",
          "slow_down",
          "authorization_declined",
          "access_denied",
          "expired_token",
          "bad_verification_code",
          "code_expired",
          "invalid_grant",
          "invalid_client",
          "invalid_scope",
          "unauthorized_client",
          "unsupported_grant_type",
          "invalid_request",
          "interaction_required",
          "consent_required",
          "login_required",
          "server_error",
          "temporarily_unavailable");

  static UnaryOperator<URI> microsoftEndpoints() {
    return UnaryOperator.identity();
  }

  public record Prompt(String userCode, URI verificationUri) {}

  /**
   * Immutable authorization snapshot; exposes the prompt and remaining lifetime, never the device
   * secret.
   */
  public static final class DeviceGrant {
    private final Prompt prompt;
    private final String deviceCode;
    private final long expiresAtNanos;
    private final long nextCheckNanos;
    private final long intervalNanos;
    private final LongSupplier clock;

    private DeviceGrant(
        Prompt prompt,
        String deviceCode,
        long expiresAtNanos,
        long nextCheckNanos,
        long intervalNanos,
        LongSupplier clock) {
      this.prompt = prompt;
      this.deviceCode = deviceCode;
      this.expiresAtNanos = expiresAtNanos;
      this.nextCheckNanos = nextCheckNanos;
      this.intervalNanos = intervalNanos;
      this.clock = clock;
    }

    public Prompt prompt() {
      return prompt;
    }

    public Duration remaining() {
      return Duration.ofNanos(Math.max(0, expiresAtNanos - clock.getAsLong()));
    }

    @Override
    public String toString() {
      return "DeviceGrant[prompt=" + prompt + "]";
    }
  }

  public sealed interface CheckResult permits Issued, Waiting {}

  public record Issued(Xuid xuid, String gamertag) implements CheckResult {}

  public enum Pending {
    WAITING,
    COOLDOWN,
    RETRY
  }

  public record Waiting(Pending reason, DeviceGrant next) implements CheckResult {}

  /** Only local messages are exposed to clients; raw responses and credentials are never logged. */
  public static final class Failure extends RuntimeException {
    private final boolean retryable;
    private final long retryAfterNanos;

    static Failure unavailable(long delay) {
      return new Failure("Authentication service unavailable", true, delay);
    }

    private Failure(String message, boolean retryable) {
      this(message, retryable, 0);
    }

    private Failure(String message, boolean retryable, long retryAfterNanos) {
      super(message);
      this.retryable = retryable;
      this.retryAfterNanos = retryAfterNanos;
    }
  }

  private final MsaApplicationConfig application;
  private final LongSupplier clock;
  private final XboxHttp http;

  public XboxAuthorization(String clientId) {
    this(clientId, microsoftEndpoints(), System::nanoTime, REQUEST_TIMEOUT);
  }

  XboxAuthorization(
      String clientId, UnaryOperator<URI> endpoints, LongSupplier clock, Duration requestTimeout) {
    application =
        new MsaApplicationConfig(UUID.fromString(clientId).toString(), SCOPE)
            .withEnvironment(MsaEnvironment.MICROSOFT_ONLINE_CONSUMERS);
    this.clock = clock;
    http = new XboxHttp(clock, requestTimeout, endpoints);
  }

  /**
   * Requests a device code within the service operation limit; never polls automatically.
   *
   * @throws InterruptedException if the caller interrupts this blocking operation
   */
  public DeviceGrant begin() throws InterruptedException {
    long requestedAt = clock.getAsLong();
    long deadline = requestedAt + OPERATION_TIMEOUT.toNanos();
    var exchange = http.until(deadline);
    try {
      var response = exchange.send(DEVICE_CODE, new MsaDeviceCodeRequest(application));
      var json = response.requireSuccess();
      String deviceCode = json.reqString("device_code");
      String userCode = json.reqString("user_code");
      URI verificationUri = parseVerificationUri(json);
      int expiresInSeconds = json.reqInt("expires_in");
      int intervalSeconds = json.has("interval") ? json.reqInt("interval") : 5;
      if (expiresInSeconds < 1
          || expiresInSeconds > 3600
          || intervalSeconds < 1
          || intervalSeconds > 3600) {
        throw failure("Invalid authorization lifetime");
      }
      exchange.ensureActive();

      long intervalNanos = Duration.ofSeconds(intervalSeconds).toNanos();
      return new DeviceGrant(
          new Prompt(userCode, verificationUri),
          deviceCode,
          requestedAt + Duration.ofSeconds(expiresInSeconds).toNanos(),
          clock.getAsLong() + intervalNanos,
          intervalNanos,
          clock);
    } catch (MalformedURLException error) {
      throw new IllegalStateException("Invalid authentication endpoint", error);
    } catch (RuntimeException error) {
      // Parsing errors may contain upstream field values, including device credentials.
      var safe =
          error instanceof Failure failure ? failure : failure("Invalid authentication response");
      exchange.logInvalidResponse(safe.getMessage());
      throw safe;
    }
  }

  /**
   * Checks this snapshot once, bounded by its lifetime and the service operation limit. Waiting
   * returns the next immutable snapshot, including cooldown and retry backoff.
   *
   * @throws InterruptedException if the caller interrupts this blocking operation
   */
  public CheckResult check(DeviceGrant grant) throws InterruptedException {
    long now = clock.getAsLong();
    if (now - grant.expiresAtNanos >= 0) {
      throw failure("Device code expired");
    }
    XboxHttp.ensureNotInterrupted();
    if (now - grant.nextCheckNanos < 0) {
      return new Waiting(Pending.COOLDOWN, grant);
    }

    long remaining = Math.min(grant.expiresAtNanos - now, OPERATION_TIMEOUT.toNanos());
    var exchange = http.until(now + remaining);
    try {
      Response response;
      try {
        // The consumers v2 endpoint uses the full device-code grant URN.
        var request = new PostRequest(application.getEnvironment().getTokenUrl());
        request.setContent(
            new URLEncodedFormContent(
                Map.of(
                    "client_id",
                    application.getClientId(),
                    "grant_type",
                    GRANT_TYPE,
                    "device_code",
                    grant.deviceCode)));
        response = exchange.send(TOKEN, request);
      } catch (Failure error) {
        // Only failures of the token request can return a retry snapshot.
        exchange.ensureActive();
        if (!error.retryable) throw error;
        long interval = Math.min(grant.intervalNanos * 2, Duration.ofMinutes(1).toNanos());
        return pending(Pending.RETRY, grant, interval, Math.max(interval, error.retryAfterNanos));
      }
      if (response.status() == 400) {
        return handleTokenError(grant, response.body());
      }
      var token = response.requireSuccess();
      if (!"Bearer".equalsIgnoreCase(token.reqString("token_type"))
          || !Set.of(token.reqString("scope").split(" +")).equals(Set.of(SCOPE))) {
        throw failure("Unexpected Microsoft token permissions");
      }
      return fetchAccount(exchange, token.reqString("access_token"));
    } catch (MalformedURLException error) {
      throw new IllegalStateException("Invalid authentication endpoint", error);
    } catch (RuntimeException error) {
      var safe =
          error instanceof Failure failure ? failure : failure("Invalid authentication response");
      exchange.logInvalidResponse(safe.getMessage());
      throw safe;
    } finally {
      if (clock.getAsLong() - grant.expiresAtNanos >= 0) {
        throw failure("Device code expired");
      }
      exchange.ensureActive();
    }
  }

  private Waiting handleTokenError(DeviceGrant grant, GsonObject response) {
    String error = response.reqString("error");
    if (error.equals("authorization_pending") || error.equals("slow_down")) {
      long interval =
          grant.intervalNanos + (error.equals("slow_down") ? Duration.ofSeconds(5).toNanos() : 0);
      return pending(Pending.WAITING, grant, interval, interval);
    }
    throw failure(
        switch (error) {
          case "authorization_declined", "access_denied" -> "Authorization declined";
          case "expired_token" -> "Device code expired";
          default -> "Microsoft authorization failed";
        });
  }

  /** Bounded allowlisted fields only; never include descriptions, URLs, IDs or raw JSON. */
  static String oauthDiagnostic(JsonObject response) {
    String error = "unrecognized";
    if (response.get("error") instanceof com.google.gson.JsonPrimitive value
        && value.isString()
        && OAUTH_ERRORS.contains(value.getAsString())) {
      error = value.getAsString();
    }
    var codes = new ArrayList<Integer>();
    if (response.get("error_codes") instanceof JsonArray values) {
      for (int i = 0; i < Math.min(values.size(), 8); i++) {
        if (!(values.get(i) instanceof com.google.gson.JsonPrimitive value) || !value.isNumber())
          continue;
        String digits = value.getAsString();
        if (!digits.matches("[0-9]{1,10}")) continue;
        try {
          codes.add(Integer.parseInt(digits));
        } catch (NumberFormatException ignored) {
          // Out-of-range values are not useful Microsoft diagnostic codes.
        }
      }
    }
    return "error=" + error + ", error_codes=" + codes;
  }

  private Waiting pending(Pending reason, DeviceGrant grant, long intervalNanos, long delayNanos) {
    var next =
        new DeviceGrant(
            grant.prompt(),
            grant.deviceCode,
            grant.expiresAtNanos,
            clock.getAsLong() + delayNanos,
            intervalNanos,
            clock);
    return new Waiting(reason, next);
  }

  private Issued fetchAccount(XboxHttp.Exchange exchange, String accessToken)
      throws InterruptedException, MalformedURLException {
    // Used immediately, without caching or refreshing the Microsoft token.
    var userRequest =
        new XblUserAuthenticateRequest(application, new MsaToken(0, accessToken, null));
    var user = exchange.send(USER_AUTH, userRequest).decode(userRequest);
    var xstsRequest =
        new XblXstsAuthorizeRequest(null, user, null, XblConstants.XBL_XSTS_RELYING_PARTY);
    var response = exchange.send(XSTS, xstsRequest);
    var xsts = response.decode(xstsRequest);
    // The SDK's XSTS model omits the optional XUID used to verify the self profile.
    var claims = response.body().reqObject("DisplayClaims").reqArray("xui").getObject(0);
    var claimedXuid = claims.has("xid") ? Xuid.parse(claims.reqString("xid")) : null;
    var profileRequest = new XblUserProfileSettingsRequest(xsts, "me", "Gamertag");
    var profile = exchange.send(PROFILE, profileRequest).decode(profileRequest);
    var xuid = Xuid.parse(profile.getId());
    if (claimedXuid != null && !claimedXuid.equals(xuid)) throw failure("Xbox identity mismatch");
    var gamertag = profile.getSettings().get("Gamertag");
    if (gamertag == null) throw failure("Xbox Gamertag is missing");
    return new Issued(xuid, gamertag);
  }

  private static URI parseVerificationUri(GsonObject response) {
    URI uri = URI.create(response.reqString("verification_uri"));
    if (!"https".equals(uri.getScheme())
        || uri.getUserInfo() != null
        || uri.getFragment() != null
        || !VERIFICATION_HOSTS.contains(uri.getHost())) {
      throw failure("Invalid Microsoft verification URL");
    }
    return uri;
  }

  static Failure failure(String message) {
    return new Failure(message, false);
  }
}
