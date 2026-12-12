// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.ServiceHealth;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import com.modcron.testing.NodeHarness;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What the Microsoft nodes say of the service as a whole, as opposed to one call's failure. */
class ServiceStatusTest {
  private static final String TOKEN = "tok-secret-77";

  private FakeGraph graph;

  @BeforeEach
  void start() throws Exception {
    graph = new FakeGraph();
    GraphClients.base = graph.base();
    GraphClients.sleeper = millis -> {};
  }

  @AfterEach
  void stop() {
    graph.close();
    GraphClients.base = GraphClient.DEFAULT_BASE;
    GraphClients.sleeper = null;
  }

  private static NodeHarness.Builder mail() {
    return NodeHarness.of(MsMail.class)
        .config(MsMailTest.config("get"))
        .service("conn", new Microsoft365("common", "client-id", null, List.of("User.Read")));
  }

  private static void get(NodeHarness h) {
    h.send(h.message("{\"id\":\"m1\"}"));
  }

  /** What the node said of its service, oldest first. */
  private static List<NodeHarness.ServiceReport> said(NodeHarness h) {
    return h.serviceReports().stream().filter(r -> r.from().equals("node")).toList();
  }

  @Test
  void refusedSignInIsAnErrorWithWordsAndTheNextSuccessClearsIt() throws Exception {
    var failing = new boolean[] {true};
    graph.on(
        "GET",
        "/me/messages/m1",
        s ->
            failing[0]
                ? Reply.error(401, "InvalidAuthenticationToken", "expired")
                : Reply.ok("{\"id\":\"m1\"}"));
    try (NodeHarness h = mail().accessToken("conn", TOKEN).start()) {
      get(h);
      h.nextError();
      var first = said(h).getFirst();
      assertThat(first.service()).isEqualTo("conn");
      assertThat(first.health()).isEqualTo(ServiceHealth.ERROR);
      assertThat(first.words()).contains("refused this service's sign-in").hasSizeLessThanOrEqualTo(300);
      assertThat(h.serviceStatus("conn")).isPresent();

      failing[0] = false;
      get(h);
      h.next("out");
      assertThat(said(h).getLast().health()).isEqualTo(ServiceHealth.OK);
      assertThat(h.serviceStatus("conn")).isEmpty();
      assertThat(h.serviceReports().toString()).doesNotContain(TOKEN);
    }
  }

  @Test
  void aServiceNotSignedInIsAnError() throws Exception {
    try (NodeHarness h = mail().accessTokenNeedsSigningIn("conn").start()) {
      get(h);
      h.nextError();
      assertThat(h.serviceStatus("conn")).isPresent();
      assertThat(h.serviceReports()).anyMatch(r -> r.health() == ServiceHealth.ERROR);
    }
  }

  @Test
  void graphNotReachableIsAnError() throws Exception {
    graph.down();
    try (NodeHarness h = mail().accessToken("conn", TOKEN).start()) {
      get(h);
      h.nextError();
      var first = said(h).getFirst();
      assertThat(first.health()).isEqualTo(ServiceHealth.ERROR);
      assertThat(first.words()).contains("could not be reached");
      assertThat(h.serviceReports().toString()).doesNotContain(TOKEN);
    }
  }

  @Test
  void oneCallsFailureSaysNothingAgainstTheService() throws Exception {
    graph.on("GET", "/me/messages/m1", Reply.error(404, "ErrorItemNotFound", "gone"));
    try (NodeHarness h = mail().accessToken("conn", TOKEN).start()) {
      get(h);
      h.nextError();
      assertThat(h.serviceStatus("conn")).isEmpty();
      assertThat(said(h)).noneMatch(r -> r.health() != ServiceHealth.OK);
    }
  }

  @Test
  void aForbiddenMailboxIsNotAServiceFailure() throws Exception {
    graph.on("GET", "/me/messages/m1", Reply.error(403, "ErrorAccessDenied", "no"));
    try (NodeHarness h = mail().accessToken("conn", TOKEN).start()) {
      get(h);
      h.nextError();
      assertThat(h.serviceStatus("conn")).isEmpty();
    }
  }

  @Test
  void aThrottledCallIsNotAServiceFailure() throws Exception {
    graph.on("GET", "/me/messages/m1", Reply.error(429, "TooManyRequests", "slow"));
    try (NodeHarness h = mail().accessToken("conn", TOKEN).start()) {
      get(h);
      h.nextError();
      assertThat(h.serviceStatus("conn")).isEmpty();
      assertThat(said(h)).isEmpty();
    }
  }
}
