// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.nodes.microsoft.FakeGraph.Reply;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Which calls are sent again after which answers. */
class GraphClientRetryTest {
  FakeGraph graph;
  GraphClient g;
  final List<Long> waits = new ArrayList<>();

  @BeforeEach
  void start() throws Exception {
    graph = new FakeGraph();
    g = new GraphClient(graph.base(), () -> "tok", Duration.ofSeconds(5), 5, waits::add);
  }

  @AfterEach
  void stop() {
    graph.close();
  }

  /** Fails with {@code status} the first time, then answers 202. */
  private AtomicInteger failOnce(String method, String path, int status) {
    AtomicInteger n = new AtomicInteger();
    graph.on(
        method,
        path,
        s -> n.incrementAndGet() == 1 ? Reply.error(status, "Busy", "late") : Reply.empty(202));
    return n;
  }

  @Test
  void aPostThatGotA504IsNotSentAgainAndItsOutcomeIsUnknown() {
    AtomicInteger n = failOnce("POST", "/me/sendMail", 504);
    var body = GraphClient.object();
    body.putObject("message").put("subject", "invoice");
    assertThatThrownBy(() -> g.post("/me/sendMail", body))
        .isInstanceOf(GraphException.class)
        .hasMessageContaining(
            "late; the request may or may not have been carried out (not repeated, as it is not"
                + " safe to repeat)");
    assertThat(n.get()).isEqualTo(1);
    assertThat(waits).isEmpty();
  }

  @Test
  void postAndPatchAreNotRepeatedOn502Or503() {
    AtomicInteger post = failOnce("POST", "/me/events", 502);
    AtomicInteger patch = failOnce("PATCH", "/me/events/e1", 503);
    assertThatThrownBy(() -> g.post("/me/events", GraphClient.object()))
        .isInstanceOfSatisfying(
            GraphException.class, e -> assertThat(e.describe()).startsWith("Graph answered 502"));
    assertThatThrownBy(() -> g.patch("/me/events/e1", GraphClient.object()))
        .isInstanceOfSatisfying(
            GraphException.class, e -> assertThat(e.describe()).startsWith("Graph answered 503"));
    assertThat(post.get()).isEqualTo(1);
    assertThat(patch.get()).isEqualTo(1);
  }

  @Test
  void aPostThatWasThrottledIsSentAgain() throws Exception {
    AtomicInteger n = failOnce("POST", "/me/sendMail", 429);
    g.post("/me/sendMail", GraphClient.object());
    assertThat(n.get()).isEqualTo(2);
    assertThat(waits).hasSize(1);
  }

  @Test
  void safeMethodsAreRepeatedOnGatewayErrors() throws Exception {
    AtomicInteger get = failOnce("GET", "/me/messages", 504);
    AtomicInteger put = failOnce("PUT", "/me/drive/root:/a.txt:/content", 502);
    AtomicInteger delete = failOnce("DELETE", "/me/messages/m1", 503);
    g.get("/me/messages", null);
    g.raw("PUT", "/me/drive/root:/a.txt:/content", null, null, new byte[] {1}, "text/plain");
    g.delete("/me/messages/m1");
    assertThat(List.of(get.get(), put.get(), delete.get())).containsExactly(2, 2, 2);
  }

  @Test
  void aDeleteRepeatedAfterAGatewayErrorThatGets404IsDone() throws Exception {
    // The first DELETE went through behind the gateway; the repeat finds nothing to delete.
    AtomicInteger n = new AtomicInteger();
    graph.on(
        "DELETE",
        "/me/messages/m1",
        s ->
            n.incrementAndGet() == 1
                ? Reply.error(504, "GatewayTimeout", "late")
                : Reply.error(404, "ErrorItemNotFound", "gone"));
    List<String> lines = new ArrayList<>();
    var client =
        new GraphClient(
            graph.base(), () -> "tok", Duration.ofSeconds(5), 5, waits::add, lines::add);
    assertThat(client.delete("/me/messages/m1").isEmpty()).isTrue();
    assertThat(n.get()).isEqualTo(2);
    assertThat(lines).anyMatch(l -> l.contains("taken as done"));
  }

  @Test
  void aDeleteThatGets404AtOnceOrAfterThrottlingIsStillAnError() {
    graph.on("DELETE", "/me/messages/m1", Reply.error(404, "ErrorItemNotFound", "gone"));
    AtomicInteger n = new AtomicInteger();
    graph.on(
        "DELETE",
        "/me/messages/m2",
        s ->
            n.incrementAndGet() == 1
                ? Reply.error(429, "TooMany", "slow down")
                : Reply.error(404, "ErrorItemNotFound", "gone"));
    assertThatThrownBy(() -> g.delete("/me/messages/m1"))
        .isInstanceOfSatisfying(GraphException.class, e -> assertThat(e.status()).isEqualTo(404));
    assertThatThrownBy(() -> g.delete("/me/messages/m2"))
        .isInstanceOfSatisfying(GraphException.class, e -> assertThat(e.status()).isEqualTo(404));
  }

  /** A token source that hands out tok1, tok2, ... and counts what it is asked. */
  static final class CountingTokens implements TokenSource {
    final AtomicInteger asked = new AtomicInteger();
    final AtomicInteger invalidated = new AtomicInteger();
    final boolean renewsForAccess;

    CountingTokens(boolean renewsForAccess) {
      this.renewsForAccess = renewsForAccess;
    }

    @Override
    public String accessToken() {
      return "tok" + asked.incrementAndGet();
    }

