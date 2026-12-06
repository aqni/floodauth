package io.github.aqni.floodauth.auth;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import module java.base;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import net.lenni0451.commons.gson.elements.GsonObject;
import net.lenni0451.commons.httpclient.HttpClient;
import net.lenni0451.commons.httpclient.HttpResponse;
import net.lenni0451.commons.httpclient.content.impl.URLEncodedFormContent;
import net.lenni0451.commons.httpclient.requests.HttpRequest;
import net.lenni0451.commons.httpclient.requests.impl.PostRequest;
import net.lenni0451.commons.httpclient.retry.RetryAction;
import net.lenni0451.commons.httpclient.retry.RetryConfig;
import net.raphimc.minecraftauth.MinecraftAuth;
import net.raphimc.minecraftauth.msa.data.MsaConstants;
import net.raphimc.minecraftauth.msa.data.MsaEnvironment;
import net.raphimc.minecraftauth.msa.model.MsaApplicationConfig;
import net.raphimc.minecraftauth.msa.model.MsaToken;
import net.raphimc.minecraftauth.msa.request.MsaDeviceCodeRequest;
import net.raphimc.minecraftauth.util.http.responsehandler.JsonHttpResponseHandler;
import net.raphimc.minecraftauth.xbl.data.XblConstants;
import net.raphimc.minecraftauth.xbl.request.XblUserAuthenticateRequest;
import net.raphimc.minecraftauth.xbl.request.XblUserProfileSettingsRequest;
import net.raphimc.minecraftauth.xbl.request.XblXstsAuthorizeRequest;
import org.slf4j.event.Level;

/** Bounded synchronous Xbox operations; callers choose the executor and own their results. */
public final class XboxAuthorization {
  public static final String SCOPE = MsaConstants.SCOPE_NO_OFFLINE_ACCESS;
  private static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code";
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration OPERATION_TIMEOUT = Duration.ofSeconds(10);
  private static final Set<String> VERIFICATION_HOSTS =
      Set.of("microsoft.com", "www.microsoft.com", "login.microsoftonline.com", "login.live.com");

  static HttpClient newClient() {
    return MinecraftAuth.createHttpClient("FloodAuth");
  }

  public record Prompt(String userCode, URI verificationUri, long expiresAtNanos) {}

  public record Issued(Xuid xuid, String gamertag) {}

  /** One device authorization, owned by the thread running the login. */
  final class DeviceGrant {
    final Prompt prompt;
    private final String deviceCode;
    private long intervalNanos;
    private long nextPollNanos;

    DeviceGrant(Prompt prompt, String deviceCode, long intervalNanos) {
      this.prompt = prompt;
      this.deviceCode = deviceCode;
      reschedule(intervalNanos, intervalNanos);
    }

    long delayNanos() {
      long now = clock.getAsLong();
      return Math.min(nextPollNanos - now, prompt.expiresAtNanos() - now);
    }

    private void reschedule(long interval, long delay) {
      intervalNanos = interval;
      nextPollNanos = clock.getAsLong() + delay;
    }
  }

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
  private final Supplier<HttpClient> clients;
  private final Duration requestTimeout;

  public XboxAuthorization(String clientId) {
    this(clientId, XboxAuthorization::newClient, System::nanoTime, REQUEST_TIMEOUT);
  }

  XboxAuthorization(
      String clientId, Supplier<HttpClient> clients, LongSupplier clock, Duration requestTimeout) {
    application =
        new MsaApplicationConfig(UUID.fromString(clientId).toString(), SCOPE)
            .withEnvironment(MsaEnvironment.MICROSOFT_ONLINE_CONSUMERS);
    this.clock = clock;
    if (!requestTimeout.isPositive())
      throw new IllegalArgumentException("requestTimeout must be positive");
    this.requestTimeout = requestTimeout;
    this.clients = clients;
  }

  /** Shows the device code once, then waits interruptibly for the verified Xbox identity. */
  public Issued authorize(Consumer<Prompt> showPrompt) throws InterruptedException {
    var grant = begin();
    if (grant.prompt.expiresAtNanos() - clock.getAsLong() <= 0)
      throw failure("Device code expired");
    showPrompt.accept(grant.prompt);
    while (true) {
      TimeUnit.NANOSECONDS.sleep(grant.delayNanos());
      var issued = poll(grant);
      if (issued != null) return issued;
    }
  }

