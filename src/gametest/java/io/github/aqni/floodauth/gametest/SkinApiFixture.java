package io.github.aqni.floodauth.gametest;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Controlled Global API responses, including held requests, failures and timeouts. */
final class SkinApiFixture implements AutoCloseable {
  static final String SKIN =
      "{\"value\":\""
          + LoginObservations.TEXTURE_VALUE
          + "\",\"signature\":\""
          + LoginObservations.TEXTURE_SIGNATURE
          + "\"}";

  static final class Response {
    final int status;
    final String body;
    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch release;
    final AtomicInteger requests = new AtomicInteger();

    Response(int status, String body, boolean pause) {
      this.status = status;
      this.body = body;
      release = new CountDownLatch(pause ? 1 : 0);
    }

    void release() {
      release.countDown();
    }
  }

  private final HttpServer server;
  private final java.util.concurrent.ExecutorService executor =
      Executors.newVirtualThreadPerTaskExecutor();
  private final Map<Long, Response> responses = new ConcurrentHashMap<>();

  SkinApiFixture() {
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (java.io.IOException error) {
      throw new java.io.UncheckedIOException(error);
    }
    server.setExecutor(executor);
    server.createContext(
        "/skin/",
        exchange -> {
          long xuid =
              Long.parseLong(exchange.getRequestURI().getPath().substring("/skin/".length()));
          var response = responses.computeIfAbsent(xuid, ignored -> new Response(200, "{}", false));
          response.requests.incrementAndGet();
          response.started.countDown();
          try {
            if (!response.release.await(15, TimeUnit.SECONDS))
              throw new java.io.IOException("Skin response was not released");
            byte[] bytes = response.body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(response.status, bytes.length);
            try (var output = exchange.getResponseBody()) {
              output.write(bytes);
            }
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
          } finally {
            exchange.close();
          }
        });
    server.start();
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/skin/";
  }

  Response response(long xuid, int status, String body, boolean pause) {
    var response = new Response(status, body, pause);
    responses.put(xuid, response);
    return response;
  }

  int requests(long xuid) {
    var response = responses.get(xuid);
    return response == null ? 0 : response.requests.get();
  }

  @Override
  public void close() {
    responses.values().forEach(Response::release);
    server.stop(0);
    executor.close();
  }
}
