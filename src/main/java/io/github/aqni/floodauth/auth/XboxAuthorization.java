package io.github.aqni.floodauth.auth;

import static io.github.aqni.floodauth.auth.XboxHttp.Stage.*;

import module java.base;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.github.aqni.floodauth.auth.XboxHttp.Response;

/** Bounded synchronous Xbox operations; callers choose the executor and own their results. */
public final class XboxAuthorization {
  public static final String SCOPE = "XboxLive.signin";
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

  public record Endpoints(URI deviceCode, URI token, URI userAuth, URI xsts, URI profile) {
    public static Endpoints microsoft() {
      return new Endpoints(
          URI.create("https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode"),
          URI.create("https://login.microsoftonline.com/consumers/oauth2/v2.0/token"),
          URI.create("https://user.auth.xboxlive.com/user/authenticate"),
          URI.create("https://xsts.auth.xboxlive.com/xsts/authorize"),
          URI.create("https://profile.xboxlive.com/users/me/profile/settings?settings=Gamertag"));
    }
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

  private final String clientId;
  private final Endpoints endpoints;
  private final LongSupplier clock;
  private final XboxHttp http;

  public XboxAuthorization(String clientId) {
    this(clientId, Endpoints.microsoft(), System::nanoTime, REQUEST_TIMEOUT);
  }

  XboxAuthorization(
      String clientId, Endpoints endpoints, LongSupplier clock, Duration requestTimeout) {
    this.clientId = UUID.fromString(clientId).toString();
    this.endpoints = endpoints;
    this.clock = clock;
    http = new XboxHttp(clock, requestTimeout);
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
      var response =
          exchange.postForm(
              DEVICE_CODE, endpoints.deviceCode(), Map.of("client_id", clientId, "scope", SCOPE));
      var json = response.requireSuccess();
      String deviceCode = text(json, "device_code");
      String userCode = text(json, "user_code");
      URI verificationUri = parseVerificationUri(json);
      int expiresInSeconds = json.get("expires_in").getAsInt();
      int intervalSeconds = json.has("interval") ? json.get("interval").getAsInt() : 5;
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
        response =
            exchange.postForm(
                TOKEN,
                endpoints.token(),
                Map.of(
                    "client_id",
                    clientId,
                    "grant_type",
                    GRANT_TYPE,
                    "device_code",
                    grant.deviceCode));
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
      if (!"Bearer".equalsIgnoreCase(text(token, "token_type"))
          || !Set.of(text(token, "scope").split(" +")).equals(Set.of(SCOPE))) {
        throw failure("Unexpected Microsoft token permissions");
      }
      return fetchAccount(exchange, text(token, "access_token"));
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

  private Waiting handleTokenError(DeviceGrant grant, JsonObject response) {
    String error = text(response, "error");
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
      throws InterruptedException {
    var properties = new JsonObject();
    properties.addProperty("AuthMethod", "RPS");
    properties.addProperty("SiteName", "user.auth.xboxlive.com");
    properties.addProperty("RpsTicket", "d=" + accessToken);
    var user =
        exchange.postXbox(
            USER_AUTH, endpoints.userAuth(), authBody(properties, "http://auth.xboxlive.com"));

    var xstsProperties = new JsonObject();
    xstsProperties.addProperty("SandboxId", "RETAIL");
    var tokens = new JsonArray();
    tokens.add(text(user, "Token"));
    xstsProperties.add("UserTokens", tokens);
    var xsts =
        exchange.postXbox(XSTS, endpoints.xsts(), authBody(xstsProperties, "http://xboxlive.com"));

    var claims =
        xsts.getAsJsonObject("DisplayClaims").getAsJsonArray("xui").get(0).getAsJsonObject();
    String authorization = "XBL3.0 x=" + text(claims, "uhs") + ";" + text(xsts, "Token");
    return parseAccount(exchange.getProfile(endpoints.profile(), authorization), claims);
  }

  private static URI parseVerificationUri(JsonObject response) {
    URI uri = URI.create(text(response, "verification_uri"));
    if (!"https".equals(uri.getScheme())
        || uri.getUserInfo() != null
        || uri.getFragment() != null
        || !VERIFICATION_HOSTS.contains(uri.getHost())) {
      throw failure("Invalid Microsoft verification URL");
    }
    return uri;
  }

  private static Issued parseAccount(JsonObject response, JsonObject claims) {
    var profiles = response.getAsJsonArray("profileUsers");
    if (profiles.size() != 1) {
      throw failure("Invalid Xbox self profile");
    }
    var profile = profiles.get(0).getAsJsonObject();
    var xuid = Xuid.parse(text(profile, "id"));
    if (claims.has("xid") && !Xuid.parse(text(claims, "xid")).equals(xuid)) {
      throw failure("Xbox identity mismatch");
    }

    String gamertag = null;
    for (var setting : profile.getAsJsonArray("settings")) {
      var entry = setting.getAsJsonObject();
      if ("Gamertag".equals(text(entry, "id"))) {
        if (gamertag != null) {
          throw failure("Invalid Xbox self profile");
        }
        gamertag = text(entry, "value");
      }
    }
    if (gamertag == null) {
      throw failure("Xbox Gamertag is missing");
    }
    return new Issued(xuid, gamertag);
  }

  private static JsonObject authBody(JsonObject properties, String relyingParty) {
    var body = new JsonObject();
    body.add("Properties", properties);
    body.addProperty("RelyingParty", relyingParty);
    body.addProperty("TokenType", "JWT");
    return body;
  }

  private static String text(JsonObject json, String key) {
    if (!json.has(key)
        || !json.get(key).isJsonPrimitive()
        || !json.get(key).getAsJsonPrimitive().isString()) {
      throw failure("Invalid authentication response");
    }
    return json.get(key).getAsString();
  }

  static Failure failure(String message) {
    return new Failure(message, false);
  }
}