    @Override
    public void invalidate() {
      invalidated.incrementAndGet();
    }

    @Override
    public boolean mayRenewForAccessDenied() {
      return renewsForAccess;
    }
  }

  private GraphClient client(TokenSource t) {
    return new GraphClient(graph.base(), t, Duration.ofSeconds(5), 5, waits::add);
  }

  @Test
  void a403IsNotSentAgainForAProcessingNode() {
    for (String method : List.of("POST", "GET", "PATCH", "DELETE")) {
      AtomicInteger n = failOnce(method, "/me/x" + method, 403);
      CountingTokens t = new CountingTokens(false);
      assertThatThrownBy(() -> client(t).call(method, "/me/x" + method, null, null, null))
          .as(method)
          .isInstanceOfSatisfying(GraphException.class, e -> assertThat(e.status()).isEqualTo(403));
      assertThat(n.get()).as(method).isEqualTo(1);
      assertThat(t.asked.get()).as(method).isEqualTo(1);
    }
    assertThat(waits).isEmpty();
  }

  @Test
  void aSendThatGot403IsSentOnce() {
    AtomicInteger n = failOnce("POST", "/me/sendMail", 403);
    assertThatThrownBy(() -> g.post("/me/sendMail", GraphClient.object()))
        .isInstanceOfSatisfying(GraphException.class, e -> assertThat(e.status()).isEqualTo(403));
    assertThat(n.get()).isEqualTo(1);
  }

  @Test
  void a401IsSentOnceMoreWithTheTokenAskedForAgain() throws Exception {
    AtomicInteger n = failOnce("POST", "/me/sendMail", 401);
    CountingTokens t = new CountingTokens(false);
    client(t).post("/me/sendMail", GraphClient.object());
    assertThat(n.get()).isEqualTo(2);
    assertThat(t.invalidated.get()).isEqualTo(1);
    var seen = graph.requests("POST", "/me/sendMail");
    assertThat(seen.get(0).headers().get("authorization")).isEqualTo("Bearer tok1");
    assertThat(seen.get(1).headers().get("authorization")).isEqualTo("Bearer tok2");
  }

  @Test
  void a401ThatStaysIsAnErrorAfterTheOneMoreTry() {
    graph.on("POST", "/me/sendMail", Reply.error(401, "InvalidAuthenticationToken", "Expired"));
    assertThatThrownBy(() -> g.post("/me/sendMail", GraphClient.object()))
        .isInstanceOfSatisfying(GraphException.class, e -> assertThat(e.status()).isEqualTo(401));
    assertThat(graph.requests("POST", "/me/sendMail")).hasSize(2);
  }

  @Test
  void aTokenSourceThatMayRenewForA403GetsOneMoreTry() throws Exception {
    // A trigger's round token: after a 403 the server's current token may be another account's.
    AtomicInteger n = failOnce("GET", "/me/messages/delta", 403);
    CountingTokens t = new CountingTokens(true);
    client(t).get("/me/messages/delta", null);
    assertThat(n.get()).isEqualTo(2);
    assertThat(t.invalidated.get()).isEqualTo(1);
  }

  @Test
  void theRule() {
    assertThat(GraphClient.retryable("POST", 429)).isTrue();
    assertThat(GraphClient.retryable("PATCH", 429)).isTrue();
    for (int status : new int[] {502, 503, 504}) {
      assertThat(GraphClient.retryable("POST", status)).isFalse();
      assertThat(GraphClient.retryable("PATCH", status)).isFalse();
      assertThat(GraphClient.retryable("GET", status)).isTrue();
      assertThat(GraphClient.retryable("PUT", status)).isTrue();
      assertThat(GraphClient.retryable("DELETE", status)).isTrue();
    }
    assertThat(GraphClient.retryable("GET", 500)).isFalse();
    assertThat(GraphClient.retryable("GET", 404)).isFalse();
  }

  @Test
  void aPostWhoseConnectionDroppedAfterSendingSaysItMayHaveBeenCarriedOut() throws Exception {
    // The server takes the request, then closes the connection without an answer.
    var server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    AtomicInteger n = new AtomicInteger();
    server.createContext(
        "/",
        ex -> {
          if (ex.getRequestMethod().equals("POST")) {
            n.incrementAndGet();
          }
          ex.getRequestBody().readAllBytes();
          ex.sendResponseHeaders(200, 100);
          ex.getResponseBody().write(new byte[] {'{'});
          ex.close(); // fewer bytes than promised: the answer is cut off
        });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1.0";
      var client = new GraphClient(base, () -> "tok", Duration.ofSeconds(5), 5, waits::add);
      assertThatThrownBy(() -> client.post("/me/sendMail", GraphClient.object()))
          .hasMessageContaining("may or may not have been carried out");
      assertThatThrownBy(() -> client.get("/me/messages", null))
          .hasMessageNotContaining("carried out");
      assertThat(n.get()).as("POSTs sent").isEqualTo(1);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void aPostThatCouldNotConnectSaysNothingWasSent() throws Exception {
    int port;
    try (var s = new java.net.ServerSocket(0)) {
      port = s.getLocalPort(); // closed again: connections are refused
    }
    var client =
        new GraphClient(
            "http://127.0.0.1:" + port + "/v1.0",
            () -> "tok",
            Duration.ofSeconds(5),
            5,
            waits::add);
    assertThatThrownBy(() -> client.post("/me/sendMail", GraphClient.object()))
        .hasMessageContaining("could not be reached")
        .hasMessageNotContaining("carried out");
  }
}
