package io.github.aqni.floodauth.profile;

import static io.github.aqni.floodauth.FloodAuthMod.LOGGER;

import com.google.common.collect.ImmutableMultimap;
import com.google.common.hash.Hashing;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.mixin.FloodgateAccess;
import java.nio.charset.StandardCharsets;
import org.geysermc.floodgate.api.FloodgateApi;
import org.geysermc.floodgate.core.skin.SkinDataImpl;

/** Signed textures for a Java Profile; no Floodgate player or PLAY lifecycle is involved. */
public final class FloodgateSkin {
  private FloodgateSkin() {}

  public static PropertyMap properties(Xuid xuid) {
    long started = System.nanoTime();
    try {
      var response =
          ((FloodgateAccess) FloodgateApi.getInstance())
              .httpClient()
              .get("https://api.geysermc.org/v2/skin/" + xuid);
      var properties =
          response == null
              ? PropertyMap.EMPTY
              : read(response.getHttpCode(), response.getResponse());
      boolean notFound =
          response != null
              && response.getHttpCode() == 200
              && response.getResponse() != null
              && response.getResponse().size() == 0;
      var level = diagnosticLevel(properties, notFound);
      if (LOGGER.isEnabledForLevel(level))
        LOGGER
            .atLevel(level)
            .log(
                "Bedrock skin query: xuid={}, elapsedMs={}, {}",
                xuid,
                (System.nanoTime() - started) / 1_000_000,
                diagnostic(
                    response == null ? -1 : response.getHttpCode(),
                    response == null ? null : response.getResponse(),
                    properties));
      return properties;
    } catch (RuntimeException error) {
      Throwable cause = error;
      for (int i = 0; i < 4 && cause.getCause() != null; i++) cause = cause.getCause();
      // Upstream exceptions can contain response bodies or URLs. Log class names only.
      LOGGER.warn(
          "Bedrock skin query failed: xuid={}, elapsedMs={}, exception={}, cause={}, fallback=true",
          xuid,
          (System.nanoTime() - started) / 1_000_000,
          error.getClass().getName(),
          cause.getClass().getName());
      return PropertyMap.EMPTY;
    }
  }

  static org.slf4j.event.Level diagnosticLevel(PropertyMap properties, boolean notFound) {
    return properties.isEmpty() && !notFound
        ? org.slf4j.event.Level.WARN
        : org.slf4j.event.Level.DEBUG;
  }

  static String diagnostic(int status, JsonObject json, PropertyMap properties) {
    return "status="
        + status
        + ", bodyPresent="
        + (json != null)
        + ", valuePresent="
        + (json != null && json.has("value"))
        + ", signaturePresent="
        + (json != null && json.has("signature"))
        + ", textures="
        + properties.get("textures").size()
        + ", fallback="
        + properties.isEmpty()
        + ", outcome="
        + outcome(status, json, properties)
        + ", sourceUpdatedAt="
        + sourceUpdatedAt(json)
        + ", textureDigest="
        + (properties.isEmpty()
            ? "none"
            : Hashing.sha256()
                .hashString(
                    properties.get("textures").iterator().next().value(), StandardCharsets.UTF_8));
  }

  private static String outcome(int status, JsonObject json, PropertyMap properties) {
    if (!properties.isEmpty()) return "applied";
    if (status != 200) return "http_error";
    if (json == null) return "no_body";
    return json.size() == 0 ? "not_found" : "invalid_texture_fields";
  }

  private static String sourceUpdatedAt(JsonObject json) {
    if (json != null
        && json.get("last_update") instanceof JsonPrimitive value
        && value.isNumber()
        && value.getAsString().matches("[0-9]{1,19}")) {
      try {
        return Long.toString(Long.parseLong(value.getAsString()));
      } catch (NumberFormatException ignored) {
      }
    }
    return "unknown";
  }

  static PropertyMap read(int status, JsonObject json) {
    if (status != 200 || json == null) {
      return PropertyMap.EMPTY;
    }
    try {
      for (String key : new String[] {"value", "signature"}) {
        if (!(json.get(key) instanceof JsonPrimitive field) || !field.isString()) {
          return PropertyMap.EMPTY;
        }
        var text = field.getAsString();
        if (text.isBlank() || text.indexOf('\0') >= 0) {
          return PropertyMap.EMPTY;
        }
      }

      var data = SkinDataImpl.from(json);
      var textures = new Property("textures", data.value(), data.signature());
      return new PropertyMap(ImmutableMultimap.of("textures", textures));
    } catch (RuntimeException malformed) {
      return PropertyMap.EMPTY;
    }
  }
}
