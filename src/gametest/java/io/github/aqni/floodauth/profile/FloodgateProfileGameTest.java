package io.github.aqni.floodauth.profile;

import com.google.common.base.Ticker;
import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.gametest.LinkApiFixture;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Optional;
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
  public void serversCacheBindingsIndependentlyAndRefreshAfterIdleExpiry(GameTestHelper context)
      throws IOException {
    var xuid = new Xuid(54);
    var other = context.getLevel().getServer();
    var directory = Files.createTempDirectory("floodauth-profile-test-");
    try (var storage = LevelStorageSource.createDefault(directory).createAccess("world");
        var server =
            GameTestServer.create(
                Thread.currentThread(),
                storage,
                ServerPacksSource.createPackRepository(storage),
                Optional.empty(),
                false,
                1)) {
      LinkApiFixture.withLocalApis(links -> {
        links.link(xuid.value(), ORIGINAL.profile());
        context.assertValueEqual(
            FloodgateProfiles.of(server).get("CacheProbe", xuid),
            ORIGINAL,
            "initial linked identity");
        context.assertValueEqual(links.requests.get(), 1, "initial link requests");

        links.link(xuid.value(), UPDATED.profile());
        // Both servers share vanilla Services and query the same binding.
        context.assertValueEqual(
            FloodgateProfiles.of(other).get("CacheProbe", xuid),
            UPDATED,
            "other server's initial identity");
        context.assertValueEqual(
            FloodgateProfiles.of(server).get("CacheProbe", xuid),
            ORIGINAL,
            "first server's cached identity");
        context.assertValueEqual(
            FloodgateProfiles.of(other).get("CacheProbe", xuid),
            UPDATED,
            "other server's cached identity");
        context.assertValueEqual(links.requests.get(), 2, "one link lookup per server");
      });
      idleExpiryRefreshesLinkedIdentity(context);
    } finally {
      FileUtils.deleteDirectory(directory.toFile());
    }
    context.succeed();
  }

  private static void idleExpiryRefreshesLinkedIdentity(GameTestHelper context) {
    class Clock extends Ticker {
      long nanos;

      @Override
      public long read() {
        return nanos;
      }
    }
    var clock = new Clock();
    var profiles = new FloodgateProfiles(context.getLevel().getServer(), clock);
    var xuid = new Xuid(55);
    long tenMinutes = Duration.ofMinutes(10).toNanos();
    LinkApiFixture.withLocalApis(links -> {
      links.link(xuid.value(), ORIGINAL.profile());
      context.assertValueEqual(
          profiles.get("ExpiryProbe", xuid), ORIGINAL, "initial linked identity");
      context.assertValueEqual(links.requests.get(), 1, "initial link requests");

      links.link(xuid.value(), UPDATED.profile());
      for (int hit = 0; hit < 2; hit++) {
        clock.nanos += tenMinutes - 1;
        context.assertValueEqual(
            profiles.get("ExpiryProbe", xuid), ORIGINAL, "cached identity before idle expiry");
        context.assertValueEqual(links.requests.get(), 1, "link requests before idle expiry");
      }

      clock.nanos += tenMinutes;
      context.assertValueEqual(
          profiles.get("ExpiryProbe", xuid), UPDATED, "linked identity at idle expiry");
      context.assertValueEqual(
          profiles.get("ExpiryProbe", xuid), UPDATED, "cached refreshed identity");
      context.assertValueEqual(links.requests.get(), 2, "one new link request at idle expiry");
    });
  }
}
