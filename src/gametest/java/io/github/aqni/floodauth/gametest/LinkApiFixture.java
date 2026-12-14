package io.github.aqni.floodauth.gametest;

import com.mojang.authlib.GameProfile;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Local linking responses for synthetic XUIDs; transport is redirected by the test Mixin. */
public final class LinkApiFixture implements AutoCloseable {
  public static final long XUID = 42;
  public static final long LINKED_XUID = 43;
  public static final GameProfile LINKED =
      new GameProfile(
          UUID.fromString("12345678-1234-4234-8234-123456789abc"),
          "LinkedJava",
          LoginObservations.PROPERTIES);
  public static final GameProfile FALLBACK =
      new GameProfile(UUID.fromString("22345678-1234-4234-8234-123456789abc"), "FallbackJava");
  private final HttpServer server;
  public final AtomicInteger requests = new AtomicInteger();
  private final java.util.Map<Long, GameProfile> accounts =
      new java.util.concurrent.ConcurrentHashMap<>();
  private volatile long pausedXuid;
  public volatile CountDownLatch requestStarted;
  private volatile CountDownLatch responseRelease;

  public LinkApiFixture() {
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (java.io.IOException error) {
      throw new java.io.UncheckedIOException(error);
    }
    server.createContext(
        "/link/",
        exchange -> {
          requests.incrementAndGet();
          long xuid =
              Long.parseLong(exchange.getRequestURI().getPath().substring("/link/".length()));
          var profile = accounts.get(xuid);
          String body =
              profile == null
                  ? "{}"
                  : """
                  {"java_name":"%s","java_id":"%s","bedrock_id":%d}
                  """
                      .formatted(profile.name(), profile.id(), xuid);
          byte[] response = body.getBytes(StandardCharsets.UTF_8);
          CountDownLatch gate = xuid == pausedXuid ? responseRelease : null;
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, gate == null ? response.length : 0);
          try (var output = exchange.getResponseBody()) {
            if (gate != null) {
              // Keep the HTTP reader alive while the independent Minecraft login deadline elapses.
              requestStarted.countDown();
              long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
              while (!gate.await(500, TimeUnit.MILLISECONDS)) {
                if (System.nanoTime() >= deadline)
                  throw new java.io.IOException("Link fixture was not released");
                output.write(' ');
                output.flush();
              }
            }
            output.write(response);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new java.io.IOException(interrupted);
          } finally {
            exchange.close();
          }
        });
    server.start();
  }

  public static void withLocalApis(Consumer<LinkApiFixture> test) {
    try (var links = new LinkApiFixture();
        var skins = new SkinApiFixture()) {
      var previousLinkUrl = System.setProperty("floodauth.test.linkUrl", links.url());
      var previousSkinUrl = System.setProperty("floodauth.test.skinUrl", skins.url());
      try {
        test.accept(links);
      } finally {
        restoreProperty("floodauth.test.skinUrl", previousSkinUrl);
        restoreProperty("floodauth.test.linkUrl", previousLinkUrl);
      }
    }
  }

  private static void restoreProperty(String name, String previous) {
    if (previous == null) System.clearProperty(name);
    else System.setProperty(name, previous);
  }

  public String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/link/";
  }

  public void link(long xuid, GameProfile profile) {
    accounts.put(xuid, profile);
  }

  public void unlink(long xuid) {
    accounts.remove(xuid);
  }

  public void pause(long xuid) {
    pausedXuid = xuid;
    requestStarted = new CountDownLatch(1);
    responseRelease = new CountDownLatch(1);
  }

  public void release() {
    CountDownLatch gate = responseRelease;
    responseRelease = null;
    if (gate != null) gate.countDown();
  }

  @Override
  public void close() {
    release();
    server.stop(0);
  }
}
