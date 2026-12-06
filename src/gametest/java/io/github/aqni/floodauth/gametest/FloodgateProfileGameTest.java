package io.github.aqni.floodauth.gametest;

import com.google.common.base.Ticker;
import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.profile.FloodgateProfiles;
import io.github.aqni.floodauth.profile.ProfileResolution;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.GameTestServer;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.apache.commons.io.FileUtils;

public final class FloodgateProfileGameTest {
  private static final ProfileResolution.Resolved ORIGINAL =
      new ProfileResolution.Resolved(LinkApiFixture.FALLBACK);
  private static final ProfileResolution.Resolved UPDATED =
      new ProfileResolution.Resolved(
          new GameProfile(LinkApiFixture.LINKED.id(), LinkApiFixture.LINKED.name()));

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
    var profiles = new FloodgateProfiles(context.getLevel().getServer(), clock);
    var xuid = new Xuid(54);
    long tenMinutes = Duration.ofMinutes(10).toNanos();
    withFixtures(links -> {
      links.link(xuid.value(), ORIGINAL.profile());
      Supplier<ProfileResolution> lookup = () -> profiles.get("ExpiryProbe", xuid);
      context.assertValueEqual(lookup.get(), ORIGINAL, "initial linked identity");
      context.assertValueEqual(links.requests.get(), 1, "initial link requests");

      links.link(xuid.value(), UPDATED.profile());
      for (int hit = 0; hit < 2; hit++) {
        // The second hit is past ten minutes since insertion but within ten minutes of the first
        // hit.
        clock.nanos += tenMinutes - 1;
        context.assertValueEqual(lookup.get(), ORIGINAL, "cached linked identity");
        context.assertValueEqual(links.requests.get(), 1, "link requests before idle expiry");
      }

      clock.nanos += tenMinutes;
      context.assertValueEqual(lookup.get(), UPDATED, "linked identity at idle expiry");
      context.assertValueEqual(links.requests.get(), 2, "link requests at idle expiry");
      context.assertValueEqual(lookup.get(), UPDATED, "cached refreshed identity");
      context.assertValueEqual(links.requests.get(), 2, "link requests after idle expiry");
    });
    context.succeed();
  }

  @GameTest
  public void serversCacheLinkedIdentitiesIndependently(GameTestHelper context) throws IOException {
    var first = context.getLevel().getServer();
    var directory = Files.createTempDirectory("floodauth-profile-test-");
    // Vanilla GameTest servers share their Services. Constructing a second one exercises that
    // boundary without starting another game loop or opening a listening socket.
    try (var storage = LevelStorageSource.createDefault(directory).createAccess("world");
        var second =
            GameTestServer.create(
                Thread.currentThread(),
                storage,
                ServerPacksSource.createPackRepository(storage),
                Optional.empty(),
                false,
                1)) {
      var xuid = new Xuid(55);
      withFixtures(links -> {
        links.link(xuid.value(), ORIGINAL.profile());
        context.assertValueEqual(
            FloodgateProfiles.of(first).get("IsolationProbe", xuid),
            ORIGINAL,
            "first server's initial identity");
        links.link(xuid.value(), UPDATED.profile());
        context.assertValueEqual(
            FloodgateProfiles.of(second).get("IsolationProbe", xuid),
            UPDATED,
            "second server's initial identity");
        context.assertValueEqual(
            FloodgateProfiles.of(first).get("IsolationProbe", xuid),
            ORIGINAL,
            "first server's cached identity");
        context.assertValueEqual(links.requests.get(), 2, "one link lookup per server");
      });
    } finally {
      FileUtils.deleteDirectory(directory.toFile());
    }
    context.succeed();
  }

  private static void withFixtures(Consumer<LinkApiFixture> test) {
    try (var links = new LinkApiFixture();
        var skins = new SkinApiFixture()) {
      var previousLinkUrl = System.setProperty("floodauth.test.linkUrl", links.url());
      var previousSkinUrl = System.setProperty("floodauth.test.skinUrl", skins.url());
      try {
        test.accept(links);
      } finally {
        restoreProperty("floodauth.test.skinUrl", previousSkinUrl);
        restoreProperty("floodauth.test.linkUrl", previousLinkUrl);
      }
    }
  }

  private static void restoreProperty(String name, String previous) {
    if (previous == null) System.clearProperty(name);
    else System.setProperty(name, previous);
  }
}
