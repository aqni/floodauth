package io.github.aqni.floodauth.gametest;

import static io.github.aqni.floodauth.gametest.LoginClient.waitForCheckInterval;
import static io.github.aqni.floodauth.gametest.LoginObservations.FINAL;
import static io.github.aqni.floodauth.gametest.LoginObservations.check;

import com.mojang.authlib.GameProfile;
import java.util.concurrent.TimeUnit;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.UUIDUtil;
import org.slf4j.LoggerFactory;

record LoginRoutingScenarios(
    ClientGameTestContext context, TestServer server, OAuthFixture oauth, boolean online) {

  void rejectUnverifiedJavaAccounts() {
    int lookups = oauth.javaLookups();
    for (boolean transferred : new boolean[] {false, true}) {
      try (var java = LoginProbe.javaAccount(true, transferred, null, null)) {
        java.awaitRejection(context);
        check(java.vanillaChallenge && java.profile == null, "Unproven Java identity was admitted");
        check(
            server.state().activeSessions() == 0 && oauth.deviceCodeRequests() == 0,
            "Failed Mojang authentication fell back to Xbox");
      }
    }
    check(
        oauth.javaLookups() == lookups + 1,
        "Repeated Java discovery did not use the native name cache");
  }

  void selectXboxAuthentication() {
    try (var sameName = new LoginProbe(LoginObservations.JAVA.name());
        var transferred = LoginProbe.xboxTransferred()) {
      context.waitFor(
          c -> {
            sameName.tick();
            transferred.tick();
            return sameName.profile != null && transferred.profile != null;
          },
          1200);
      check(
          sameName.profile.equals(UUIDUtil.createOfflineProfile("JavaProbe")),
          "A Java name with a different claimed UUID must use Xbox authentication");
      check(
          transferred.profile.equals(UUIDUtil.createOfflineProfile("XboxTransfer")),
          "Transfer intent without the method Cookie incorrectly selected C2");
    }
    server.waitFor(context, state -> state.activeSessions() == 0);
    try (var unavailable = new LoginProbe("LookupFailure")) {
      unavailable.awaitProfile(context);
      check(
          unavailable.profile.equals(UUIDUtil.createOfflineProfile("LookupFailure")),
          "Profile discovery did not follow the native lookup result");
    }
    server.waitFor(context, state -> state.activeSessions() == 0);
    try (var cancelled = new LoginProbe("SlowLookup")) {
      cancelled.await(context, oauth::slowLookupStarted);
    }
    long lookupFinished = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1700);
    context.waitFor(c -> System.nanoTime() >= lookupFinished, 200);
    check(
        oauth.deviceCodeRequests() == 0
            && server.state().activeSessions() == 0
            && server.state().operations().isEmpty(),
        "A late discovery result allocated authentication resources after disconnect");
  }

  void verifyLoginValidationAndTimeouts() {
    try (var duplicate = LoginProbe.waitingForMethodCookie("MethodProbe")) {
      duplicate.await(context, () -> duplicate.cookieRequested);
      duplicate.helloAgain();
      duplicate.awaitRejection(context);
      check(
          duplicate.profile == null && duplicate.rejection.getString().contains("Unexpected Hello"),
          "A second Hello bypassed the pending proof selection");
    }
    int logStart = server.log().length();
    try (var invalid = LoginProbe.waitingForMethodCookie("Invalid Name")) {
      invalid.await(
          context,
          () -> server.log().substring(logStart).contains("Invalid characters in username"));
      check(
          invalid.profile == null && !invalid.cookieRequested,
          "Invalid names bypassed the original Hello validation");
    }
    try (var waiting = LoginProbe.waitingForCookie()) {
      waiting.await(context, () -> waiting.cookieRequested);
      check(
          server.state().activeSessions() == 0 && oauth.deviceCodeRequests() == 0,
          "C2 allocated a C1 authentication session");
      waiting.awaitRejection(context);
      check(
          waiting.profile == null && waiting.rejection.getString().contains("Connection timed out"),
          "Login listener did not enforce the Cookie deadline");
    }
    try (var nativeWait = new LoginProbe("NativeTimeout")) {
      nativeWait.awaitProfile(context);
      int timeouts = server.nativeLoginTimeouts();
      server.expireNativeLogin();
      context.waitFor(c -> server.nativeLoginTimeouts() == timeouts + 1, 200);
    }
    server.waitFor(context, state -> state.activeSessions() == 0);
  }

  void verifyJavaAccount(LinkApiFixture links, RegistryAccess registries) {
    int deviceCodesBeforeJava = oauth.deviceCodeRequests();
    int sessionChecks = oauth.sessionChecks();
    links.body = "{}";
    server.invalidateXuidCache();
    oauth.authorize();
    for (boolean transferred : new boolean[] {false, true}) {
      try (var account = LoginProbe.javaAccount(online, transferred, oauth::joinJava, null)) {
        account.awaitProfile(context);
        if (online) {
          check(
              account.profile.equals(LoginObservations.JAVA)
                  && account.vanillaChallenge
                  && !account.cookieRequested,
              "Online server did not verify the declared Java account with Mojang");
          account.configure();
          account.await(context, () -> account.ready);
          account.enterWorld(registries);
          server.waitFor(
              context,
              s ->
                  LoginObservations.JAVA
                      .name()
                      .equals(s.players().get(LoginObservations.JAVA.id())));
        } else {
          GameProfile temporary = UUIDUtil.createOfflineProfile(LoginObservations.JAVA.name());
          check(
              account.profile.equals(temporary)
                  && !account.vanillaChallenge
                  && !account.cookieRequested,
              "Offline server did not route the declared Java account into Xbox authentication");
          account.configure();
          account.await(context, () -> account.checkAction != null);
          waitForCheckInterval(context);
          account.checkAuthorization();
          account.await(context, () -> account.transfer != null);
          server.waitFor(context, state -> state.activeSessions() == 0);
          try (var restored =
              LoginProbe.restore(
                  account.issuedTicket, transferred, "localhost", LoginObservations.JAVA)) {
            restored.awaitProfile(context);
            check(
                restored.profile.equals(FINAL),
                "Xbox authorization adopted the client's claimed Java identity");
            restored.configure();
            restored.await(context, () -> restored.ready && restored.methodCleared);
            restored.enterWorld(registries);
            server.waitFor(context, s -> FINAL.name().equals(s.players().get(FINAL.id())));
          }
          check(
              server.state().operations().stream()
                  .noneMatch(operation -> operation.uuid().equals(temporary.id())),
              "Java account's temporary Xbox identity entered player preparation");
        }
      }
      server.waitFor(context, s -> s.players().isEmpty() && s.activeSessions() == 0);
    }
    check(
        oauth.sessionChecks() == sessionChecks + (online ? 2 : 0)
            && oauth.deviceCodeRequests() == deviceCodesBeforeJava + (online ? 0 : 2)
            && server.state().activeSessions() == 0,
        "Java account did not follow the server's authentication mode");
    LoggerFactory.getLogger("floodauth-test")
        .info(
            "Verified Java account path with online-mode={}: {}",
            online,
            online ? "Mojang session authentication" : "Xbox authorization and Cookie restoration");
  }

  void verifyCookieRouting() {
    int deviceCodesBeforeCookie = oauth.deviceCodeRequests();
    int sessionChecksBeforeCookie = oauth.sessionChecks();
    int lookupsBeforeCookie = oauth.javaLookups();
    for (boolean transferred : new boolean[] {false, true}) {
      try (var restored =
          LoginProbe.restore(
              server.ticket(), transferred, "different.example", LoginObservations.JAVA)) {
        restored.awaitProfile(context);
        check(restored.profile.equals(FINAL), "Cookie restoration depended on host or intent");
      }
    }
    check(
        oauth.javaLookups() == lookupsBeforeCookie
            && oauth.deviceCodeRequests() == deviceCodesBeforeCookie
            && oauth.sessionChecks() == sessionChecksBeforeCookie,
        "C2 performed discovery, Mojang or Xbox authentication");
  }

  void verifyConcurrentAuthentication() {
    var pending = new java.util.ArrayList<LoginProbe>();
    int deviceCodes = oauth.deviceCodeRequests();
    int sessionChecks = oauth.sessionChecks();
    try {
      // The isolated server has max-players=4. More C1 connections may still authenticate.
      for (int i = 0; i < 6; i++) pending.add(new LoginProbe("Concurrent" + i));
      context.waitFor(
          c -> {
            pending.forEach(LoginProbe::tick);
            return pending.stream().allMatch(probe -> probe.profile != null);
          },
          1200);
      try (var java = LoginProbe.javaAccount(online, false, oauth::joinJava, new byte[0]);
          var restored =
              LoginProbe.restore(server.ticket(), false, "localhost", LoginObservations.JAVA)) {
        context.waitFor(
            c -> {
              pending.forEach(LoginProbe::tick);
              java.tick();
              restored.tick();
              return java.profile != null && restored.profile != null;
            },
            1200);
        check(
            (online
                    ? java.profile.equals(LoginObservations.JAVA) && java.vanillaChallenge
                    : java.profile.equals(
                            UUIDUtil.createOfflineProfile(LoginObservations.JAVA.name()))
                        && !java.vanillaChallenge)
                && restored.profile.equals(FINAL),
            "Concurrent C1 connections affected Java authentication or Cookie restoration");
        check(
            oauth.deviceCodeRequests() == deviceCodes
                && oauth.sessionChecks() == sessionChecks + (online ? 1 : 0),
            "Concurrent authentication methods shared work or started Device Code before Configuration");
        var temporaryIds = pending.stream().map(probe -> probe.profile.id()).toList();
        check(
            server.state().operations().stream()
                .noneMatch(operation -> temporaryIds.contains(operation.uuid())),
            "Pending C1 connections entered ordinary admission");
      }
    } finally {
      pending.forEach(LoginProbe::close);
    }
    server.waitFor(context, state -> state.activeSessions() == 0);
  }
}
