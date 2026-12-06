// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The plugin's HTTP client works on virtual threads: calls under way cost no platform threads. */
class GraphClientThreadsTest {
  static final int CALLS = 100;

  /**
   * Platform threads, without the carriers of virtual threads (a pool the JDK sizes to the cores,
   * shared by every virtual thread).
   */
  static long platformThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(t -> !t.isVirtual() && !t.getName().startsWith("ForkJoinPool"))
        .count();
  }

  /** The JDK HTTP client's own pool threads, which it makes when it has no executor. */
  static List<String> httpClientWorkers() {
    return Thread.getAllStackTraces().keySet().stream()
        .map(Thread::getName)
        .filter(n -> n.startsWith("HttpClient-") && n.contains("-Worker-"))
        .toList();
  }

  @Test
  void theHttpClientRunsItsWorkOnVirtualThreads() throws Exception {
    var executor = (ExecutorService) GraphClient.HTTP.executor().orElseThrow();
    assertThat(executor.submit(() -> Thread.currentThread().isVirtual()).get(5, TimeUnit.SECONDS))
        .isTrue();
  }

  @Test
  void manyCallsUnderWayAddFewPlatformThreads() throws Exception {
    CountDownLatch arrived = new CountDownLatch(CALLS);
    CountDownLatch hold = new CountDownLatch(1);
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), CALLS);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext(
        "/",
        ex -> {
          ex.getRequestBody().readAllBytes();
          if (ex.getRequestURI().getPath().endsWith("/messages")) {
            arrived.countDown();
            try {
              hold.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().add("Content-Type", "application/json");
          ex.sendResponseHeaders(200, body.length);
          ex.getResponseBody().write(body);
          ex.close();
        });
    server.start();
    try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
      String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1.0";
      GraphClient g = new GraphClient(base, () -> "tok", Duration.ofSeconds(30), 1, ms -> {});
      g.get("/me", null); // the client's own selector thread is started by now
      long before = platformThreads();
      List<Future<?>> calls = new ArrayList<>();
      for (int i = 0; i < CALLS; i++) {
        calls.add(callers.submit(() -> g.get("/me/messages", null)));
      }
      assertThat(arrived.await(30, TimeUnit.SECONDS)).isTrue();
      long during = platformThreads();
      List<String> workers = httpClientWorkers();
      hold.countDown();
      for (Future<?> f : calls) {
        assertThat(f.get(30, TimeUnit.SECONDS)).isNotNull();
      }
      assertThat(during - before).as("platform threads added by %d calls", CALLS).isLessThan(5);
      assertThat(workers).as("HttpClient worker threads").isEmpty();
    } finally {
      server.stop(0);
    }
  }
}
