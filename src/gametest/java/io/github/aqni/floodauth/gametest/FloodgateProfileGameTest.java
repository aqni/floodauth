package io.github.aqni.floodauth.gametest;

import com.google.common.base.Ticker;
import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.profile.FloodgateProfiles;
import io.github.aqni.floodauth.profile.ProfileResolution;
import io.github.aqni.floodauth.profile.XuidProfileResolver;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;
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

  @GameTest
  public void refreshesLinkedIdentityAfterTenMinutesIdle(GameTestHelper context) {
    class Clock extends Ticker {
      long nanos;

      @Override
      public long read() {
        return nanos;
      }
    }
    var clock = new Clock();
    var resolver = context.getLevel().getServer().services().profileResolver();
    var profiles = new FloodgateProfiles(resolver, clock);
    var xuid = new Xuid(54);
    var original = new ProfileResolution.Resolved(LinkApiFixture.FALLBACK);
    var updated =
        new ProfileResolution.Resolved(
            new GameProfile(LinkApiFixture.LINKED.id(), LinkApiFixture.LINKED.name()));
    long tenMinutes = Duration.ofMinutes(10).toNanos();
    try (var links = new LinkApiFixture();
        var skins = new SkinApiFixture()) {
      var previousLinkUrl = System.setProperty("floodauth.test.linkUrl", links.url());
      var previousSkinUrl = System.setProperty("floodauth.test.skinUrl", skins.url());
      try {
        links.link(xuid.value(), original.profile());
        Supplier<ProfileResolution> lookup = () -> profiles.get("ExpiryProbe", xuid);
        context.assertValueEqual(lookup.get(), original, "initial linked identity");
        context.assertValueEqual(links.requests.get(), 1, "initial link requests");

        links.link(xuid.value(), updated.profile());
        for (int hit = 0; hit < 2; hit++) {
          // The second hit is past ten minutes since insertion but within ten minutes of the first
          // hit.
          clock.nanos += tenMinutes - 1;
          context.assertValueEqual(lookup.get(), original, "cached linked identity");
          context.assertValueEqual(links.requests.get(), 1, "link requests before idle expiry");
        }

        clock.nanos += tenMinutes;
        context.assertValueEqual(lookup.get(), updated, "linked identity at idle expiry");
        context.assertValueEqual(links.requests.get(), 2, "link requests at idle expiry");
        context.assertValueEqual(lookup.get(), updated, "cached refreshed identity");
        context.assertValueEqual(links.requests.get(), 2, "link requests after idle expiry");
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
