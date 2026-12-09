package io.github.aqni.floodauth.auth;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.github.aqni.floodauth.fixture.LocalAuthenticationClient;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class XboxAuthorizationTest {
  private static final String CLIENT_ID = "12345678-1234-4234-8234-123456789abc";
  private WireMockServer mock;
  private XboxAuthorization client;

  @BeforeEach
  void setUp() {
    mock =
        new WireMockServer(
            WireMockConfiguration.options()
                .bindAddress("127.0.0.1")
                .dynamicPort()
                .http2PlainDisabled(true));
    mock.start();
    client =
        new XboxAuthorization(
            CLIENT_ID,
            () -> new LocalAuthenticationClient(this::route),
            System::nanoTime,
            Duration.ofSeconds(2));
    challenge("https://microsoft.com/devicelogin", 600, 1);
    authorized();
    mock.stubFor(
        post("/user")
            .willReturn(
                okJson(
                    """
                    {"NotAfter":"2099-01-01T00:00:00Z","Token":"user-token",
                     "DisplayClaims":{"xui":[{"uhs":"999"}]}}
                    """)));
    mock.stubFor(
        post("/xsts")
            .willReturn(
                okJson(
                    """
                    {"NotAfter":"2099-01-01T00:00:00Z","Token":"xsts-token",
                     "DisplayClaims":{"xui":[{"uhs":"999","xid":"42"}]}}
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
  void tearDown() {
    mock.stop();
  }

  @Test
  void sdkCompletesXboxOnlyLoginAndExposesOnlyThePrompt() throws Exception {
    var shown = new AtomicReference<XboxAuthorization.Prompt>();
    long before = System.nanoTime();
    assertEquals(
        new XboxAuthorization.Issued(new Xuid(42), "MockXbox"), client.authorize(shown::set));
    assertEquals("ABCD1234", shown.get().userCode());
    assertEquals(URI.create("https://microsoft.com/devicelogin"), shown.get().verificationUri());
    assertTrue(shown.get().expiresAtNanos() > before + Duration.ofSeconds(590).toNanos());
    assertFalse(shown.get().toString().contains("secret"));
    assertEquals(
        Map.of("client_id", CLIENT_ID, "scope", "XboxLive.signin", "response_type", "device_code"),
        form(
            mock.findAll(postRequestedFor(urlEqualTo("/devicecode")))
                .getFirst()
                .getBodyAsString()));
    assertEquals(
        Map.of(
            "client_id",
            CLIENT_ID,
            "device_code",
            "secret-device-code",
            "grant_type",
            "device_code"),
        form(mock.findAll(postRequestedFor(urlEqualTo("/token"))).getFirst().getBodyAsString()));
    mock.verify(
        1,
        postRequestedFor(urlEqualTo("/user"))
            .withRequestBody(
                matchingJsonPath("$.Properties.RpsTicket", equalTo("d=access-token"))));
    mock.verify(
        1,
        postRequestedFor(urlEqualTo("/xsts"))
            .withRequestBody(matchingJsonPath("$.RelyingParty", equalTo("http://xboxlive.com"))));
    mock.verify(1, getRequestedFor(urlEqualTo("/profile")));
    assertEquals(5, mock.getAllServeEvents().size());
  }

  @Test
  void sdkPollsPendingAuthorizationAndShowsPromptOnce() throws Exception {
    mock.stubFor(
        post("/token")
            .inScenario("pending")
            .whenScenarioStateIs("Started")
            .willReturn(
                badRequest()
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        "{\"error\":\"authorization_pending\",\"error_description\":\"Waiting for user\"}"))
            .willSetStateTo("authorized"));
    mock.stubFor(
        post("/token")
            .inScenario("pending")
            .whenScenarioStateIs("authorized")
            .willReturn(okJson(token())));
    var prompts = new java.util.concurrent.atomic.AtomicInteger();
    assertEquals(new Xuid(42), client.authorize(prompt -> prompts.incrementAndGet()).xuid());
    assertEquals(1, prompts.get());
    mock.verify(2, postRequestedFor(urlEqualTo("/token")));
  }

  @Test
  void cancellingDuringSdkPollingStopsTheWorker() throws Exception {
    pending();
    var polled = new CountDownLatch(1);
    mock.addMockServiceRequestListener((request, response) -> {
      if (request.getUrl().equals("/token")) polled.countDown();
    });
    var login = new FutureTask<>(() -> client.authorize(prompt -> {}));
    var worker = Thread.startVirtualThread(login);
    try {
      assertTrue(polled.await(5, TimeUnit.SECONDS));
      assertTrue(login.cancel(true));
      assertTrue(worker.join(Duration.ofSeconds(3)));
      mock.verify(0, postRequestedFor(urlEqualTo("/user")));
    } finally {
      worker.interrupt();
      worker.join(Duration.ofSeconds(3));
    }
  }

  @Test
  void cancellingAnInFlightSdkRequestPreventsTheNextStage() throws Exception {
    mock.stubFor(post("/xsts").willReturn(okJson("{}").withFixedDelay(5000)));
    var started = new CountDownLatch(1);
    var interrupted = new AtomicReference<Throwable>();
    var worker =
        Thread.startVirtualThread(() -> {
          try {
            client.authorize(prompt -> started.countDown());
          } catch (Throwable error) {
            interrupted.set(error);
          }
        });
    try {
      assertTrue(started.await(5, TimeUnit.SECONDS));
      long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      while (mock.findAll(postRequestedFor(urlEqualTo("/xsts"))).isEmpty()
          && System.nanoTime() < until) Thread.sleep(10);
      assertFalse(mock.findAll(postRequestedFor(urlEqualTo("/xsts"))).isEmpty());
      worker.interrupt();
      assertTrue(worker.join(Duration.ofSeconds(3)));
      assertInstanceOf(InterruptedException.class, interrupted.get());
      mock.verify(0, getRequestedFor(urlEqualTo("/profile")));
    } finally {
      worker.interrupt();
      worker.join(Duration.ofSeconds(3));
    }
  }

  @Test
  void alreadyInterruptedLoginDoesNotStart() {
    try {
      Thread.currentThread().interrupt();
      assertThrows(InterruptedException.class, () -> client.authorize(prompt -> {}));
      assertTrue(mock.getAllServeEvents().isEmpty());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void rejectsUnsafePromptBeforePolling() {
    challenge("https://example.invalid/secret", 600, 1);
    assertEquals("Invalid Microsoft verification URL", failure().getMessage());
    mock.verify(0, postRequestedFor(urlEqualTo("/token")));
  }

  @Test
  void rejectsInvalidLifetimeBeforePolling() {
    challenge("https://microsoft.com/devicelogin", 0, 1);
    assertEquals("Invalid authorization lifetime", failure().getMessage());
    mock.verify(0, postRequestedFor(urlEqualTo("/token")));
  }

  @Test
  void sdkExpiresPendingAuthorization() {
    challenge("https://microsoft.com/devicelogin", 1, 1);
    pending();
    assertEquals("Device code expired", failure().getMessage());
    mock.verify(0, postRequestedFor(urlEqualTo("/user")));
  }

  @Test
  void mapsDeclinedAuthorizationWithoutExposingProviderText() {
    mock.stubFor(
        post("/token")
            .willReturn(
                badRequest()
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        "{\"error\":\"authorization_declined\",\"error_description\":\"secret-provider-text\"}")));
    var failure = failure();
    assertEquals("Authorization declined", failure.getMessage());
    assertNull(failure.getCause());
    mock.verify(0, postRequestedFor(urlEqualTo("/user")));
  }

  @Test
  void malformedSdkResponseNeverExposesCredentials() {
    mock.stubFor(post("/token").willReturn(okJson("{\"access_token\":\"secret-token\"}")));
    var failure = failure();
    assertEquals("Authentication service unavailable", failure.getMessage());
    assertNull(failure.getCause());
    mock.verify(0, postRequestedFor(urlEqualTo("/user")));
  }

  @Test
  void preservesClaimToSelfProfileIdentityCheck() {
    mock.stubFor(
        get("/profile")
            .willReturn(
                okJson(
                    """
                    {"profileUsers":[{"id":"43","settings":[{"id":"Gamertag","value":"Other"}]}]}
                    """)));
    assertEquals("Xbox identity mismatch", failure().getMessage());
  }

  @Test
  void missingGamertagCannotIssueIdentity() {
    mock.stubFor(
        get("/profile").willReturn(okJson("{\"profileUsers\":[{\"id\":\"42\",\"settings\":[]}]}")));
    assertEquals("Xbox Gamertag is missing", failure().getMessage());
  }

  @Test
  void rejectsNonPositiveTimeout() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new XboxAuthorization(
                CLIENT_ID, XboxAuthorization::newClient, System::nanoTime, Duration.ZERO));
  }

  private XboxAuthorization.Failure failure() {
    return assertThrows(XboxAuthorization.Failure.class, () -> client.authorize(prompt -> {}));
  }

  private void challenge(String uri, int seconds, int interval) {
    mock.stubFor(
        post("/devicecode")
            .willReturn(
                okJson(
                    """
                    {"device_code":"secret-device-code","user_code":"ABCD1234",
                     "verification_uri":"%s","expires_in":%d,"interval":%d}
                    """
                        .formatted(uri, seconds, interval))));
  }

  private void authorized() {
    mock.stubFor(post("/token").willReturn(okJson(token())));
  }

  private void pending() {
    mock.stubFor(
        post("/token")
            .willReturn(
                badRequest()
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        "{\"error\":\"authorization_pending\",\"error_description\":\"Waiting for user\"}")));
  }

  private static String token() {
    return "{\"expires_in\":3600,\"access_token\":\"access-token\"}";
  }

  private URI route(URI service) {
    String path =
        switch (service.toString()) {
          case "https://login.live.com/oauth20_connect.srf" -> "/devicecode";
          case "https://login.live.com/oauth20_token.srf" -> "/token";
          case "https://user.auth.xboxlive.com/user/authenticate" -> "/user";
          case "https://xsts.auth.xboxlive.com/xsts/authorize" -> "/xsts";
          case "https://profile.xboxlive.com/users/me/profile/settings?settings=Gamertag" ->
              "/profile";
          default -> throw new AssertionError("Unexpected endpoint: " + service);
        };
    return URI.create(mock.baseUrl() + path);
  }

  private static Map<String, String> form(String body) {
    return Arrays.stream(body.split("&"))
        .map(pair -> pair.split("=", 2))
        .collect(
            Collectors.toMap(
                parts -> URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                parts -> URLDecoder.decode(parts[1], StandardCharsets.UTF_8)));
  }
}
