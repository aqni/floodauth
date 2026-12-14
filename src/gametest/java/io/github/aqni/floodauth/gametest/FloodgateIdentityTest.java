package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import com.mojang.authlib.GameProfile;
import java.util.UUID;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

/**
 * Complete Java Login Profiles, without native Floodgate player registration or skin application.
 */
final class FloodgateIdentityTest {
  static void verify(
      ClientGameTestContext context, TestServer server, LinkApiFixture links, OAuthFixture oauth) {
    verifyInvalidTicket(context, links);
    verifyLinkedProfilesAndRename(context, server, links, oauth);
    verifySharedSkinLookup(context, server, oauth);
    verifyMalformedSkin(context, server, oauth.skins);
    verifySkinTimeout(context, server, oauth.skins);
    check(server.floodgatePlayers() == 0, "Java identity lookup registered Floodgate players");
    org.slf4j.LoggerFactory.getLogger("floodauth-test")
        .info(
            "Verified linked profiles, changed gamertags, concurrent skin loads and skin fallbacks");
  }

  private static void verifyInvalidTicket(ClientGameTestContext context, LinkApiFixture links) {
    int initialRequests = links.requests.get();
    try (var invalid = new LoginProbe(new byte[] {1, 2, 3})) {
      invalid.awaitRejection(context);
      check(
          invalid.profile == null && links.requests.get() == initialRequests,
          "Invalid ticket reached identity lookup");
    }
  }

  private static void verifyLinkedProfilesAndRename(
      ClientGameTestContext context, TestServer server, LinkApiFixture links, OAuthFixture oauth) {
    long fallbackXuid = 51;
    long linkedXuid = 52;
    oauth.skins.response(linkedXuid, 200, SkinApiFixture.SKIN, false);
    // Vanilla caches empty lookups too: use a distinct identity for the failure case.
    links.link(fallbackXuid, LinkApiFixture.FALLBACK);
    oauth.appearanceFailure();
    try (var fallback = new LoginProbe(server.ticket(fallbackXuid))) {
      fallback.awaitProfile(context);
      check(
          fallback.profile.equals(LinkApiFixture.FALLBACK),
          "Linked profile failure did not retain its base identity");
    }
    oauth.appearance(LinkApiFixture.LINKED, 0);
    links.link(linkedXuid, LinkApiFixture.LINKED);
    int skinRequests = oauth.skins.requests(linkedXuid);
    try (var linked = new LoginProbe(server.ticket(linkedXuid))) {
      linked.awaitProfile(context);
      check(
          linked.profile.equals(LinkApiFixture.LINKED),
          "Linked Java properties were not preserved");
      check(
          oauth.skins.requests(linkedXuid) == skinRequests,
          "Linked account queried a Bedrock skin");
    }
    links.unlink(linkedXuid);
    try (var renamed = new LoginProbe(server.ticket(linkedXuid, "RenamedXbox"))) {
      renamed.awaitProfile(context);
      check(
          renamed.profile.id().equals(new UUID(0, linkedXuid))
              && renamed.profile.name().equals(".RenamedXbox")
              && renamed.profile.properties().equals(LoginObservations.PROPERTIES),
          "Cached Bedrock profile retained a stale name or linked identity");
      check(
          oauth.skins.requests(linkedXuid) == skinRequests + 1,
          "A changed Gamertag did not load its own profile cache entry");
    }
  }

