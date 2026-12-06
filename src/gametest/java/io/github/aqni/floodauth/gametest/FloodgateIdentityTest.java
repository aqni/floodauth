package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

/**
 * Complete Java Login Profiles, without native Floodgate player registration or skin application.
 */
final class FloodgateIdentityTest {
  static void verify(
      ClientGameTestContext context, TestServer server, LinkApiFixture links, OAuthFixture oauth) {
    links.body = "{}";
    server.invalidateXuidCache();
    verifyTicketAndName(context, server, links, oauth.skins);
    verifyLinkedProfileCache(context, server, links, oauth);
    verifySharedSkinLookup(context, server, oauth);
    verifySkinFailures(context, server, oauth.skins);
    verifyRequiredLink(context, server, links, oauth);
    check(server.floodgatePlayers() == 0, "Java identity lookup registered Floodgate players");
    org.slf4j.LoggerFactory.getLogger("floodauth-test")
        .info(
            "Verified final XUID profile cache, stale linking until invalidation, concurrent loads and changed names");
  }

  private static void verifyTicketAndName(
      ClientGameTestContext context,
      TestServer server,
      LinkApiFixture links,
      SkinApiFixture skins) {
    skins.response(LinkApiFixture.XUID, 200, SkinApiFixture.SKIN, false);
    int initialRequests = links.requests.get();
    try (var invalid = new LoginProbe(new byte[] {1, 2, 3})) {
      invalid.awaitRejection(context);
      check(
          invalid.profile == null && links.requests.get() == initialRequests,
          "Invalid ticket reached identity lookup");
    }
    try (var spaced = new LoginProbe(server.ticket("Long Gamer Tag12"))) {
      spaced.awaitProfile(context);
      check(
          spaced.profile.id().equals(LoginObservations.FINAL.id())
              && spaced.profile.name().equals(".Long_Gamer_Tag1"),
          "Floodgate naming configuration was not applied");
    }
  }

  private static void verifyLinkedProfileCache(
      ClientGameTestContext context, TestServer server, LinkApiFixture links, OAuthFixture oauth) {
    // Vanilla caches empty lookups too: use a distinct identity for the failure case.
    links.linked(LinkApiFixture.FALLBACK);
    oauth.appearanceFailure();
    try (var fallback = new LoginProbe(server.ticket())) {
      fallback.awaitProfile(context);
      check(
          fallback.profile.equals(LinkApiFixture.FALLBACK),
          "Linked profile failure did not retain its base identity");
    }
    links.linked();
    oauth.appearance(LinkApiFixture.LINKED, 0);
    int linkedRequests = links.requests.get();
    try (var cached = new LoginProbe(server.ticket())) {
      cached.awaitProfile(context);
      check(
          cached.profile.equals(LinkApiFixture.FALLBACK) && links.requests.get() == linkedRequests,
          "Cached final identity unexpectedly refreshed the linking state");
    }
    server.invalidateXuidCache();
    int skinRequests = oauth.skins.requests(LinkApiFixture.XUID);
    try (var linked = new LoginProbe(server.ticket())) {
      linked.awaitProfile(context);
      check(
          linked.profile.equals(LinkApiFixture.LINKED),
          "Linked Java properties were not preserved");
      check(
          oauth.skins.requests(LinkApiFixture.XUID) == skinRequests,
          "Linked account queried a Bedrock skin");
    }
    links.body = "{}";
    linkedRequests = links.requests.get();
    try (var cached = new LoginProbe(server.ticket())) {
      cached.awaitProfile(context);
      check(
          cached.profile.equals(LinkApiFixture.LINKED) && links.requests.get() == linkedRequests,
          "Cached linked identity changed before cache invalidation");
    }
    try (var renamed = new LoginProbe(server.ticket("RenamedXbox"))) {
      renamed.awaitProfile(context);
      check(
          renamed.profile.id().equals(LoginObservations.FINAL.id())
              && renamed.profile.name().equals(".RenamedXbox")
              && renamed.profile.properties().equals(LoginObservations.PROPERTIES),
          "Cached Bedrock profile retained a stale name or linked identity");
      check(
          oauth.skins.requests(LinkApiFixture.XUID) == skinRequests + 1,
          "A changed Gamertag did not load its own profile cache entry");
    }
  }

  private static void verifySharedSkinLookup(
      ClientGameTestContext context, TestServer server, OAuthFixture oauth) {
    var bedrockId = new java.util.UUID(0, 50);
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

  private static void verifySkinFailures(
      ClientGameTestContext context, TestServer server, SkinApiFixture skins) {
    long xuid = 51;
    skins.response(xuid, 200, "not-json", false);
    byte[] ticket = server.ticket(xuid);
    for (int attempt = 0; attempt < 2; attempt++) {
      try (var probe = new LoginProbe(ticket)) {
        probe.awaitProfile(context);
        check(probe.profile.properties().isEmpty(), "Malformed skin changed the base profile");
      }
    }
    check(skins.requests(xuid) == 1, "Empty skin properties were not cached");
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

  private static void verifyRequiredLink(
      ClientGameTestContext context, TestServer server, LinkApiFixture links, OAuthFixture oauth) {
    server.requireLink(true);
    try {
      links.body = "{}";
      int logStart = server.log().length();
      try (var unlinked = new LoginProbe(server.ticket())) {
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
      links.linked();
      oauth.appearance(LinkApiFixture.LINKED, 0);
      try (var linked = new LoginProbe(server.ticket())) {
        linked.awaitProfile(context);
        check(
            linked.profile.equals(LinkApiFixture.LINKED),
            "A cached rejection blocked a newly linked player");
      }
    } finally {
      server.requireLink(false);
    }
  }
}
