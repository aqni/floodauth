package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.gametest.LoginClient.click;
import static io.github.aqni.floodauth.gametest.LoginClient.connect;
import static io.github.aqni.floodauth.gametest.LoginClient.verifySignInDialog;
import static io.github.aqni.floodauth.gametest.LoginClient.waitForRejection;
import static io.github.aqni.floodauth.gametest.LoginObservations.FINAL;
import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import com.mojang.authlib.GameProfile;
import com.mojang.blaze3d.platform.InputConstants;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.gui.screens.dialog.DialogScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.core.UUIDUtil;
import org.slf4j.LoggerFactory;

record AuthorizationScenarios(
    ClientGameTestContext context, TestServer server, OAuthFixture oauth, LinkApiFixture links) {

  GameProfile openDialog() {
    connect(context, null);
    verifySignInDialog(context);
    oauth.verifyBlockListRequest();
    check(LoginObservations.profiles.size() == 1, "Expected first LoginFinished");
    GameProfile temporary = LoginObservations.profiles.getFirst();
    context.runOnClient(c ->
        check(
            temporary.equals(UUIDUtil.createOfflineProfile(c.getUser().getName())),
            "Authentication Profile must use the vanilla offline username and UUID"));
    check(!temporary.id().equals(FINAL.id()), "First connection used final identity");
    check(server.state().operations().isEmpty(), "Authentication entered player preparation");
    check(server.state().players().isEmpty(), "Authentication connection became a player");
    return temporary;
  }

  void verifyPendingConnections(GameProfile temporary) {
    // Identical offline UUIDs must not merge sessions or invoke vanilla duplicate eviction in
    // C1.
    try (var first = new LoginProbe(temporary.name());
        var second = new LoginProbe(temporary.name())) {
      context.waitFor(
          c -> {
            first.tick();
            second.tick();
            return first.profile != null && second.profile != null;
          },
          1200);
      check(
          first.profile.equals(temporary) && second.profile.equals(temporary),
          "Same-name authentication connections did not reuse the vanilla offline Profile");
      check(
          !first.compressed && !second.compressed,
          "C1 unexpectedly entered normal compression negotiation");
      server.waitFor(context, s -> s.activeSessions() == 3);
      check(
          server.state().operations().isEmpty()
              && first.isAcceptingMessages()
              && second.isAcceptingMessages(),
          "Same-name authentication entered player preparation or evicted a connection");
    }
    try (var early = new LoginProbe("EarlyFinishProbe")) {
      early.awaitProfile(context);
      early.configure();
      early.await(context, () -> early.cancelAction != null);
      early.finishConfigurationEarly();
      early.awaitRejection(context);
      check(
          server.state().operations().isEmpty(),
          "Early Configuration ACK bypassed authorization task");
    }
    for (boolean withPayload : new boolean[] {false, true}) {
      try (var invalid = new LoginProbe(withPayload ? "BadPayload" : "BadAction")) {
        invalid.awaitProfile(context);
        invalid.configure();
        invalid.await(context, () -> invalid.cancelAction != null);
        invalid.invalidAuthorizationAction(withPayload);
        invalid.awaitRejection(context);
        String expected =
            withPayload ? "Unexpected authentication action" : "Unknown authentication action";
        String reason = invalid.rejection.getString();
        check(reason.contains(expected), "Expected '" + expected + "', received '" + reason + "'");
        check(
            invalid.transfer == null && server.state().operations().isEmpty(),
            "Malformed authorization action reached authentication or admission");
      }
    }
  }

  byte[] authorizeAndEnterWorld(GameProfile temporary) {
    int requestsBeforeLogin = links.requests.get();
    var prompt = context.computeOnClient(c -> c.gui.screen());
    int before = oauth.tokenRequests();
    context.waitFor(c -> oauth.tokenRequests() > before, 200);
    context.runOnClient(
        c -> check(c.gui.screen() == prompt, "Polling replaced the device-code dialog"));
    check(links.requests.get() == requestsBeforeLogin, "Pending OAuth queried Floodgate");
    check(
        server.state().operations().isEmpty() && LoginObservations.packets.isEmpty(),
        "Pending OAuth issued a handoff or prepared a player");
    oauth.authorize();
    context.waitFor(
        c -> c.level != null && c.player != null && c.player.getUUID().equals(FINAL.id()), 1200);
    check(
        LoginObservations.profiles.equals(List.of(temporary, FINAL)),
        "LoginFinished profiles must be temporary then final");
    check(
        LoginObservations.packets.equals(List.of("cookie", "transfer")),
        "StoreCookie must precede exactly one self Transfer");
    server.waitFor(context, state -> state.activeSessions() == 0);
    check(
        links.requests.get() == requestsBeforeLogin + 1,
        "Floodgate must resolve identity once after C2 verification");
    check(
        LoginObservations.ticket != null
            && LoginObservations.ticket.length > 64
            && LoginObservations.ticket.length < 5120,
        "Expected a bounded self-contained signed credential");
    check(
        server.state().operations().stream().noneMatch(o -> o.uuid().equals(temporary.id())),
        "Temporary identity reached player preparation");
    for (String operation :
        List.of(
            "verification",
            "query",
            "admission",
            "eviction",
            "data",
            "configuration-event",
            "configuration")) {
      check(
          server
              .state()
              .operations()
              .contains(new LoginObservations.Operation(operation, FINAL.id())),
          "Missing final operation: " + operation);
    }
    context.runOnClient(c -> {
      check(c.player.getUUID().equals(FINAL.id()), "Client entity UUID mismatch");
      check(c.player.getGameProfile().equals(FINAL), "Client GameProfile mismatch");
    });
    server.waitFor(
        context, s -> s.players().size() == 1 && FINAL.name().equals(s.players().get(FINAL.id())));
    byte[] credential = LoginObservations.ticket.clone();
    var signedIdentity = server.inspectTicket(credential);
    check(
        signedIdentity.get("xuid").getAsString().equals("42")
            && signedIdentity.get("gamertag").getAsString().equals("MockXbox"),
        "C1 did not sign the authenticated XUID and Gamertag");
    return credential;
  }

  private void awaitDialogDisconnect(String reason) {
    context.waitFor(c -> LoginObservations.disconnectReason != null, 200);
    check(
        ("FloodAuth: " + reason).equals(LoginObservations.disconnectReason),
        "Unexpected Configuration disconnect: " + LoginObservations.disconnectReason);
    context.runOnClient(c -> {
      if (c.gui.screen() instanceof DialogScreen<?> dialog)
        dialog.keyPressed(new KeyEvent(InputConstants.KEY_ESCAPE, 0, 0));
    });
    waitForRejection(context, reason);
  }

  void verifyDenialAndCancellation() {
    int operations = server.state().operations().size();
    int packetsBeforeErrors = LoginObservations.packets.size();
    connect(context, null);
    context.waitForScreen(DialogScreen.class);
    context.runOnClient(
        c -> c.gui.screen().keyPressed(new KeyEvent(InputConstants.KEY_ESCAPE, 0, 0)));
    awaitDialogDisconnect("Authentication cancelled");

    oauth.tokenUnavailable();
    int beforeUnavailable = oauth.tokenRequests();
    connect(context, null);
    context.waitForScreen(DialogScreen.class);
    context.waitFor(c -> oauth.tokenRequests() > beforeUnavailable, 200);
    context.runOnClient(c -> check(click(c.gui.screen(), "Cancel"), "Missing cancellation button"));
    awaitDialogDisconnect("Authentication cancelled");

    oauth.tokenError("authorization_declined");
    connect(context, null);
    context.waitForScreen(DialogScreen.class);
    awaitDialogDisconnect("Authorization declined");
    check(
        server.state().operations().size() == operations,
        "Declined authorization prepared a player");
    check(server.state().players().isEmpty(), "Rejected connection joined");

    // HTTP remains pending while the server handles cancellation on its normal thread.
    oauth.authorize(1500);
    int tokenRequestsBeforeCancel = oauth.tokenRequests();
    int profileRequestsBeforeCancel = oauth.profileRequests();
    int linksBeforeOAuthCancel = links.requests.get();
    connect(context, null);
    context.waitForScreen(DialogScreen.class);
    context.waitFor(c -> oauth.tokenRequests() > tokenRequestsBeforeCancel, 200);
    context.runOnClient(
        c -> check(click(c.gui.screen(), "Cancel"), "Missing HTTP cancellation button"));
    awaitDialogDisconnect("Authentication cancelled");

    int tokenRequestsBeforeDisconnect = oauth.tokenRequests();
    try (var dropped = new LoginProbe("DroppedLogin")) {
      dropped.awaitProfile(context);
      dropped.configure();
      dropped.await(context, () -> oauth.tokenRequests() > tokenRequestsBeforeDisconnect);
    } // Drop the connection during HTTP without sending the dialog's Cancel action.
    server.waitFor(context, state -> state.activeSessions() == 0);
    long afterDelayedReply = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1800);
    context.waitFor(c -> System.nanoTime() - afterDelayedReply >= 0, 200);
    check(
        oauth.profileRequests() == profileRequestsBeforeCancel
            && links.requests.get() == linksBeforeOAuthCancel
            && LoginObservations.packets.size() == packetsBeforeErrors,
        "Cancelled or disconnected OAuth continued the identity chain or issued a handoff");
    oauth.authorize();
    LoggerFactory.getLogger("floodauth-test")
        .info("Device Code verified automatic polling and HTTP cancellation");
  }

  void verifyDeviceCodeExpiry() {
    int packetsBeforeErrors = LoginObservations.packets.size();
    int checksBeforeExpiry = oauth.tokenRequests();
    oauth.deviceCodeLifetime(3, 5);
    try {
      connect(context, null);
      context.waitForScreen(DialogScreen.class);
      server.waitFor(context, LoginObservations.ServerState::authenticationConfiguration);
      long promptShown = System.nanoTime();
      check(server.state().activeSessions() == 1, "Idle authorization did not hold its slot");
      // The grant expires before the first poll is due.
      awaitDialogDisconnect("Device code expired");
      server.waitFor(context, state -> state.activeSessions() == 0);
      check(
          System.nanoTime() - promptShown < TimeUnit.SECONDS.toNanos(6),
          "Idle authorization did not follow the three-second provider lifetime");
      check(oauth.tokenRequests() == checksBeforeExpiry, "Idle expiry polled Microsoft");
    } finally {
      oauth.deviceCodeLifetime(600);
    }
    check(
        LoginObservations.packets.size() == packetsBeforeErrors,
        "Expired Configuration issued a handoff");

    oauth.deviceCodeLifetime(5);
    oauth.authorize(1500);
    try (var delayed = new LoginProbe("DelayedIssued")) {
      delayed.awaitProfile(context);
      delayed.configure();
      delayed.await(context, () -> delayed.cancelAction != null);
      server.delayResultDelivery(5);
      delayed.await(context, () -> delayed.transfer != null || delayed.rejection != null);
      check(
          delayed.transfer != null, "Issued identity was rechecked after successful authorization");
      var ticket = server.inspectTicket(delayed.issuedTicket);
      check(
          ticket.get("xuid").getAsString().equals("42")
              && ticket.get("gamertag").getAsString().equals("MockXbox"),
          "Issued identity was not signed into the login ticket");
    } finally {
      oauth.deviceCodeLifetime(600);
      oauth.authorize();
    }
  }

  void verifyTransferAddress() {
    // Physical TCP connects to 25566. The handshake advertises another public entry port.
    int beforeAddressProbe = server.state().operations().size();
    int beforeC1Links = links.requests.get();
    int beforeAddressPoll = oauth.tokenRequests();
    try (var address = LoginProbe.advertisedAddress("LOCALHOST", 41234)) {
      address.awaitProfile(context);
      address.configure();
      address.await(context, () -> address.transfer != null);
      check(
          oauth.tokenRequests() == beforeAddressPoll + 1,
          "Expected exactly one automatic token request for the successful grant");
      check(
          links.requests.get() == beforeC1Links,
          "C1 resolved identity before issuing its XUID ticket");
      check(
          address.transfer.host().equals("LOCALHOST") && address.transfer.port() == 41234,
          "Transfer replaced the advertised handshake host or port with server settings");
      server.waitFor(context, state -> state.activeSessions() == 0);
      check(
          address.isAcceptingMessages(),
          "C1 must release its slot after signing without waiting for transport teardown");
      check(
          server.state().operations().size() == beforeAddressProbe,
          "Authentication address probe entered ordinary player preparation");
    }
    server.waitFor(context, state -> state.activeSessions() == 0);
  }
}
