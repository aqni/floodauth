package io.github.aqni.floodauth.gametest;

import static com.github.tomakehurst.wiremock.client.WireMock.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

/** Test-only HTTP services. Production endpoints can only be replaced by the gametest Mixin. */
public final class OAuthFixture implements AutoCloseable {
  public static final String CLIENT_ID = "12345678-1234-4234-8234-123456789abc";
  private static volatile String blockListUrl;
  final SkinApiFixture skins = new SkinApiFixture();
  private final java.util.concurrent.atomic.AtomicInteger tokenRequests =
      new java.util.concurrent.atomic.AtomicInteger();
  private final WireMockServer server =
      new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());

  public OAuthFixture() {
    server.addMockServiceRequestListener((request, response) -> {
      if (request.getUrl().equals("/oauth20_token.srf")) tokenRequests.incrementAndGet();
    });
    server.start();
    server.stubFor(get("/blockedservers").willReturn(ok("")));
    blockListUrl = server.baseUrl() + "/blockedservers";
    appearance(LinkApiFixture.LINKED, 0);
    server.stubFor(get(urlPathMatching("/java/.*")).willReturn(aResponse().withStatus(404)));
    server.stubFor(
        get("/java/javaprobe")
            .willReturn(
                okJson(
                    """
                    {"id":"12345678123442348234123456789abc","name":"JavaProbe"}
                    """)));
    server.stubFor(get("/java/lookupfailure").willReturn(aResponse().withStatus(503)));
    server.stubFor(
        get("/java/slowlookup").willReturn(aResponse().withStatus(404).withFixedDelay(1500)));
    server.stubFor(get(urlPathEqualTo("/session/verify")).willReturn(aResponse().withStatus(204)));
    deviceCodeLifetime(600);
    tokenError("authorization_pending");
    server.stubFor(
        post("/user/authenticate")
            .withRequestBody(
                matchingJsonPath("$.Properties.RpsTicket", equalTo("d=test-access-token")))
            .willReturn(
                okJson(
                    "{\"NotAfter\":\"2099-01-01T00:00:00Z\",\"DisplayClaims\":{\"xui\":[{\"uhs\":\"999\"}]},\"Token\":\"test-user-token\"}")));
    server.stubFor(
        post("/xsts/authorize")
            .withRequestBody(
                matchingJsonPath("$.Properties.UserTokens[0]", equalTo("test-user-token")))
            .willReturn(
                okJson(
                    """
                    {"NotAfter":"2099-01-01T00:00:00Z","Token":"test-xsts-token","DisplayClaims":{"xui":[{"uhs":"999"}]}}
                    """)));
    xboxUser(LinkApiFixture.XUID);
  }

  void xboxUser(long xuid) {
    server.stubFor(
        get("/users/me/profile/settings?settings=Gamertag")
            .withHeader("Authorization", equalTo("XBL3.0 x=999;test-xsts-token"))
            .willReturn(
                okJson(
                    """
                    {"profileUsers":[{"id":"%d","settings":[{"id":"Gamertag","value":"MockXbox"}]}]}
                    """
                        .formatted(xuid))));
  }

  public String baseUrl() {
    return server.baseUrl();
  }

  public static String blockListUrl() {
    return blockListUrl;
  }

  void verifyBlockListRequest() {
    server.verify(getRequestedFor(urlEqualTo("/blockedservers")));
  }

  public void appearance(com.mojang.authlib.GameProfile profile, int delayMs) {
    server.stubFor(
        get(urlPathMatching("/appearance/.*"))
            .willReturn(
                okJson(
                        "{\"id\":\""
                            + profile.id().toString().replace("-", "")
                            + "\",\"name\":\""
                            + profile.name()
                            + "\",\"properties\":["
                            + "{\"name\":\"textures\",\"value\":\""
                            + LoginObservations.TEXTURE_VALUE
                            + "\",\"signature\":\""
                            + LoginObservations.TEXTURE_SIGNATURE
                            + "\"}]}")
                    .withFixedDelay(delayMs)));
  }

  void appearanceFailure() {
    server.stubFor(get(urlPathMatching("/appearance/.*")).willReturn(aResponse().withStatus(503)));
  }

  void deviceCodeLifetime(int seconds) {
    deviceCodeLifetime(seconds, 1);
  }

  void deviceCodeLifetime(int seconds, int interval) {
    server.stubFor(
        post("/oauth20_connect.srf")
            .withRequestBody(containing("scope=XboxLive.signin"))
            .willReturn(
                okJson(
                    """
                    {"device_code":"test-device-secret","user_code":"TEST1234",
                     "verification_uri":"https://microsoft.com/devicelogin","expires_in":%d,"interval":%d}
                    """
                        .formatted(seconds, interval))));
  }

  void joinJava(String digest) {
    server.stubFor(
        get(urlPathEqualTo("/session/verify"))
            .withQueryParam("username", equalTo("JavaProbe"))
            .withQueryParam("serverId", equalTo(digest))
            .willReturn(
                okJson(
                    """
                    {"id":"12345678123442348234123456789abc","name":"JavaProbe","properties":[]}
                    """)));
  }

  int javaLookups() {
    return server
        .countRequestsMatching(getRequestedFor(urlPathMatching("/java/.*")).build())
        .getCount();
  }

  int sessionChecks() {
    return server
        .countRequestsMatching(getRequestedFor(urlPathEqualTo("/session/verify")).build())
        .getCount();
  }

  boolean slowLookupStarted() {
    return server
            .countRequestsMatching(getRequestedFor(urlEqualTo("/java/slowlookup")).build())
            .getCount()
        > 0;
  }

  void tokenUnavailable() {
    server.stubFor(post("/oauth20_token.srf").willReturn(aResponse().withStatus(503)));
  }

  public void tokenError(String error) {
    server.stubFor(
        post("/oauth20_token.srf")
            .willReturn(
                aResponse()
                    .withStatus(400)
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        "{\"error\":\""
                            + error
                            + "\",\"error_description\":\"Fixture authorization error\"}")));
  }

  public void authorize() {
    authorize(0);
  }

  public void authorize(int delayMs) {
    server.stubFor(
        post("/oauth20_token.srf")
            .withRequestBody(containing("grant_type="))
            .withRequestBody(containing("device_code=test-device-secret"))
            .willReturn(
                okJson(
                        """
                        {"expires_in":3600,"token_type":"Bearer","access_token":"test-access-token","scope":"XboxLive.signin"}
                        """)
                    .withFixedDelay(delayMs)));
  }

  public int tokenRequests() {
    return tokenRequests.get();
  }

  public int deviceCodeRequests() {
    return server.findAll(postRequestedFor(urlEqualTo("/oauth20_connect.srf"))).size();
  }

  public int profileRequests() {
    return server
        .findAll(getRequestedFor(urlEqualTo("/users/me/profile/settings?settings=Gamertag")))
        .size();
  }

  @Override
  public void close() {
    blockListUrl = null;
    server.stop();
    skins.close();
  }
}
