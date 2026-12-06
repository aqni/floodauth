package io.github.aqni.floodauth.profile;

import com.google.common.base.Ticker;
import com.mojang.authlib.GameProfile;
import io.github.aqni.floodauth.auth.Xuid;
import io.github.aqni.floodauth.gametest.LinkApiFixture;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.GameTestServer;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.apache.commons.io.FileUtils;

public final class FloodgateProfileGameTest {
  public static final ScopedValue<Ticker> CACHE_CLOCK = ScopedValue.newInstance();

  private static final ProfileResolution.Resolved ORIGINAL =
      new ProfileResolution.Resolved(LinkApiFixture.FALLBACK);
  private static final ProfileResolution.Resolved UPDATED =
      new ProfileResolution.Resolved(
          new GameProfile(LinkApiFixture.LINKED.id(), LinkApiFixture.LINKED.name()));

  @GameTest
  public void serversCacheBindingsIndependentlyUntilIdleExpiry(GameTestHelper context)
      throws IOException {
    class Clock extends Ticker {
      long nanos;

      @Override
      public long read() {
        return nanos;
      }
    }
    var clock = new Clock();
    var xuid = new Xuid(54);
    long tenMinutes = Duration.ofMinutes(10).toNanos();
    var other = context.getLevel().getServer();
    var directory = Files.createTempDirectory("floodauth-profile-test-");
    try (var storage = LevelStorageSource.createDefault(directory).createAccess("world");
        var server =
            ScopedValue.where(CACHE_CLOCK, clock)
                .call(() ->
                    GameTestServer.create(
                        Thread.currentThread(),
                        storage,
                        ServerPacksSource.createPackRepository(storage),
                        Optional.empty(),
                        false,
                        1))) {
      LinkApiFixture.withLocalApis(links -> {
        Supplier<ProfileResolution> lookup =
            () -> FloodgateProfiles.of(server).get("CacheProbe", xuid);
        links.link(xuid.value(), ORIGINAL.profile());
        context.assertValueEqual(lookup.get(), ORIGINAL, "initial linked identity");
        context.assertValueEqual(links.requests.get(), 1, "initial link requests");

        links.link(xuid.value(), UPDATED.profile());
        // Both servers share vanilla Services and query the same binding.
        context.assertValueEqual(
            FloodgateProfiles.of(other).get("CacheProbe", xuid),
            UPDATED,
            "other server's initial identity");
        context.assertValueEqual(links.requests.get(), 2, "one link lookup per server");
        for (int hit = 0; hit < 2; hit++) {
          clock.nanos += tenMinutes - 1;
          context.assertValueEqual(lookup.get(), ORIGINAL, "cached identity before idle expiry");
          context.assertValueEqual(links.requests.get(), 2, "link requests before idle expiry");
        }

        clock.nanos += tenMinutes;
        context.assertValueEqual(lookup.get(), UPDATED, "linked identity at idle expiry");
        context.assertValueEqual(lookup.get(), UPDATED, "cached refreshed identity");
        context.assertValueEqual(links.requests.get(), 3, "one new link request at idle expiry");
      });
    } finally {
      FileUtils.deleteDirectory(directory.toFile());
    }
    context.succeed();
  }
}
