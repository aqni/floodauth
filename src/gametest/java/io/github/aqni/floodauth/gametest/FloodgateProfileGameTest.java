package io.github.aqni.floodauth.gametest;

import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.profile.ProfileResolution;
import io.github.aqni.floodauth.profile.XuidProfileResolver;
import java.util.UUID;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.players.ProfileResolver;

public final class FloodgateProfileGameTest {
  @GameTest
  public void cachesBaseProfileForMalformedSkin(GameTestHelper context) {
    var services = context.getLevel().getServer().services();
    // GameTestServer supplies a mock resolver. Dedicated servers use the cached implementation.
    var resolver =
        (XuidProfileResolver)
            new ProfileResolver.Cached(services.sessionService(), services.nameToIdCache());
    var xuid = new Xuid(51);
    var expected =
        new ProfileResolution.Resolved(
            new GameProfile(new UUID(0, xuid.value()), ".Long_Gamer_Tag1"));
    try (var links = new LinkApiFixture();
        var skins = new SkinApiFixture()) {
      skins.response(xuid.value(), 200, "not-json", false);
      var previousLinkUrl = System.setProperty("floodauth.test.linkUrl", links.url());
      var previousSkinUrl = System.setProperty("floodauth.test.skinUrl", skins.url());
      try {
        for (int i = 0; i < 2; i++) {
          var profile = resolver.floodauth$fetchByNameAndXuid("Long Gamer Tag12", xuid);
          context.assertTrue(
              expected.equals(profile),
              Component.literal("Expected the named base profile without textures"));
        }
        context.assertTrue(
            skins.requests(xuid.value()) == 1,
            Component.literal("Expected one skin request across both lookups"));
      } finally {
        restoreProperty("floodauth.test.skinUrl", previousSkinUrl);
        restoreProperty("floodauth.test.linkUrl", previousLinkUrl);
      }
    }
    context.succeed();
  }

  private static void restoreProperty(String name, String previous) {
    if (previous == null) System.clearProperty(name);
    else System.setProperty(name, previous);
  }
}