  DeviceGrant begin() throws InterruptedException {
    long requestedAt = clock.getAsLong();
    long deadline = requestedAt + OPERATION_TIMEOUT.toNanos();
    var exchange = new Exchange(deadline);
    try {
      var response = exchange.send("devicecode", new MsaDeviceCodeRequest(application));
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
          new Prompt(
              userCode,
              verificationUri,
              requestedAt + Duration.ofSeconds(expiresInSeconds).toNanos()),
          deviceCode,
          intervalNanos);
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

  /** Returns null after scheduling the next attempt for a still-pending device grant. */
  Issued poll(DeviceGrant grant) throws InterruptedException {
    long now = clock.getAsLong();
    if (now - grant.prompt.expiresAtNanos() >= 0) {
      throw failure("Device code expired");
    }

    long remaining = Math.min(grant.prompt.expiresAtNanos() - now, OPERATION_TIMEOUT.toNanos());
    var exchange = new Exchange(now + remaining);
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
        response = exchange.send("token", request);
      } catch (Failure error) {
        // Only a failed token request can retry the device code.
        exchange.ensureActive();
        if (!error.retryable) throw error;
        long interval =
            Math.max(
                grant.intervalNanos,
                Math.min(grant.intervalNanos * 2, Duration.ofMinutes(1).toNanos()));
        grant.reschedule(interval, Math.max(interval, error.retryAfterNanos));
        return null;
      }
      if (response.status() == 400) {
        handleTokenError(grant, response);
        return null;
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
      if (clock.getAsLong() - grant.prompt.expiresAtNanos() >= 0) {
        throw failure("Device code expired");
      }
      exchange.ensureActive();
    }
  }

  private void handleTokenError(DeviceGrant grant, Response response) {
    String error = response.body().getString("error");
    switch (error) {
      case "authorization_pending" -> grant.reschedule(grant.intervalNanos, grant.intervalNanos);
      case "slow_down" -> {
        long interval = grant.intervalNanos + Duration.ofSeconds(5).toNanos();
        grant.reschedule(interval, interval);
      }
      case "authorization_declined", "access_denied" ->
          throw response.rejected(Level.INFO, "Authorization declined");
      case "expired_token" -> throw response.rejected(Level.INFO, "Device code expired");
      case "code_expired" -> throw response.rejected(Level.INFO, "Microsoft authorization failed");
      case null -> throw response.rejected(Level.WARN, "Invalid authentication response");
      default -> throw response.rejected(Level.WARN, "Microsoft authorization failed");
    }
  }

