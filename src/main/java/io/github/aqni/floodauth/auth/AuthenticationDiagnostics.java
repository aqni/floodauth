package io.github.aqni.floodauth.auth;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import module java.base;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** Logs only allowlisted upstream error codes. */
final class AuthenticationDiagnostics {
  private AuthenticationDiagnostics() {}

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

  static void logResponse(String stage, int status, JsonObject body) {
    boolean pending =
        stage.equals("token")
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
              stage,
              status,
              body != null,
              stage.equals("devicecode") || stage.equals("token")
                  ? oauthDiagnostic(body == null ? new JsonObject() : body)
                  : xboxDiagnostic(body));
    }
  }

  private static boolean expectedRefusal(String stage, int status, JsonObject body) {
    return stage.equals("token")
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
}
