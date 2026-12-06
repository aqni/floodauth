package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.gametest.LoginClient.disconnect;
import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import com.mojang.authlib.GameProfile;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.RegistryAccess;
import org.slf4j.LoggerFactory;

/** Real encrypted TCP and real authentication HTTP requests against local, synthetic services. */
public final class AuthenticationTest implements FabricClientGameTest {
  @Override
  public void runTest(ClientGameTestContext context) {
    check(
        !FabricLoader.getInstance().isModLoaded("floodauth"),
        "Server-only FloodAuth loaded on the test client");
    for (boolean online : new boolean[] {true, false}) runMode(context, online);
  }

  private void runMode(ClientGameTestContext context, boolean online) {
    LoginObservations.reset();
    try (var oauth = new OAuthFixture();
        var links = new LinkApiFixture();
        var server = new TestServer(context, oauth, links, online)) {
      var routing = new LoginRoutingScenarios(context, server, oauth, online);
      var authorization = new AuthorizationScenarios(context, server, oauth, links);
      var handoff = new HandoffScenarios(context, server, oauth, links);
      try {
        if (online) {
          routing.rejectUnverifiedJavaAccounts();
          int sessionChecks = oauth.sessionChecks();
          routing.selectXboxAuthentication();
          routing.verifyLoginValidationAndTimeouts();

          GameProfile temporary = authorization.openDialog();
          authorization.verifyPendingConnections(temporary);
          byte[] credential = authorization.authorizeAndEnterWorld(temporary);
          handoff.replacePlayerAndReuseTicket(credential);
          handoff.rejectMissingTicket();
          authorization.verifyDenialAndCancellation();
          authorization.verifyDeviceCodeExpiry();

          RegistryAccess registries = handoff.enterWithLinkedAccount();
          for (int sample = 0; sample < 64; sample++) handoff.refreshLinkOnRedemption();
          handoff.discardLateIdentity();
          handoff.verifyDuplicateAdmission(registries);
          server.verifyPlayerFiles(temporary.id());
          check(
              oauth.sessionChecks() == sessionChecks,
              "Xbox authentication or C2 invoked Mojang session authentication");
          routing.verifyJavaAccount(links, registries);
          routing.verifyCookieRouting();
          routing.verifyConcurrentAuthentication();
          authorization.verifyTransferAddress();
          FloodgateIdentityTest.verify(context, server, links, oauth);
        } else {
          oauth.authorize();
          RegistryAccess registries = handoff.enterWithLinkedAccount();
          routing.verifyJavaAccount(links, registries);
          routing.verifyConcurrentAuthentication();
          check(
              oauth.javaLookups() == 0 && oauth.sessionChecks() == 0,
              "Offline server performed Java profile discovery or Mojang session authentication");
        }
        LoggerFactory.getLogger("floodauth-test")
            .info("Completed login regression with online-mode={}", online);
      } finally {
        disconnect(context);
      }
    }
  }
}