  private Issued fetchAccount(Exchange exchange, String accessToken)
      throws InterruptedException, MalformedURLException {
    // Used immediately, without caching or refreshing the Microsoft token.
    var userRequest =
        new XblUserAuthenticateRequest(application, new MsaToken(0, accessToken, null));
    var user = exchange.send("xbox-user", userRequest).decode(userRequest);
    var xstsRequest =
        new XblXstsAuthorizeRequest(null, user, null, XblConstants.XBL_XSTS_RELYING_PARTY);
    var response = exchange.send("xsts", xstsRequest);
    var xsts = response.decode(xstsRequest);
    // The SDK's XSTS model omits the optional XUID used to verify the self profile.
    var claims = response.body().reqObject("DisplayClaims").reqArray("xui").getObject(0);
    var claimedXuid = claims.has("xid") ? Xuid.parse(claims.reqString("xid")) : null;
    var profileRequest = new XblUserProfileSettingsRequest(xsts, "me", "Gamertag");
    var profile = exchange.send("profile", profileRequest).decode(profileRequest);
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

  private record Response(String stage, HttpResponse raw, GsonObject body) {
    private static final Set<String> OAUTH_ERRORS =
        Set.of(
            "authorization_declined",
            "access_denied",
            "expired_token",
            "code_expired",
            "authorization_pending",
            "slow_down",
            "invalid_grant",
            "bad_verification_code",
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

    int status() {
      return raw.getStatusCode();
    }

    <T> T decode(JsonHttpResponseHandler<T> handler) {
      var json = requireSuccess();
      try {
        return handler.handle(raw, json);
      } catch (IOException error) {
        throw failure("Invalid authentication response");
      }
    }

    GsonObject requireSuccess() {
      if (status() < 200 || status() >= 300)
        throw rejected(Level.WARN, "Authentication service rejected the request");
      return body;
    }

    Failure rejected(Level level, String reason) {
      logFailure(level);
      return failure(reason);
    }

    void logFailure(Level level) {
      var log = LOGGER.atLevel(level);
      var json = body == null ? null : body.getJsonObject();
      if (stage.equals("devicecode") || stage.equals("token")) {
        String error = body == null ? null : body.getString("error");
        var codes =
            json != null && json.get("error_codes") instanceof JsonArray array
                ? array.asList().stream()
                    .limit(8)
                    .flatMapToLong(value -> diagnosticCode(value, Integer.MAX_VALUE).stream())
                    .boxed()
                    .toList()
                : List.of();
        log.log(
            "Authentication HTTP failure: stage={}, status={}, jsonValid={}, error={}, error_codes={}",
            stage,
            status(),
            json != null,
            error != null && OAUTH_ERRORS.contains(error) ? error : "unrecognized",
            codes);
      } else {
        var xerr = diagnosticCode(json == null ? null : json.get("XErr"), 0xffff_ffffL);
        log.log(
            "Authentication HTTP failure: stage={}, status={}, jsonValid={}, xerr={}",
            stage,
            status(),
            json != null,
            xerr.isPresent() ? Long.toString(xerr.getAsLong()) : "unrecognized");
      }
    }

    private static OptionalLong diagnosticCode(JsonElement value, long max) {
      if (value instanceof JsonPrimitive number
          && number.isNumber()
          && number.getAsString().matches("[0-9]{1,10}")) {
        long code = Long.parseLong(number.getAsString());
        if (code <= max) return OptionalLong.of(code);
      }
      return OptionalLong.empty();
    }
  }

  private final class Exchange {
    // Isolate timeouts between logins and let the poll scheduler own retries.
    private final HttpClient client =
        clients.get().setRetryConfig(new RetryConfig(0, 0, ignored -> RetryAction.NO_RETRY));
    private final long deadlineNanos;
    private String lastSuccessfulStage;

    private Exchange(long deadlineNanos) {
      this.deadlineNanos = deadlineNanos;
    }

    void logInvalidResponse(String reason) {
      if (lastSuccessfulStage != null)
        LOGGER.warn(
            "Authentication response rejected: stage={}, reason={}", lastSuccessfulStage, reason);
    }

    void ensureActive() throws InterruptedException {
      if (Thread.interrupted())
        throw new InterruptedException("Authentication operation interrupted");
      if (clock.getAsLong() - deadlineNanos >= 0) {
        throw failure("Authentication operation timed out");
      }
    }

    Response send(String stage, HttpRequest request) throws InterruptedException {
      lastSuccessfulStage = null;
      ensureActive();
      long remaining = Math.min(requestTimeout.toNanos(), deadlineNanos - clock.getAsLong());
      if (remaining <= 0) {
        throw failure("Authentication operation timed out");
      }

      try {
        int millis = Math.clamp(TimeUnit.NANOSECONDS.toMillis(remaining), 1, Integer.MAX_VALUE);
        client.setConnectTimeout(millis).setReadTimeout(millis);
        var response = client.execute(request);
        ensureActive();
        int status = response.getStatusCode();
        GsonObject body = null;
        try {
          body =
              new GsonObject(
                  JsonParser.parseString(response.getContent().getAsString()).getAsJsonObject());
        } catch (RuntimeException ignored) {
          // Never log parser exceptions: they may embed response bodies or credentials.
        }
        var result = new Response(stage, response, body);
        if (status == 429 || status >= 500) {
          result.logFailure(Level.WARN);
          long delay =
              response
                  .getFirstHeader("Retry-After")
                  .map(XboxAuthorization::parseRetryAfterNanos)
                  .orElse(0L);
          throw Failure.unavailable(delay);
        }
        if (body == null) throw result.rejected(Level.WARN, "Invalid authentication response");
        if (status >= 200 && status < 300) lastSuccessfulStage = stage;
        return result;
      } catch (IOException error) {
        if (error.getCause() instanceof InterruptedException interrupted) throw interrupted;
        LOGGER.warn(
            "Authentication HTTP failure: stage={}, outcome=transport_error, exception={}",
            stage,
            error.getClass().getName());
        throw Failure.unavailable(0);
      }
    }
  }

  private static long parseRetryAfterNanos(String value) {
    try {
      return Math.max(0, Duration.ofSeconds(Long.parseLong(value)).toNanos());
    } catch (RuntimeException _) {
      try {
        var now = Instant.now();
        var retryAt = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        return Math.max(0, Duration.between(now, retryAt).toNanos());
      } catch (RuntimeException _) {
        return 0;
      }
    }
  }

  private static Failure failure(String message) {
    return new Failure(message, false);
  }
}
