package io.github.aqni.floodauth.auth;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class XboxAuthorizationTest {
  private static final String CLIENT_ID = "12345678-1234-4234-8234-123456789abc";
  private final AtomicLong clock = new AtomicLong();
  private WireMockServer mock;
  private XboxAuthorization client;
  private volatile XboxAuthorization.DeviceGrant grant;
  private final ExecutorService executor = Executors.newCachedThreadPool();

  @BeforeEach
  void setUp() {
    // Keep HTTP rejection tests independent of Jetty/JDK cleartext HTTP/2 upgrade behavior.
    mock =
        new WireMockServer(
            WireMockConfiguration.options()
                .bindAddress("127.0.0.1")
                .dynamicPort()
                .http2PlainDisabled(true));
    mock.start();
    client =
        new XboxAuthorization(CLIENT_ID, this::localEndpoint, clock::get, Duration.ofSeconds(2));

    mock.stubFor(
        post("/devicecode")
            .willReturn(
                okJson(
                    """
                    {"device_code":"secret-device-code","user_code":"ABCD1234",
                     "verification_uri":"https://microsoft.com/devicelogin","expires_in":600,"interval":5}
                    """)));
    tokenError("authorization_pending");
    mock.stubFor(
        post("/user")
            .willReturn(
                okJson(
                    "{\"NotAfter\":\"2099-01-01T00:00:00Z\",\"DisplayClaims\":{\"xui\":[{\"uhs\":\"999\"}]},\"Token\":\"user-token\"}")));
    mock.stubFor(
        post("/xsts")
            .willReturn(
                okJson(
                    """
                    {"NotAfter":"2099-01-01T00:00:00Z","Token":"xsts-token","DisplayClaims":{"xui":[{"uhs":"999","xid":"42"}]}}
                    """)));
    mock.stubFor(
        get("/profile")
            .withHeader("Authorization", equalTo("XBL3.0 x=999;xsts-token"))
            .withHeader("x-xbl-contract-version", equalTo("3"))
            .willReturn(
                okJson(
                    """
                    {"profileUsers":[{"id":"42","settings":[{"id":"Gamertag","value":"MockXbox"}]}]}
                    """)));
  }

  @AfterEach
  void tearDown() throws Exception {
    executor.shutdownNow();
    assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "Authorization worker did not stop");
    mock.stop();
  }

  @Test
  void waitingReturnsANewSnapshotWithoutChangingThePreviousCooldown() throws Exception {
    begin();
    var previous = grant;
    tokenError("slow_down");
    advance(5);
    var waiting = assertInstanceOf(XboxAuthorization.Waiting.class, client.check(previous));
    assertEquals(XboxAuthorization.Pending.WAITING, waiting.reason());
    assertNotSame(previous, waiting.next());
    assertEquals(previous.prompt(), waiting.next().prompt());
    assertEquals(previous.remaining(), waiting.next().remaining());
    assertFalse(waiting.next().toString().contains("secret-device-code"));
    advance(5);
    var cooldown = assertInstanceOf(XboxAuthorization.Waiting.class, client.check(waiting.next()));
    assertEquals(XboxAuthorization.Pending.COOLDOWN, cooldown.reason());
    mock.verify(1, postRequestedFor(urlEqualTo("/token")));
    var oldSnapshot = assertInstanceOf(XboxAuthorization.Waiting.class, client.check(previous));
    assertEquals(XboxAuthorization.Pending.WAITING, oldSnapshot.reason());
    mock.verify(2, postRequestedFor(urlEqualTo("/token")));
  }

  @Test
  void rejectsNonPositiveRequestTimeouts() {
    java.util.function.UnaryOperator<URI> endpoints = this::localEndpoint;
    assertThrows(
        IllegalArgumentException.class,
        () -> new XboxAuthorization(CLIENT_ID, endpoints, clock::get, Duration.ZERO));
    assertThrows(
        IllegalArgumentException.class,
        () -> new XboxAuthorization(CLIENT_ID, endpoints, clock::get, Duration.ofSeconds(-1)));
    mock.verify(0, postRequestedFor(urlEqualTo("/devicecode")));
  }

  @Test
  void interruptedOperationsNeverStartOrReturnCooldown() throws Exception {
    begin();
    try {
      Thread.currentThread().interrupt();
      assertThrows(InterruptedException.class, client::begin);
      Thread.currentThread().interrupt();
      assertThrows(InterruptedException.class, () -> client.check(grant));
    } finally {
      Thread.interrupted();
    }
    mock.verify(1, postRequestedFor(urlEqualTo("/devicecode")));
    mock.verify(0, postRequestedFor(urlEqualTo("/token")));
  }

  @Test
  void requestsOnlyXboxSignInAndNeverPollsUntilAsked() throws Exception {
    var challenge = begin();
    assertEquals("ABCD1234", challenge.userCode());
    assertEquals(URI.create("https://microsoft.com/devicelogin"), challenge.verificationUri());
    assertEquals(Duration.ofSeconds(600), grant.remaining());
    assertNull(challenge.verificationUri().getRawQuery());
    assertFalse(challenge.toString().contains("secret-device-code"));
    var request = mock.findAll(postRequestedFor(urlEqualTo("/devicecode"))).getFirst();
    assertEquals(
        Map.of("client_id", CLIENT_ID, "scope", "XboxLive.signin"),
        form(request.getBodyAsString()));
    clock.addAndGet(Duration.ofSeconds(30).toNanos());
    mock.verify(0, postRequestedFor(urlEqualTo("/token")));
    assertWaiting(XboxAuthorization.Pending.WAITING);
    assertEquals(
        Map.of(
            "client_id",
            CLIENT_ID,
            "device_code",
            "secret-device-code",
            "grant_type",
            "urn:ietf:params:oauth:grant-type:device_code"),
        form(mock.findAll(postRequestedFor(urlEqualTo("/token"))).getFirst().getBodyAsString()));
    assertWaiting(XboxAuthorization.Pending.COOLDOWN);
    mock.verify(1, postRequestedFor(urlEqualTo("/token")));
  }

  @Test
  void respectsInitialCooldownAndSlowDownWithoutSleeping() throws Exception {
    begin();
    assertWaiting(XboxAuthorization.Pending.COOLDOWN);
    mock.verify(0, postRequestedFor(urlEqualTo("/token")));
    tokenError("slow_down");
    advance(5);
    assertWaiting(XboxAuthorization.Pending.WAITING);
    advance(9);
    assertWaiting(XboxAuthorization.Pending.COOLDOWN);
    mock.verify(1, postRequestedFor(urlEqualTo("/token")));
    advance(1);
    tokenError("authorization_pending");
    assertWaiting(XboxAuthorization.Pending.WAITING);
    advance(9);
    assertWaiting(XboxAuthorization.Pending.COOLDOWN);
  }

  @Test
  void cancellingAnInFlightRequestInterruptsTheWorkerAndPreventsTheNextStage() throws Exception {
    authorize("XboxLive.signin");
    cancelWhileRequestIsPending("/xsts");
    mock.verify(0, getRequestedFor(urlEqualTo("/profile")));
  }

  @Test
  void checksOnceAndUsesAuthenticatedSelfProfileNotUserHash() throws Exception {
    begin();
    authorize("XboxLive.signin");
    advance(5);
    var result = assertInstanceOf(XboxAuthorization.Issued.class, check());
    assertEquals(new XboxAuthorization.Issued(new Xuid(42), "MockXbox"), result);
    mock.verify(1, postRequestedFor(urlEqualTo("/token")));
    mock.verify(
        1,
        postRequestedFor(urlEqualTo("/user"))
            .withRequestBody(
                matchingJsonPath("$.Properties.RpsTicket", equalTo("d=access-token"))));
    mock.verify(
        1,
        postRequestedFor(urlEqualTo("/xsts"))
            .withRequestBody(matchingJsonPath("$.RelyingParty", equalTo("http://xboxlive.com")))
            .withRequestBody(matchingJsonPath("$.Properties.SandboxId", equalTo("RETAIL"))));
    mock.verify(1, getRequestedFor(urlEqualTo("/profile")));
  }

  @Test
  void rejectsUnexpectedGrantedPermissionsBeforeCallingXbox() throws Exception {
    begin();
    authorize("XboxLive.signin offline_access");
    advance(5);
    assertFailure("Unexpected Microsoft token permissions");
    mock.verify(0, postRequestedFor(urlEqualTo("/user")));
  }

  @Test
  void oauthDiagnosticsKeepOnlyAllowlistedErrorsAndBoundedNumericCodes() {
    var response =
        com.google.gson.JsonParser.parseString(
                """
                {"error":"invalid_grant", "error_codes":[65001,70000],
                 "error_description":"secret-provider-text", "access_token":"access-token",
                 "device_code":"secret-device-code", "correlation_id":"private-id"}
                """)
            .getAsJsonObject();
    assertEquals(
        "error=invalid_grant, error_codes=[65001, 70000]",
        XboxAuthorization.oauthDiagnostic(response));
    response.addProperty("error", "secret-device-code\r\nforged log line");
    response.add(
        "error_codes",
        com.google.gson.JsonParser.parseString(
            "[\"secret\",null,{},[],1.5,-1,2147483648,70000,65001]"));
    assertEquals(
        "error=unrecognized, error_codes=[70000]", XboxAuthorization.oauthDiagnostic(response));
    response.addProperty("error_codes", "secret-provider-text");
    assertEquals("error=unrecognized, error_codes=[]", XboxAuthorization.oauthDiagnostic(response));
    assertEquals(
        "error=unrecognized, error_codes=[]",
        XboxAuthorization.oauthDiagnostic(new com.google.gson.JsonObject()));
  }

  @Test
  void tokenRejectionLogsSafeDiagnosticsAndFreshAuthorizationCanSucceed() throws Exception {
    try (var logs = new OAuthLogs()) {
      begin();
      mock.stubFor(
          post("/token")
              .willReturn(
                  aResponse()
                      .withStatus(400)
                      .withBody(
                          """
                          {"error":"invalid_grant","error_codes":[65001],
                           "error_description":"secret-provider-text","access_token":"secret-access-token",
                           "device_code":"secret-device-code","correlation_id":"secret-correlation-id"}
                          """)));
      advance(5);
      var failure = assertThrows(XboxAuthorization.Failure.class, this::check);
      assertEquals("Microsoft authorization failed", failure.getMessage());
      assertNull(failure.getCause());
      assertEquals(
          List.of(
              "Authentication HTTP failure: stage=token, status=400, jsonValid=true, error=invalid_grant, error_codes=[65001]"),
          logs.messages);
      mock.verify(0, postRequestedFor(urlEqualTo("/user")));
      mock.verify(0, postRequestedFor(urlEqualTo("/xsts")));
      mock.verify(0, getRequestedFor(urlEqualTo("/profile")));

      mock.stubFor(post("/devicecode").willReturn(okJson(challenge("fresh-device-secret"))));
      begin();
      authorize("XboxLive.signin");
      advance(5);
      assertEquals(new XboxAuthorization.Issued(new Xuid(42), "MockXbox"), check());
      mock.verify(2, postRequestedFor(urlEqualTo("/devicecode")));
      mock.verify(
          1,
          postRequestedFor(urlEqualTo("/token"))
              .withRequestBody(containing("device_code=fresh-device-secret")));
      assertEquals(1, logs.messages.size(), "Successful authorization must not add failure logs");
    }
  }

  @Test
  void pendingSlowDownAndCooldownAreNotLoggedAsFailures() throws Exception {
    try (var logs = new OAuthLogs()) {
      begin();
      assertWaiting(XboxAuthorization.Pending.COOLDOWN);
      advance(5);
      assertWaiting(XboxAuthorization.Pending.WAITING);
      tokenError("slow_down");
      advance(5);
      assertWaiting(XboxAuthorization.Pending.WAITING);
      assertTrue(logs.messages.isEmpty(), "Expected OAuth polling responses must not warn");
      mock.verify(2, postRequestedFor(urlEqualTo("/token")));
    }
  }

  @Test
  void deviceCodeRejectionLogsSafeDiagnosticsWithoutStartingTokenRequests() {
    try (var logs = new OAuthLogs()) {
      mock.stubFor(
          post("/devicecode")
              .willReturn(
                  aResponse()
                      .withStatus(400)
                      .withBody(
                          """
                          {"error":"unauthorized_client","error_codes":[700016],
                           "error_description":"secret-provider-text","client_secret":"secret-client-value"}
                          """)));
      var failure = assertThrows(XboxAuthorization.Failure.class, client::begin);
      assertEquals("Authentication service rejected the request", failure.getMessage());
      assertEquals(
          List.of(
              "Authentication HTTP failure: stage=devicecode, status=400, jsonValid=true, error=unauthorized_client, error_codes=[700016]"),
          logs.messages);
      mock.verify(0, postRequestedFor(urlEqualTo("/token")));
    }
  }

  @Test
  void xboxUserRejectionExposesOnlyItsStageAndNumericCode() throws Exception {
    assertRejectedXboxStage("/user", "xbox-user");
  }

  @Test
  void xstsRejectionExposesOnlyItsStageAndNumericCode() throws Exception {
    assertRejectedXboxStage("/xsts", "xsts");
  }

  @Test
  void profileRejectionExposesOnlyItsStageAndNumericCode() throws Exception {
    assertRejectedXboxStage("/profile", "profile");
  }

  private void assertRejectedXboxStage(String path, String stage) throws Exception {
    try (var logs = new OAuthLogs()) {
      begin();
      authorize("XboxLive.signin");
      int status = 401;
      mock.stubFor(
          any(urlEqualTo(path))
              .willReturn(
                  aResponse()
                      .withStatus(status)
                      .withHeader("Content-Type", "application/json")
                      .withBody(
                          """
                          {"XErr":2148916238,"Message":"secret-provider-text",
                           "Redirect":"https://example.invalid/secret","Token":"secret-token"}
                          """)));
      advance(5);
      var failure = assertThrows(XboxAuthorization.Failure.class, this::check);
      assertEquals(
          "Authentication service rejected the request",
          failure.getMessage(),
          logs.messages.toString());
      assertEquals(
          List.of(
              "Authentication HTTP failure: stage="
                  + stage
                  + ", status="
                  + status
                  + ", jsonValid=true, xerr=2148916238"),
          logs.messages);
      assertEquals(List.of(org.apache.logging.log4j.Level.WARN), logs.levels);
      mock.verify(1, postRequestedFor(urlEqualTo("/token")));
      if (!path.equals("/profile")) mock.verify(0, getRequestedFor(urlEqualTo("/profile")));
    }
  }

  @Test
  void emptyRateLimitResponseIsVisibleWithoutChangingRetryBehavior() throws Exception {
    try (var logs = new OAuthLogs()) {
      begin();
      mock.stubFor(
          post("/token").willReturn(aResponse().withStatus(429).withHeader("Retry-After", "30")));
      advance(5);
      assertWaiting(XboxAuthorization.Pending.RETRY);
      assertEquals(
          List.of(
              "Authentication HTTP failure: stage=token, status=429, jsonValid=false, error=unrecognized, error_codes=[]"),
          logs.messages);
      assertWaiting(XboxAuthorization.Pending.COOLDOWN);
      assertEquals(1, logs.messages.size());
    }
  }

  @Test
  void malformedSuccessfulHttpResponseLogsStageWithoutParserContents() {
    try (var logs = new OAuthLogs()) {
      mock.stubFor(post("/devicecode").willReturn(ok("secret-device-code <html>")));
      var error = assertThrows(XboxAuthorization.Failure.class, client::begin);
      assertEquals("Invalid authentication response", error.getMessage());
      assertNull(error.getCause());
      assertEquals(
          List.of(
              "Authentication HTTP failure: stage=devicecode, status=200, jsonValid=false, error=unrecognized, error_codes=[]"),
          logs.messages);
    }
  }

  @Test
  void transportTimeoutLogsOnlyStageAndExceptionClass() {
    try (var logs = new OAuthLogs()) {
      mock.stubFor(
          post("/devicecode")
              .willReturn(okJson(challenge("secret-device-code")).withFixedDelay(2500)));
      var error = assertThrows(XboxAuthorization.Failure.class, client::begin);
      assertEquals("Authentication service unavailable", error.getMessage());
      assertNull(error.getCause());
      assertEquals(
          List.of(
              "Authentication HTTP failure: stage=devicecode, outcome=transport_error, exception=java.net.http.HttpTimeoutException"),
          logs.messages);
    }
  }

  @Test
  void xboxDiagnosticRejectsInjectedStringsAndOutOfRangeNumbers() {
    for (String value :
        List.of("\"secret\\nforged\"", "null", "{}", "-1", "1.5", "4294967296", "1e4")) {
      var json =
          com.google.gson.JsonParser.parseString("{\"XErr\":" + value + "}").getAsJsonObject();
      assertEquals("xerr=unrecognized", XboxHttp.xboxDiagnostic(json));
    }
    assertEquals("xerr=unrecognized", XboxHttp.xboxDiagnostic(null));
  }

  @Test
  void expectedUserRefusalIsInformationalAndInterruptionIsSilent() throws Exception {
    try (var logs = new OAuthLogs()) {
      begin();
      tokenError("access_denied");
      advance(5);
      assertFailure("Authorization declined");
      assertEquals(List.of(org.apache.logging.log4j.Level.INFO), logs.levels);
      int messages = logs.messages.size();
      try {
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, client::begin);
      } finally {
        Thread.interrupted();
      }
      assertEquals(messages, logs.messages.size());
    }
  }

  @Test
  void unknownTokenErrorCannotInjectLogText() throws Exception {
    try (var logs = new OAuthLogs()) {
      begin();
      var json = new com.google.gson.JsonObject();
      json.addProperty("error", "secret-device-code\r\nforged line");
      json.addProperty("error_description", "secret-access-token");
      mock.stubFor(post("/token").willReturn(jsonResponse(json.toString(), 400)));
      advance(5);
      assertFailure("Microsoft authorization failed");
      assertEquals(
          List.of(
              "Authentication HTTP failure: stage=token, status=400, jsonValid=true, error=unrecognized, error_codes=[]"),
          logs.messages);
      assertEquals(List.of(org.apache.logging.log4j.Level.WARN), logs.levels);
    }
  }

  @Test
  void structurallyInvalidProfileHasVisibleStageWithoutLeakingPayload() throws Exception {
    try (var logs = new OAuthLogs()) {
      begin();
      authorize("XboxLive.signin");
      mock.stubFor(get("/profile").willReturn(okJson("{\"private-data\":\"secret-token\"}")));
      advance(5);
      assertFailure("Invalid authentication response");
      assertEquals(
          List.of(
              "Authentication response rejected: stage=profile, reason=Invalid authentication response"),
          logs.messages);
      assertEquals(List.of(org.apache.logging.log4j.Level.WARN), logs.levels);
    }
  }

  @Test
  void rejectsDeniedExpiredAndInvalidCodesWithoutLeakingProviderText() throws Exception {
    var messages =
        Map.of(
            "authorization_declined", "Authorization declined",
            "access_denied", "Authorization declined",
            "expired_token", "Device code expired",
            "bad_verification_code", "Microsoft authorization failed");
    for (var error : messages.entrySet()) {
      begin();
      tokenError(error.getKey());
      advance(5);
      var failure = assertThrows(XboxAuthorization.Failure.class, this::check);
      assertEquals(error.getValue(), failure.getMessage());
      assertFalse(failure.toString().contains("secret-provider-text"));
    }
    mock.verify(0, postRequestedFor(urlEqualTo("/user")));
  }

  @Test
  void expiredDeviceCodesNeverStartAnotherRequest() throws Exception {
    begin();
    advance(600);
    assertEquals(Duration.ZERO, grant.remaining());
    assertFailure("Device code expired");
    mock.verify(0, postRequestedFor(urlEqualTo("/token")));

    mock.verify(1, postRequestedFor(urlEqualTo("/devicecode")));
  }

  @Test
  void expiredProfileResponseCannotReturnIssued() throws Exception {
    beforeResponse("/profile", () -> advance(595));
    begin();
    authorize("XboxLive.signin");
    advance(5);
    assertFailure("Device code expired");
    assertEquals(Duration.ZERO, grant.remaining());
  }

  @Test
  void promptExpiryIncludesTimeSpentWaitingForTheDeviceCodeResponse() throws Exception {
    mock.stubFor(
        post("/devicecode")
            .willReturn(
                okJson(
                    """
                    {"device_code":"secret-device-code","user_code":"ABCD1234",
                     "verification_uri":"https://microsoft.com/devicelogin","expires_in":3,"interval":1}
                    """)));
    beforeResponse("/devicecode", () -> advance(2));
    begin();
    assertEquals(Duration.ofSeconds(1), grant.remaining());
    advance(1);
    assertFailure("Device code expired");
    mock.verify(0, postRequestedFor(urlEqualTo("/token")));
  }

  @Test
  void disconnectDuringTokenExchangePreventsXboxRequests() throws Exception {
    authorize("XboxLive.signin");
    cancelWhileRequestIsPending("/token");
    mock.verify(0, postRequestedFor(urlEqualTo("/user")));
  }

  @Test
  void transientErrorsRequireAnotherManualCheckAndBackOff() throws Exception {
    begin();
    mock.stubFor(post("/token").willReturn(aResponse().withStatus(503).withBody("not JSON")));
    advance(5);
    assertWaiting(XboxAuthorization.Pending.RETRY);
    advance(9);
    assertWaiting(XboxAuthorization.Pending.COOLDOWN);
    mock.verify(1, postRequestedFor(urlEqualTo("/token")));
    advance(1);
    authorize("XboxLive.signin");
    assertInstanceOf(XboxAuthorization.Issued.class, check());
  }

  @Test
  void honorsRetryAfterAndDoesNotRetryAnAlreadyRedeemedCode() throws Exception {
    begin();
    mock.stubFor(
        post("/token").willReturn(aResponse().withStatus(429).withHeader("Retry-After", "30")));
    advance(5);
    assertWaiting(XboxAuthorization.Pending.RETRY);
    advance(29);
    assertWaiting(XboxAuthorization.Pending.COOLDOWN);
    advance(1);
    authorize("XboxLive.signin");
    mock.stubFor(post("/xsts").willReturn(aResponse().withStatus(503)));
    assertFailure("Authentication service unavailable");

    mock.verify(2, postRequestedFor(urlEqualTo("/token")));
  }

  @Test
  void userAuthenticationFailureDoesNotRetryARedeemedCode() throws Exception {
    assertAccountFailureDoesNotRetryToken("/user");
    mock.verify(0, postRequestedFor(urlEqualTo("/xsts")));
    mock.verify(0, getRequestedFor(urlEqualTo("/profile")));
  }

  @Test
  void profileFailureDoesNotRetryARedeemedCode() throws Exception {
    assertAccountFailureDoesNotRetryToken("/profile");
  }

  @Test
  void requestTimeoutDoesNotBlockOrStartAutomaticRetries() throws Exception {
    begin();
    mock.stubFor(post("/token").willReturn(okJson(token("XboxLive.signin")).withFixedDelay(5000)));
    var query = new FutureTask<>(this::check);
    var pendingAtToken = new AtomicBoolean();
    beforeResponse("/token", () -> pendingAtToken.set(!query.isDone()));
    advance(5);
    try (var logs = new OAuthLogs()) {
      executor.execute(query);
      assertEquals(
          XboxAuthorization.Pending.RETRY,
          assertInstanceOf(XboxAuthorization.Waiting.class, query.get(5, TimeUnit.SECONDS))
              .reason());
      assertTrue(
          pendingAtToken.get(), "The token request must reach the server while check is pending");
      assertEquals(
          List.of(
              "Authentication HTTP failure: stage=token, outcome=transport_error, exception=java.net.http.HttpTimeoutException"),
          logs.messages);
    }
    assertWaiting(XboxAuthorization.Pending.COOLDOWN);
    advance(10);
    mock.verify(1, postRequestedFor(urlEqualTo("/token")));
    mock.verify(0, postRequestedFor(urlEqualTo("/user")));
  }

  @Test
  void concurrentSessionsKeepTheirOwnDeviceCodesAndIdentities() throws Exception {
    mock.stubFor(post("/devicecode").willReturn(okJson(challenge("code-A"))));
    begin();
    mock.stubFor(post("/devicecode").willReturn(okJson(challenge("code-B"))));
    var second = client.begin();

    for (String suffix : new String[] {"A", "B"}) {
      var xuid = new Xuid(suffix.equals("A") ? 42 : 43);
      mock.stubFor(
          post("/token")
              .withRequestBody(containing("device_code=code-" + suffix))
              .willReturn(
                  okJson(token("XboxLive.signin").replace("access-token", "access-" + suffix))));
      mock.stubFor(
          post("/user")
              .withRequestBody(
                  matchingJsonPath("$.Properties.RpsTicket", equalTo("d=access-" + suffix)))
              .willReturn(
                  okJson(
                      "{\"NotAfter\":\"2099-01-01T00:00:00Z\",\"DisplayClaims\":{\"xui\":[{\"uhs\":\"999\"}]},\"Token\":\"user-"
                          + suffix
                          + "\"}")));
      mock.stubFor(
          post("/xsts")
              .withRequestBody(
                  matchingJsonPath("$.Properties.UserTokens[0]", equalTo("user-" + suffix)))
              .willReturn(
                  okJson(
                      "{\"NotAfter\":\"2099-01-01T00:00:00Z\",\"Token\":\"xsts-"
                          + suffix
                          + "\",\"DisplayClaims\":{\"xui\":[{\"uhs\":\"hash-"
                          + suffix
                          + "\",\"xid\":\""
                          + xuid
                          + "\"}]}}")));
      mock.stubFor(
          get("/profile")
              .withHeader("Authorization", equalTo("XBL3.0 x=hash-" + suffix + ";xsts-" + suffix))
              .willReturn(
                  okJson(
                      "{\"profileUsers\":[{\"id\":\""
                          + xuid
                          + "\",\"settings\":[{\"id\":\"Gamertag\",\"value\":\"Player"
                          + suffix
                          + "\"}]}]}")));
    }
    advance(5);
    var firstResult = executor.submit(this::check);
    var secondResult = executor.submit(() -> client.check(second));
    assertEquals(
        new XboxAuthorization.Issued(new Xuid(42), "PlayerA"),
        firstResult.get(5, TimeUnit.SECONDS));
    assertEquals(
        new XboxAuthorization.Issued(new Xuid(43), "PlayerB"),
        secondResult.get(5, TimeUnit.SECONDS));
    mock.verify(2, postRequestedFor(urlEqualTo("/token")));
  }

  @Test
  void rejectsMismatchedXuidAndMissingGamertag() throws Exception {
    begin();
    authorize("XboxLive.signin");
    mock.stubFor(
        get("/profile")
            .willReturn(
                okJson(
                    """
                    {"profileUsers":[{"id":"43","settings":[{"id":"Gamertag","value":"OtherUser"}]}]}
                    """)));
    advance(5);
    assertFailure("Xbox identity mismatch");

    begin();
    mock.stubFor(
        get("/profile").willReturn(okJson("{\"profileUsers\":[{\"id\":\"42\",\"settings\":[]}]}")));
    advance(5);
    assertFailure("Xbox Gamertag is missing");
  }

  @Test
  void acceptsZeroAndXuidsAboveTheSignedLongRange() throws Exception {
    for (var xuid : new Xuid[] {new Xuid(0), new Xuid(-1)}) {
      begin();
      authorize("XboxLive.signin");
      mock.stubFor(
          post("/xsts")
              .willReturn(
                  okJson(
                      """
                      {"NotAfter":"2099-01-01T00:00:00Z","Token":"xsts-token","DisplayClaims":{"xui":[{"uhs":"999","xid":"%s"}]}}
                      """
                          .formatted(xuid))));
      mock.stubFor(
          get("/profile")
              .willReturn(
                  okJson(
                      """
                      {"profileUsers":[{"id":"%s","settings":[{"id":"Gamertag","value":"MockXbox"}]}]}
                      """
                          .formatted(xuid))));
      advance(5);
      assertEquals(new XboxAuthorization.Issued(xuid, "MockXbox"), check());
    }
  }

  @Test
  void rejectsInvalidAndOverflowingXuidsFromEitherXboxResponse() throws Exception {
    for (String value : new String[] {"-1", " 42", "4.2", "18446744073709551616"}) {
      for (boolean claim : new boolean[] {false, true}) {
        begin();
        authorize("XboxLive.signin");
        mock.stubFor(
            post("/xsts")
                .willReturn(
                    okJson(
                        """
                        {"NotAfter":"2099-01-01T00:00:00Z","Token":"xsts-token","DisplayClaims":{"xui":[{"uhs":"999","xid":"%s"}]}}
                        """
                            .formatted(claim ? value : "42"))));
        mock.stubFor(
            get("/profile")
                .willReturn(
                    okJson(
                        """
                        {"profileUsers":[{"id":"%s","settings":[{"id":"Gamertag","value":"MockXbox"}]}]}
                        """
                            .formatted(claim ? "42" : value))));
        advance(5);
        assertFailure("Invalid authentication response");
      }
    }
  }

  @Test
  void malformedDeviceResponsesNeverExposeProviderValues() {
    var valid = challenge("secret-device-code");
    for (String response :
        new String[] {
          valid.replace("600", "\"secret-provider-text\""),
          valid.replace(
              "https://microsoft.com/devicelogin", "https://secret-provider-text/invalid uri"),
          valid.replace("\"interval\":5", "\"interval\":\"secret-provider-text\"")
        }) {
      mock.stubFor(post("/devicecode").willReturn(okJson(response)));
      var failure = assertThrows(XboxAuthorization.Failure.class, client::begin);
      assertEquals("Invalid authentication response", failure.getMessage());
      assertNull(failure.getCause());
    }
    mock.verify(0, postRequestedFor(urlEqualTo("/token")));
  }

  @Test
  void malformedResponsesAndXboxDenialCannotProduceAnIdentity() throws Exception {
    begin();
    mock.stubFor(post("/token").willReturn(okJson("secret-invalid-json")));
    advance(5);
    assertFailure("Invalid authentication response");

    begin();
    authorize("XboxLive.signin");
    mock.stubFor(
        post("/xsts").willReturn(aResponse().withStatus(401).withBody("{\"XErr\":2148916238}")));
    advance(5);
    assertFailure("Authentication service rejected the request");
    mock.verify(0, getRequestedFor(urlEqualTo("/profile")));
  }

  private XboxAuthorization.Prompt begin() throws InterruptedException {
    grant = client.begin();
    return grant.prompt();
  }

  private XboxAuthorization.CheckResult check() throws InterruptedException {
    var result = client.check(grant);
    if (result instanceof XboxAuthorization.Waiting waiting) grant = waiting.next();
    return result;
  }

  private void assertWaiting(XboxAuthorization.Pending expected) throws InterruptedException {
    assertEquals(expected, assertInstanceOf(XboxAuthorization.Waiting.class, check()).reason());
  }

  private void beforeResponse(String path, Runnable action) {
    mock.addMockServiceRequestListener((request, response) -> {
      if (request.getUrl().equals(path)) action.run();
    });
  }

  private void cancelWhileRequestIsPending(String path) throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    beforeResponse(
        path,
        () -> {
          started.countDown();
          try {
            if (!release.await(5, TimeUnit.SECONDS))
              throw new AssertionError("Response was not released: " + path);
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
          }
        });
    begin();
    advance(5);
    var request = executor.submit(this::check);
    try {
      assertTrue(started.await(5, TimeUnit.SECONDS), "Request never reached " + path);
      assertTrue(request.cancel(true));
      assertThrows(CancellationException.class, request::get);
      executor.shutdown();
      assertTrue(
          executor.awaitTermination(5, TimeUnit.SECONDS), "HTTP worker ignored interruption");
    } finally {
      release.countDown();
    }
  }

  private void advance(int seconds) {
    clock.addAndGet(Duration.ofSeconds(seconds).toNanos());
  }

  private URI localEndpoint(URI service) {
    var path =
        switch (service.toString()) {
          case "https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode" ->
              "/devicecode";
          case "https://login.microsoftonline.com/consumers/oauth2/v2.0/token" -> "/token";
          case "https://user.auth.xboxlive.com/user/authenticate" -> "/user";
          case "https://xsts.auth.xboxlive.com/xsts/authorize" -> "/xsts";
          case "https://profile.xboxlive.com/users/me/profile/settings?settings=Gamertag" ->
              "/profile";
          default -> throw new AssertionError("Unexpected authentication endpoint");
        };
    return URI.create(mock.baseUrl() + path);
  }

  private void authorize(String scope) {
    mock.stubFor(post("/token").willReturn(okJson(token(scope))));
  }

  private static String token(String scope) {
    return "{\"token_type\":\"Bearer\",\"access_token\":\"access-token\",\"scope\":\""
        + scope
        + "\"}";
  }

  private static String challenge(String secret) {
    return "{\"device_code\":\""
        + secret
        + "\",\"user_code\":\"ABCD1234\","
        + "\"verification_uri\":\"https://microsoft.com/devicelogin\",\"expires_in\":600,\"interval\":5}";
  }

  private void tokenError(String error) {
    mock.stubFor(
        post("/token")
            .willReturn(
                aResponse()
                    .withStatus(400)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        "{\"error\":\""
                            + error
                            + "\",\"error_description\":\"secret-provider-text\"}")));
  }

  private void assertAccountFailureDoesNotRetryToken(String path) throws Exception {
    begin();
    advance(5);
    authorize("XboxLive.signin");
    mock.stubFor(any(urlEqualTo(path)).willReturn(aResponse().withStatus(503)));
    assertFailure("Authentication service unavailable");
    mock.verify(1, postRequestedFor(urlEqualTo("/token")));
  }

  private void assertFailure(String message) {
    var error = assertThrows(XboxAuthorization.Failure.class, this::check);
    assertEquals(message, error.getMessage());
  }

  private static Map<String, String> form(String body) {
    return Arrays.stream(body.split("&"))
        .map(pair -> pair.split("=", 2))
        .collect(
            Collectors.toMap(
                parts -> URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                parts -> URLDecoder.decode(parts[1], StandardCharsets.UTF_8)));
  }

  /** Capture the actual production logger, rather than only testing its field formatter. */
  private static final class OAuthLogs extends AbstractAppender implements AutoCloseable {
    final List<String> messages = new CopyOnWriteArrayList<>();
    final List<org.apache.logging.log4j.Level> levels = new CopyOnWriteArrayList<>();
    private final Logger logger = (Logger) LogManager.getLogger("floodauth");

    OAuthLogs() {
      super(
          "oauth-diagnostic-test",
          null,
          null,
          true,
          org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY);
      start();
      logger.addAppender(this);
    }

    @Override
    public void append(LogEvent event) {
      messages.add(event.getMessage().getFormattedMessage());
      levels.add(event.getLevel());
    }

    @Override
    public void close() {
      logger.removeAppender(this);
      stop();
    }
  }
}
