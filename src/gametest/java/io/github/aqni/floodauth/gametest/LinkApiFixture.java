package io.github.aqni.floodauth.gametest;

import com.mojang.authlib.GameProfile;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Local linking responses for synthetic XUIDs; transport is redirected by the test Mixin. */
public final class LinkApiFixture implements AutoCloseable {
  public static final long XUID = 42;
  public static final GameProfile LINKED =
      new GameProfile(
          UUID.fromString("12345678-1234-4234-8234-123456789abc"),
          "LinkedJava",
          LoginObservations.PROPERTIES);
  public static final GameProfile FALLBACK =
      new GameProfile(UUID.fromString("22345678-1234-4234-8234-123456789abc"), "FallbackJava");
  private final HttpServer server;
  public final AtomicInteger requests = new AtomicInteger();
  public volatile String body = "{}";
  public volatile CountDownLatch requestStarted;
  private volatile CountDownLatch responseRelease;

  public LinkApiFixture() {
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (java.io.IOException error) {
      throw new java.io.UncheckedIOException(error);
    }
    server.createContext(
        "/link",
        exchange -> {
          requests.incrementAndGet();
          byte[] response = body.getBytes(StandardCharsets.UTF_8);
          CountDownLatch gate = responseRelease;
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

  public String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/link";
  }

  public void linked() {
    linked(LINKED);
  }

  public void linked(GameProfile profile) {
    body =
        "{\"java_name\":\""
            + profile.name()
            + "\",\"java_id\":\""
            + profile.id()
            + "\",\"bedrock_id\":"
            + XUID
            + "}";
  }

  public void pause() {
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
