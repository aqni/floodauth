package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.gametest.LinkApiFixture.LINKED;
import static io.github.aqni.floodauth.gametest.LoginClient.click;
import static io.github.aqni.floodauth.gametest.LoginClient.completeAuthorization;
import static io.github.aqni.floodauth.gametest.LoginClient.connect;
import static io.github.aqni.floodauth.gametest.LoginClient.disconnect;
import static io.github.aqni.floodauth.gametest.LoginClient.handoff;
import static io.github.aqni.floodauth.gametest.LoginClient.waitForRejection;
import static io.github.aqni.floodauth.gametest.LoginObservations.FINAL;
import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import java.util.Map;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.dialog.DialogScreen;
import net.minecraft.client.multiplayer.TransferState;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.players.PlayerList;
import org.slf4j.LoggerFactory;

record HandoffScenarios(
    ClientGameTestContext context, TestServer server, OAuthFixture oauth, LinkApiFixture links) {

  void replacePlayerAndReuseTicket(byte[] credential) {
    int deviceRequests = oauth.deviceCodeRequests();
    int identityRequests = links.requests.get();
    long previousEvictions =
        server.state().operations().stream().filter(o -> o.name().equals("evicted")).count();
    // C1 is gone; the same credential independently authenticates another connection.
    try (var replacement = new LoginProbe(credential)) {
      replacement.awaitProfile(context);
      check(replacement.profile.equals(FINAL), "Replacement final Profile mismatch");
      check(replacement.compressed, "C2 bypassed normal compression negotiation");
      context.waitForScreen(DisconnectedScreen.class);
      server.waitFor(context, s -> s.players().isEmpty());
      check(
          server.state().operations().stream().filter(o -> o.name().equals("evicted")).count()
                  == previousEvictions + 1
              && server
                  .state()
                  .operations()
                  .contains(new LoginObservations.Operation("evicted", FINAL.id())),
          "Online player was not evicted by vanilla duplicate login handling");
    }
    disconnect(context);
    server.waitFor(context, s -> s.players().isEmpty());
    int profiles = LoginObservations.profiles.size();
    // Native TransferState can reuse the credential until its original expiration.
    connect(context, new TransferState(handoff(credential), Map.of(), false));
    context.waitFor(
        c -> c.level != null && c.player != null && c.player.getUUID().equals(FINAL.id()), 1200);
    check(
        LoginObservations.profiles.size() == profiles + 1
            && LoginObservations.profiles.getLast().equals(FINAL),
        "Credential reuse lost the verified identity");
    check(
        oauth.deviceCodeRequests() == deviceRequests
            && links.requests.get() == identityRequests
            && server.state().activeSessions() == 0,
        "Independent C2 must reuse the cached identity without invoking C1 authentication");
    disconnect(context);
    server.waitFor(context, s -> s.players().isEmpty());
  }

  void rejectMissingTicket() {
    int operations = server.state().operations().size();
    int lookupsBeforeRejection = oauth.javaLookups();
    int deviceCodesBeforeRejection = oauth.deviceCodeRequests();
    int profiles = LoginObservations.profiles.size();
    connect(
        context,
        new TransferState(Map.of(LoginObservations.METHOD, new byte[] {1}), Map.of(), false));
    waitForRejection(context, "Missing login ticket");
    check(LoginObservations.profiles.size() == profiles, "Missing Cookie reached LoginFinished");
    check(
        server.state().operations().size() == operations,
        "Missing Cookie entered player preparation");
    check(
        oauth.javaLookups() == lookupsBeforeRejection
            && oauth.deviceCodeRequests() == deviceCodesBeforeRejection,
        "Rejected handoff fell back to account discovery or Xbox");
  }

  RegistryAccess enterWithLinkedAccount() {
    // Resolve the linked account inside the real authentication connection, not by seeding a
    // ticket.
    links.linked();
    server.invalidateXuidCache();
    int beforeLinked = LoginObservations.profiles.size();
    int requestsBeforeLinked = links.requests.get();
    connect(context, null);
    context.waitForScreen(DialogScreen.class);
    completeAuthorization(context);
    context.waitFor(
        c -> c.level != null && c.player != null && c.player.getUUID().equals(LINKED.id()), 1200);
    check(
        LoginObservations.profiles.size() == beforeLinked + 2
            && LoginObservations.profiles.getLast().equals(LINKED),
        "Authentication did not transfer the Floodgate linked identity");
    check(
        links.requests.get() == requestsBeforeLinked + 1, "Transfer repeated the identity lookup");
    RegistryAccess registries =
        context.computeOnClient(c -> {
          check(c.player.getGameProfile().equals(LINKED), "Linked client Profile mismatch");
          return c.level.registryAccess();
        });
    server.waitFor(context, s -> LINKED.name().equals(s.players().get(LINKED.id())));
    disconnect(context);
    server.waitFor(context, s -> s.players().isEmpty());
    return registries;
  }

  void refreshLinkOnRedemption() {
    // Invalidating the cache refreshes linking without another OAuth flow.
    byte[] reusable = server.ticket();
    links.body = "{}";
    server.invalidateXuidCache();
    try (var unlinked = new LoginProbe(reusable)) {
      unlinked.awaitProfile(context);
      check(unlinked.profile.equals(FINAL), "C2 did not resolve the current unlinked profile");
    }
    links.linked();
    server.invalidateXuidCache();
    try (var relinked = new LoginProbe(reusable)) {
      relinked.awaitProfile(context);
      check(
          relinked.profile.equals(LINKED), "Reused XUID ticket retained a stale identity snapshot");
    }
  }

  void discardLateIdentity() {
    // Neither disconnect nor the C2 deadline may admit a late resolved profile.
    for (boolean expire : new boolean[] {false, true}) {
      server.invalidateXuidCache();
      links.pause();
      int packetsBeforeCancel = LoginObservations.packets.size();
      int profilesBeforeCancel = LoginObservations.profiles.size();
      int operationsBeforeCancel = server.state().operations().size();
      connect(context, new TransferState(handoff(server.ticket()), Map.of(), false));
      context.waitFor(c -> links.requestStarted.getCount() == 0, 200);
      server.waitFor(context, LoginObservations.ServerState::resolving);
      if (expire) {
        server.expireAuthentication();
        context.waitForScreen(DisconnectedScreen.class);
      } else {
        context.runOnClient(c ->
            check(click(c.gui.screen(), "Cancel"), "Missing ConnectScreen cancellation button"));
      }
      var closed =
          server.waitFor(context, state -> state.queryObsolete() && state.activeSessions() == 0);
      if (expire) {
        // The transfer screen can show the generic disconnect after the channel closes.
        check(
            "FloodAuth: Connection timed out".equals(closed.resolutionDisconnectReason()),
            "Unexpected server disconnect reason: " + closed.resolutionDisconnectReason());
      }
      check(!closed.resolutionHandled(), "Identity lookup finished before the fixture released it");
      links.release();
      var handled = server.waitFor(context, LoginObservations.ServerState::resolutionHandled);
      check(
          LoginObservations.packets.size() == packetsBeforeCancel
              && LoginObservations.profiles.size() == profilesBeforeCancel,
          "Late C2 query admitted a profile after " + (expire ? "timeout" : "disconnect"));
      check(
          handled.operations().size() == operationsBeforeCancel,
          "Late C2 result entered vanilla verification after "
              + (expire ? "timeout" : "disconnect"));
    }
  }

  void verifyDuplicateAdmission(RegistryAccess registries) {
    // Snapshot came from the real public PlayerLink API, with a local synthetic linked account.
    byte[] linkedCredential = server.ticket();
    try (var first = new LoginProbe(linkedCredential);
        var second = new LoginProbe(linkedCredential)) {
      context.waitFor(
          c -> {
            first.tick();
            second.tick();
            return first.profile != null && second.profile != null;
          },
          1200);
      check(
          first.profile.equals(LINKED) && second.profile.equals(LINKED),
          "Public API identity was not preserved through ticket redemption");
      first.configure();
      second.configure();
      context.waitFor(
          c -> {
            first.tick();
            second.tick();
            return first.ready && second.ready && first.methodCleared && second.methodCleared;
          },
          1200);
      check(
          server.state().players().isEmpty(),
          "Probe entered the world without Configuration acknowledgement");
      first.enterWorld(registries);
      server.waitFor(context, s -> s.players().containsKey(LINKED.id()));
      second.enterWorld(registries);
      context.waitFor(
          c -> {
            first.tick();
            second.tick();
            return second.rejection != null;
          },
          1200);
      check(
          second
              .rejection
              .getString()
              .equals(PlayerList.DUPLICATE_LOGIN_DISCONNECT_MESSAGE.getString()),
          "Second Configuration failed for a reason other than vanilla duplicate UUID rejection");
      check(first.isAcceptingMessages(), "Vanilla rejected the first admitted connection");
      check(
          server.state().players().size() == 1
              && LINKED.name().equals(server.state().players().get(LINKED.id())),
          "Duplicate UUID entered the world");
      server.waitFor(context, state -> state.activeSessions() == 0);
      LoggerFactory.getLogger("floodauth-test")
          .info(
              "Login regression verified vanilla replacement and duplicate Configuration rejection");
    }
    server.waitFor(context, s -> s.players().isEmpty());
  }
}
