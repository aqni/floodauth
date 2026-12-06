package io.github.aqni.floodauth.profile;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.mojang.authlib.properties.Property;
import java.util.List;
import org.junit.jupiter.api.Test;

class FloodgateSkinTest {
  @Test
  void normalSkinResultsAreDebugAndUnexpectedFallbacksAreWarnings() {
    var skin = new JsonObject();
    skin.addProperty("value", "texture");
    skin.addProperty("signature", "signature");
    assertEquals(
        org.slf4j.event.Level.DEBUG,
        FloodgateSkin.diagnosticLevel(FloodgateSkin.read(200, skin), false));
    assertEquals(
        org.slf4j.event.Level.DEBUG,
        FloodgateSkin.diagnosticLevel(com.mojang.authlib.properties.PropertyMap.EMPTY, true));
    assertEquals(
        org.slf4j.event.Level.WARN,
        FloodgateSkin.diagnosticLevel(com.mojang.authlib.properties.PropertyMap.EMPTY, false));
  }

  @Test
  void diagnosticExcludesUpstreamFieldsAndTextureContents() {
    var json = new JsonObject();
    json.addProperty("value", "secret-texture");
    json.addProperty("signature", "secret-signature");
    json.addProperty("error_description", "secret-provider-text\r\nforged log line");
    String applied = FloodgateSkin.diagnostic(200, json, FloodgateSkin.read(200, json));
    assertTrue(applied.contains("textures=1, fallback=false, outcome=applied"));
    assertFalse(applied.contains("secret"));
    assertFalse(applied.contains("forged"));
    assertFalse(applied.contains("\n"));
    assertTrue(
        FloodgateSkin.diagnostic(503, json, FloodgateSkin.read(503, json))
            .contains("textures=0, fallback=true, outcome=http_error"));
    assertTrue(
        FloodgateSkin.diagnostic(-1, null, FloodgateSkin.read(-1, null))
            .contains("bodyPresent=false"));
  }

  @Test
  void diagnosticDistinguishesMissingSkinsFromMalformedResponsesAndTracksSourceChanges() {
    var empty = new JsonObject();
    assertTrue(
        FloodgateSkin.diagnostic(200, empty, FloodgateSkin.read(200, empty))
            .contains("outcome=not_found"));
    assertTrue(
        FloodgateSkin.diagnostic(200, null, FloodgateSkin.read(200, null))
            .contains("outcome=no_body"));
    var skin = new JsonObject();
    skin.addProperty("value", "first-texture");
    assertTrue(
        FloodgateSkin.diagnostic(200, skin, FloodgateSkin.read(200, skin))
            .contains("outcome=invalid_texture_fields"));
    skin.addProperty("signature", "private-signature");
    skin.addProperty("last_update", 1796493629213L);
    var first = FloodgateSkin.diagnostic(200, skin, FloodgateSkin.read(200, skin));
    assertTrue(first.contains("sourceUpdatedAt=1796493629213"));
    assertTrue(first.matches(".*textureDigest=[0-9a-f]{64}"));
    skin.addProperty("value", "second-texture");
    var second = FloodgateSkin.diagnostic(200, skin, FloodgateSkin.read(200, skin));
    assertNotEquals(
        first, second, "Changed textures must be distinguishable without logging contents");
    for (String invalid : List.of("secret\r\nforged", "9223372036854775808")) {
      skin.add(
          "last_update",
          com.google.gson.JsonParser.parseString(
              invalid.startsWith("9") ? invalid : "\"secret\\r\\nforged\""));
      var diagnostic = FloodgateSkin.diagnostic(200, skin, FloodgateSkin.read(200, skin));
      assertTrue(diagnostic.contains("sourceUpdatedAt=unknown"));
      assertFalse(diagnostic.contains("secret"));
    }
  }

  @Test
  void readsSignedTexturesOnlyFromSuccessfulResponses() {
    var skin = new JsonObject();
    skin.addProperty("value", "encoded");
    skin.addProperty("signature", "signed");
    var textures = FloodgateSkin.read(200, skin).get("textures");
    assertEquals(List.of(new Property("textures", "encoded", "signed")), List.copyOf(textures));
    assertTrue(FloodgateSkin.read(503, skin).isEmpty());
    assertTrue(FloodgateSkin.read(200, null).isEmpty());
  }

  @Test
  void bothTextureFieldsMustBeNonblankStringsWithoutNul() {
    for (String field : List.of("value", "signature")) {
      var skin = new JsonObject();
      skin.addProperty("value", "encoded");
      skin.addProperty("signature", "signed");
      skin.remove(field);
      assertTrue(FloodgateSkin.read(200, skin).isEmpty(), field);
      skin.addProperty(field, 12);
      assertTrue(FloodgateSkin.read(200, skin).isEmpty(), field);
      for (String invalid : List.of(" ", "bad\0data")) {
        skin.addProperty(field, invalid);
        assertTrue(FloodgateSkin.read(200, skin).isEmpty(), field);
      }
    }
  }
}
