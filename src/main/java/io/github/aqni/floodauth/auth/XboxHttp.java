package io.github.aqni.floodauth.auth;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;
import static io.github.aqni.floodauth.auth.XboxAuthorization.failure;

import module java.base;
import module java.net.http;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.aqni.floodauth.auth.XboxAuthorization.Failure;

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

  record Response(int status, JsonObject body) {
    JsonObject requireSuccess() {
      if (status < 200 || status >= 300)
        throw failure("Authentication service rejected the request");
      return body;
    }
  }

  private final LongSupplier clock;
  private final Duration requestTimeout;
  private final HttpClient http;

  XboxHttp(LongSupplier clock, Duration requestTimeout) {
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

    Response postForm(Stage stage, URI uri, Map<String, String> fields)
        throws InterruptedException {
      return send(
          stage,
          HttpRequest.newBuilder(uri)
              .header("Content-Type", "application/x-www-form-urlencoded")
              .POST(HttpRequest.BodyPublishers.ofString(form(fields))));
    }

    JsonObject postXbox(Stage stage, URI uri, JsonObject body) throws InterruptedException {
      return send(
              stage,
              HttpRequest.newBuilder(uri)
                  .header("Content-Type", "application/json")
                  .header("x-xbl-contract-version", "1")
                  .POST(HttpRequest.BodyPublishers.ofString(body.toString())))
          .requireSuccess();
    }

    JsonObject getProfile(URI uri, String authorization) throws InterruptedException {
      return send(
              Stage.PROFILE,
              HttpRequest.newBuilder(uri)
                  .header("Authorization", authorization)
                  .header("x-xbl-contract-version", "2"))
          .requireSuccess();
    }

    private Response send(Stage stage, HttpRequest.Builder request) throws InterruptedException {
      lastStage = stage;
      successfulResponse = false;
      ensureActive();
      long remaining = Math.min(requestTimeout.toNanos(), deadlineNanos - clock.getAsLong());
      if (remaining <= 0) {
        throw failure("Authentication operation timed out");
      }

      request.timeout(Duration.ofNanos(remaining)).header("Accept", "application/json");

      try {
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        ensureActive();
        int status = response.statusCode();
        boolean retryable = status == 429 || status >= 500;
        JsonObject body = null;
        try {
          body = JsonParser.parseString(response.body()).getAsJsonObject();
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
        return new Response(status, body);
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

  private static String form(Map<String, String> values) {
    return values.entrySet().stream()
        .map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
        .collect(Collectors.joining("&"));
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }
}
