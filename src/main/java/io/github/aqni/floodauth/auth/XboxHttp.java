package io.github.aqni.floodauth.auth;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;
import static io.github.aqni.floodauth.auth.XboxAuthorization.failure;

import module java.base;
import module java.net.http;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.aqni.floodauth.auth.XboxAuthorization.Failure;
import net.lenni0451.commons.gson.elements.GsonObject;
import net.lenni0451.commons.httpclient.requests.HttpContentRequest;
import net.raphimc.minecraftauth.util.http.responsehandler.JsonHttpResponseHandler;

/** Each exchange shares a single deadline across all of its HTTP requests. */
final class XboxHttp {
  enum Stage {
    DEVICE_CODE("devicecode"),
    TOKEN("token"),
    USER_AUTH("xbox-user"),
    XSTS("xsts"),
    PROFILE("profile");

    final String label;

    Stage(String label) {
      this.label = label;
    }
  }

  record Response(net.lenni0451.commons.httpclient.HttpResponse raw, GsonObject body) {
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
        throw failure("Authentication service rejected the request");
      return body;
    }
  }

  private final LongSupplier clock;
  private final Duration requestTimeout;
  private final HttpClient http;

  private final UnaryOperator<URI> endpoints;

  XboxHttp(LongSupplier clock, Duration requestTimeout, UnaryOperator<URI> endpoints) {
    this.endpoints = endpoints;
    this.clock = clock;
    if (!requestTimeout.isPositive()) {
      throw new IllegalArgumentException("requestTimeout must be positive");
    }
    this.requestTimeout = requestTimeout;
    http =
        HttpClient.newBuilder()
            .connectTimeout(requestTimeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
  }

  Exchange until(long deadlineNanos) {
    return new Exchange(deadlineNanos);
  }

  final class Exchange {
    private final long deadlineNanos;
    private Stage lastStage;
    private boolean successfulResponse;

    private Exchange(long deadlineNanos) {
      this.deadlineNanos = deadlineNanos;
    }

    void logInvalidResponse(String reason) {
      if (successfulResponse)
        LOGGER.warn(
            "Authentication response rejected: stage={}, reason={}", lastStage.label, reason);
    }

    void ensureActive() throws InterruptedException {
      ensureNotInterrupted();
      if (clock.getAsLong() - deadlineNanos >= 0) {
        throw failure("Authentication operation timed out");
      }
    }

    // Run SDK requests on the interruptible JDK transport under the shared deadline.
    Response send(Stage stage, net.lenni0451.commons.httpclient.requests.HttpRequest sdk)
        throws InterruptedException {
      lastStage = stage;
      successfulResponse = false;
      ensureActive();
      long remaining = Math.min(requestTimeout.toNanos(), deadlineNanos - clock.getAsLong());
      if (remaining <= 0) {
        throw failure("Authentication operation timed out");
      }

      try {
        var uri = endpoints.apply(URI.create(sdk.getURL().toExternalForm()));
        var request = HttpRequest.newBuilder(uri);
        sdk.getHeaders()
            .forEach((key, values) -> values.forEach(value -> request.header(key, value)));
        var bodyPublisher = HttpRequest.BodyPublishers.noBody();
        if (sdk instanceof HttpContentRequest post && post.hasContent()) {
          var content = post.getContent();
          request.header("Content-Type", content.getType().toString());
          bodyPublisher = HttpRequest.BodyPublishers.ofByteArray(content.getAsBytes());
        }
        request
            .timeout(Duration.ofNanos(remaining))
            .header("Accept", "application/json")
            .method(sdk.getMethod(), bodyPublisher);
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        ensureActive();
        int status = response.statusCode();
        boolean retryable = status == 429 || status >= 500;
        JsonObject body = null;
        try {
          body =
              JsonParser.parseString(new String(response.body(), StandardCharsets.UTF_8))
                  .getAsJsonObject();
        } catch (RuntimeException ignored) {
          // Never log parser exceptions: they may embed response bodies or credentials.
        }
        boolean pending =
            stage == Stage.TOKEN
                && status == 400
                && body != null
                && body.get("error") instanceof com.google.gson.JsonPrimitive error
                && error.isString()
                && Set.of("authorization_pending", "slow_down").contains(error.getAsString());
        if (!pending && (status < 200 || status >= 300 || body == null)) {
          var level =
              expectedRefusal(stage, status, body)
                  ? org.slf4j.event.Level.INFO
                  : org.slf4j.event.Level.WARN;
          LOGGER
              .atLevel(level)
              .log(
                  "Authentication HTTP failure: stage={}, status={}, jsonValid={}, {}",
                  stage.label,
                  status,
                  body != null,
                  stage == Stage.DEVICE_CODE || stage == Stage.TOKEN
                      ? XboxAuthorization.oauthDiagnostic(body == null ? new JsonObject() : body)
                      : xboxDiagnostic(body));
        }
        if (retryable) {
          long delay =
              response
                  .headers()
                  .firstValue("Retry-After")
                  .map(XboxHttp::parseRetryAfterNanos)
                  .orElse(0L);
          throw Failure.unavailable(delay);
        }
        if (body == null) throw failure("Invalid authentication response");
        successfulResponse = status >= 200 && status < 300;
        return new Response(
            new net.lenni0451.commons.httpclient.HttpResponse(
                sdk.getURL(), status, response.body(), response.headers().map()),
            new GsonObject(body));
      } catch (IOException error) {
        LOGGER.warn(
            "Authentication HTTP failure: stage={}, outcome=transport_error, exception={}",
            stage.label,
            error.getClass().getName());
        throw Failure.unavailable(0);
      }
    }
  }

  private static boolean expectedRefusal(Stage stage, int status, JsonObject body) {
    return stage == Stage.TOKEN
        && status == 400
        && body != null
        && body.get("error") instanceof com.google.gson.JsonPrimitive error
        && error.isString()
        && Set.of("authorization_declined", "access_denied", "expired_token", "code_expired")
            .contains(error.getAsString());
  }

  /** XSTS diagnostic numbers only; never log messages, redirect URLs or response bodies. */
  static String xboxDiagnostic(JsonObject body) {
    if (body != null
        && body.get("XErr") instanceof com.google.gson.JsonPrimitive value
        && value.isNumber()
        && value.getAsString().matches("[0-9]{1,10}")) {
      long code = Long.parseLong(value.getAsString());
      if (code <= 0xffff_ffffL) return "xerr=" + code;
    }
    return "xerr=unrecognized";
  }

  static void ensureNotInterrupted() throws InterruptedException {
    if (Thread.interrupted()) {
      throw new InterruptedException("Authentication operation interrupted");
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
}