  private static void verifySharedSkinLookup(
      ClientGameTestContext context, TestServer server, OAuthFixture oauth) {
    var bedrockId = new UUID(0, 50);
    oauth.appearanceFailure();
    check(server.profile(bedrockId) == null, "Expected a cached vanilla miss for the Bedrock UUID");
    var skin = oauth.skins.response(50, 200, SkinApiFixture.SKIN, true);
    byte[] ticket = server.ticket(50);
    try (var first = new LoginProbe(ticket);
        var second = new LoginProbe(ticket)) {
      context.waitFor(
          c -> {
            first.tick();
            second.tick();
            return skin.started.getCount() == 0;
          },
          1200);
      check(
          first.profile == null && second.profile == null,
          "Profile was delivered before its properties");
      first.close();
      skin.release();
      second.awaitProfile(context);
      check(
          second.profile.properties().equals(LoginObservations.PROPERTIES),
          "Signed textures were lost");
      check(oauth.skins.requests(50) == 1, "Concurrent skin queries were not shared");
    } finally {
      skin.release();
    }
    check(
        server.profile(bedrockId) == null,
        "The XUID cache unexpectedly changed the vanilla UUID cache");
    try (var cached = new LoginProbe(ticket)) {
      cached.awaitProfile(context);
      check(
          cached.profile.properties().equals(LoginObservations.PROPERTIES)
              && oauth.skins.requests(50) == 1,
          "Cached textures changed or repeated HTTP");
    }
  }

  private static void verifyMalformedSkin(
      ClientGameTestContext context, TestServer server, SkinApiFixture skins) {
    long xuid = 53;
    skins.response(xuid, 200, "not-json", false);
    byte[] ticket = server.ticket(xuid, "Long Gamer Tag12");
    var expected = new GameProfile(new UUID(0, xuid), ".Long_Gamer_Tag1");
    for (int i = 0; i < 2; i++) {
      try (var login = new LoginProbe(ticket)) {
        login.awaitProfile(context);
        check(
            login.profile.equals(expected), "Malformed skin lost the normalized Bedrock identity");
      }
    }
    check(skins.requests(xuid) == 1, "Reusing the base profile retried the malformed skin");
  }

  private static void verifySkinTimeout(
      ClientGameTestContext context, TestServer server, SkinApiFixture skins) {
    var timeout = skins.response(57, 200, SkinApiFixture.SKIN, true);
    try (var waiting = new LoginProbe(server.ticket(57))) {
      waiting.awaitProfile(context);
      check(
          waiting.profile.properties().isEmpty(),
          "Skin timeout rejected or changed the base Profile");
    } finally {
      timeout.release();
    }
  }

  static void verifyRequiredLink(
      ClientGameTestContext context, TestServer server, LinkApiFixture links) {
    byte[] ticket = server.ticket();
    int logStart = server.log().length();
    int requests = links.requests.get();
    try (var unlinked = new LoginProbe(ticket)) {
      unlinked.awaitRejection(context);
      String reason = unlinked.rejection.getString();
      check(
          unlinked.profile == null
              && reason.contains("https://link.geysermc.org/")
              && !reason.contains("floodgate.core.not_linked")
              && !reason.contains("IllegalStateException"),
          "Required link did not show Floodgate's translated binding instructions: " + reason);
    }
    String rejectionLog = server.log().substring(logStart);
    check(
        !rejectionLog.contains("Login failed") && !rejectionLog.contains("\tat "),
        "Required link was logged as an exception: " + rejectionLog);
    check(
        server.state().players().isEmpty() && links.requests.get() == requests + 1,
        "Unlinked account bypassed the configured link requirement");
    links.link(LinkApiFixture.XUID, LinkApiFixture.LINKED);
    try {
      LoginClient.connect(
          context,
          new net.minecraft.client.multiplayer.TransferState(
              LoginClient.handoff(ticket), java.util.Map.of(), false));
      context.waitFor(
          c ->
              c.level != null
                  && c.player != null
                  && c.player.getGameProfile().equals(LinkApiFixture.LINKED),
          1200);
      server.waitFor(
          context,
          s -> LinkApiFixture.LINKED.name().equals(s.players().get(LinkApiFixture.LINKED.id())));
      check(
          links.requests.get() == requests + 2,
          "The rejected ticket did not retry the link lookup");
    } finally {
      LoginClient.disconnect(context);
    }
    org.slf4j.LoggerFactory.getLogger("floodauth-test")
        .info("Verified required linking and admission with the original ticket");
  }
}
