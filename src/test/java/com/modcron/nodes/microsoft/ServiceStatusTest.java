// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.nodes.microsoft.FakeGraph.Reply;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What the Microsoft nodes say of the service as a whole, as opposed to one call's failure. */
class ServiceStatusTest {
  private static final String TOKEN = "tok-secret-77";

  private FakeGraph graph;
  private final MsMail node = new MsMail();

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

  private TestHost<MsMail.Config> host() {
    var h = new TestHost<>(MsMailTest.config("get"));
    h.secrets.put("conn", TOKEN);
    return h;
  }

  private void run(TestHost<MsMail.Config> h) throws Exception {
    node.onMessage(TestMessage.of("{\"id\":\"m1\"}"), h);
  }

  private static List<String> levels(TestHost<?> h) {
    return h.serviceStatuses.stream().map(s -> s[1]).toList();
  }

  private static void assertNoSecret(TestHost<?> h) {
    for (String[] s : h.serviceStatuses) {
      assertThat(s[2]).doesNotContain(TOKEN);
    }
    assertThat(String.join("\n", h.logLines)).doesNotContain(TOKEN);
  }

  @Test
  void refusedSignInIsAnErrorWithWordsAndTheNextSuccessClearsIt() throws Exception {
    graph.on("GET", "/me/messages/m1", Reply.error(401, "InvalidAuthenticationToken", "expired"));
    var h = host();
    assertThatThrownBy(() -> run(h)).hasMessageContaining("401");
    assertThat(h.serviceStatuses).hasSize(1);
    assertThat(h.serviceStatuses.getFirst()[0]).isEqualTo("conn");
    assertThat(levels(h)).containsExactly("ERROR");
    assertThat(h.serviceStatuses.getFirst()[2])
        .contains("refused this service's sign-in")
        .hasSizeLessThanOrEqualTo(300);
    assertNoSecret(h);

  }

  @Test
  void aSuccessAfterTheErrorSaysOk() throws Exception {
    var failing = new boolean[] {true};
    graph.on(
        "GET",
        "/me/messages/m1",
        s ->
            failing[0]
                ? Reply.error(401, "InvalidAuthenticationToken", "expired")
                : Reply.ok("{\"id\":\"m1\"}"));
    var h = host();
    assertThatThrownBy(() -> run(h)).hasMessageContaining("401");
    failing[0] = false;
    run(h);
    assertThat(levels(h)).containsExactly("ERROR", "OK");
    assertNoSecret(h);
  }

  @Test
  void aServiceNotSignedInIsAnError() {
    var h = new TestHost<>(MsMailTest.config("get")); // no token
    assertThatThrownBy(() -> run(h)).hasMessageContaining("No access token");
    assertThat(levels(h)).containsExactly("ERROR");
    assertThat(h.serviceStatuses.getFirst()[2]).contains("signed in again");
  }

  @Test
  void graphNotReachableIsAnError() {
    graph.down();
    var h = host();
    assertThatThrownBy(() -> run(h)).isInstanceOf(Exception.class);
    assertThat(levels(h)).containsExactly("ERROR");
    assertThat(h.serviceStatuses.getFirst()[2]).contains("could not be reached");
    assertNoSecret(h);
  }

  @Test
  void oneCallsFailureSaysNothingAgainstTheService() {
    graph.on("GET", "/me/messages/m1", Reply.error(404, "ErrorItemNotFound", "gone"));
    var h = host();
    assertThatThrownBy(() -> run(h)).hasMessageContaining("404");
    assertThat(levels(h)).doesNotContain("ERROR", "WARNING");
  }

  @Test
  void aForbiddenMailboxIsNotAServiceFailure() {
    graph.on("GET", "/me/messages/m1", Reply.error(403, "ErrorAccessDenied", "no"));
    var h = host();
    assertThatThrownBy(() -> run(h)).isInstanceOf(Exception.class);
    assertThat(levels(h)).doesNotContain("ERROR", "WARNING");
  }

  @Test
  void aThrottledCallIsNotAServiceFailure() {
    graph.on("GET", "/me/messages/m1", Reply.error(429, "TooManyRequests", "slow"));
    var h = host();
    assertThatThrownBy(() -> run(h)).isInstanceOf(Exception.class);
    assertThat(h.serviceStatuses).isEmpty();
  }
}
