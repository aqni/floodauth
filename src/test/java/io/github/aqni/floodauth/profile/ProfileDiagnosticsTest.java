package io.github.aqni.floodauth.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.common.collect.ImmutableMultimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ProfileDiagnosticsTest {
  @Test
  void summaryExcludesNamesValuesSignaturesAndUnrelatedPropertyKeys() {
    var id = UUID.fromString("00000000-0000-0000-0000-000000000042");
    var properties =
        new PropertyMap(
            ImmutableMultimap.of(
                "textures", new Property("textures", "secret-texture", "secret-signature"),
                "textures", new Property("textures", "secret-unsigned"),
                "secret-key", new Property("secret-key", "secret-value")));
    assertEquals(
        "id=" + id + ", properties=3, textures=2, signaturesPresent=1",
        ProfileDiagnostics.summary(new GameProfile(id, "secret-name\r\nforged", properties)));
  }
}
