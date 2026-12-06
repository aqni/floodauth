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
    for (var mode : TestServer.Mode.values()) runMode(context, mode);
  }

  private void runMode(ClientGameTestContext context, TestServer.Mode mode) {
    boolean online = mode != TestServer.Mode.OFFLINE;
    LoginObservations.reset();
    try (var oauth = new OAuthFixture();
        var links = new LinkApiFixture();
        var server = new TestServer(context, oauth, links, mode)) {
      if (mode == TestServer.Mode.REQUIRE_LINK) {
        FloodgateIdentityTest.verifyRequiredLink(context, server, links);
        return;
      }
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
          handoff.linkBeforeRedemption();
          handoff.discardLateIdentity();
          handoff.verifyDuplicateAdmission(registries);
          server.verifyPlayerFiles(temporary.id());
          check(
              oauth.sessionChecks() == sessionChecks,
              "Xbox authentication or C2 invoked Mojang session authentication");
          routing.verifyJavaAccount(registries);
          routing.verifyCookieRouting();
          routing.verifyConcurrentAuthentication();
          authorization.verifyTransferAddress();
          FloodgateIdentityTest.verify(context, server, links, oauth);
        } else {
          oauth.authorize();
          RegistryAccess registries = handoff.enterWithLinkedAccount();
          routing.verifyJavaAccount(registries);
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
