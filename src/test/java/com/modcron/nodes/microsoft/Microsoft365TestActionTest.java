// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.ActionAnswer;
import com.modcron.node.ControlAction;
import com.modcron.node.NeedsSigningIn;
import com.modcron.node.NodeError;
import com.modcron.node.ServiceType;
import java.lang.reflect.Method;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The "Test" action of the Microsoft 365 service, against a fake Graph on a local port. */
class Microsoft365TestActionTest {
  private static final String TOKEN = "fake-access-token-9f3a";

  private FakeGraph graph;

  @BeforeEach
  void start() throws Exception {
    graph = new FakeGraph();
  }

  @AfterEach
  void stop() {
    graph.close();
    Http.reset();
  }

  private ActionAnswer run(FakeServiceHost host) {
    return new Microsoft365Actions(graph.base(), Duration.ofSeconds(5)).test(host);
  }

  private void assertNoSecret(ActionAnswer answer, FakeServiceHost host) {
    assertThat(answer.secret()).isFalse();
    assertThat(answer.text()).doesNotContain(TOKEN).doesNotContain("client-secret-value");
    assertThat(String.join("\n", host.logLines))
        .doesNotContain(TOKEN)
        .doesNotContain("client-secret-value");
  }

  private void assertOnlyReads() {
    assertThat(graph.seen).isNotEmpty().allSatisfy(s -> assertThat(s.method()).isEqualTo("GET"));
  }

  @Test
  void typeDeclaresItsActions() throws Exception {
    Class<?> actions = Microsoft365.class.getAnnotation(ServiceType.class).actions();
    assertThat(actions).isEqualTo(Microsoft365Actions.class);
    assertThat(actions.getDeclaredConstructor().newInstance()).isNotNull();
    Method m = actions.getMethod("test", com.modcron.node.ServiceActionHost.class);
    assertThat(m.getAnnotation(ControlAction.class).value()).isEqualTo("test");
  }

  @Test
  void saysWhoIsSignedIn() {
    graph.on(
        "GET",
        "/me",
        s ->
            FakeGraph.Reply.ok(
                "{\"displayName\":\"Ada Lovelace\",\"userPrincipalName\":\"ada@example.test\"}"));
    var host = FakeServiceHost.withToken(TOKEN);
    ActionAnswer a = run(host);
    assertThat(a.text()).isEqualTo("Signed in as Ada Lovelace (ada@example.test)");
    assertThat(graph.requests("GET", "/me").getFirst().headers().get("authorization"))
        .isEqualTo("Bearer " + TOKEN);
    assertOnlyReads();
    assertNoSecret(a, host);
  }

  @Test
  void aNameWithControlCharactersIsOneLine() {
    graph.on(
        "GET",
        "/me",
        FakeGraph.Reply.ok(
            "{\"displayName\":\"Ada\\nLovelace\",\"userPrincipalName\":\"ada@example.test\"}"));
    assertThat(run(FakeServiceHost.withToken(TOKEN)).text())
        .isEqualTo("Signed in as Ada Lovelace (ada@example.test)");
  }

  @Test
  void refusedTokenSaysSignInIsNeededAgain() {
    graph.on("GET", "/me", FakeGraph.Reply.error(401, "InvalidAuthenticationToken", "expired"));
    var host = FakeServiceHost.withToken(TOKEN);
    ActionAnswer a = run(host);
    assertThat(a.text()).isEqualTo(Microsoft365Actions.SIGN_IN_AGAIN).contains("Sign-in is needed again");
    assertNoSecret(a, host);
    assertOnlyReads();
  }

  @Test
  void noSignInAtAllSaysSoWithoutAskingMicrosoft() {
    var host =
        new FakeServiceHost(
            () -> {
              throw new NeedsSigningIn("work account", "No sign-in.");
            });
    ActionAnswer a = run(host);
    assertThat(a.text()).contains("Sign-in is needed again");
    assertThat(graph.seen).isEmpty();
  }

  @Test
  void aTokenThatCouldNotBeRefreshedIsSaidInWords() {
    var host =
        new FakeServiceHost(
            () -> {
              throw new NodeError("The sign-in address did not answer");
            });
    ActionAnswer a = run(host);
    assertThat(a.text()).contains("Could not get an access token").contains("did not answer");
    assertThat(graph.seen).isEmpty();
  }

  @Test
  void forbiddenSaysWhatIsMissing() {
    graph.on("GET", "/me", FakeGraph.Reply.error(403, "Forbidden", "no"));
    assertThat(run(FakeServiceHost.withToken(TOKEN)).text()).contains("User.Read");
  }

  @Test
  void busyGraphIsNotASignInProblem() {
    graph.on("GET", "/me", FakeGraph.Reply.error(503, "serviceNotAvailable", "later"));
    assertThat(run(FakeServiceHost.withToken(TOKEN)).text())
        .contains("busy or unavailable")
        .doesNotContain("Sign-in is needed");
  }

  @Test
  void unreachableGraphIsSaidInWords() {
    graph.down();
    var host = FakeServiceHost.withToken(TOKEN);
    ActionAnswer a = run(host);
    assertThat(a.text()).startsWith("Microsoft Graph ").contains("Nothing was changed");
    assertNoSecret(a, host);
  }

  @Test
  void aSilentGraphIsGivenUpOnInTime() {
    graph.on(
        "GET",
        "/me",
        s -> {
          try {
            Thread.sleep(3000);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return FakeGraph.Reply.ok("{}");
        });
    long t0 = System.nanoTime();
    ActionAnswer a =
        new Microsoft365Actions(graph.base(), Duration.ofMillis(300))
            .test(FakeServiceHost.withToken(TOKEN));
    assertThat(a.text()).contains("did not answer in time");
    assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(30));
  }

  @Test
  void aGraphThatStallsInTheBodyIsGivenUpOnInTime() throws Exception {
    // a stand-in that sends the headers and half of a body, then goes quiet
    try (var raw = new java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())) {
      Thread.ofVirtual()
          .start(
              () -> {
                try (var s = raw.accept()) {
                  s.getInputStream().read(new byte[4096]);
                  s.getOutputStream()
                      .write(
                          ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                                  + "Content-Length: 200\r\n\r\n{\"displayName\":\"Ada")
                              .getBytes());
                  s.getOutputStream().flush();
                  Thread.sleep(5000);
                } catch (Exception e) {
                  // the test is over
                }
              });
      long t0 = System.nanoTime();
      ActionAnswer a =
          new Microsoft365Actions(
                  "http://127.0.0.1:" + raw.getLocalPort() + "/v1.0", Duration.ofMillis(700))
              .test(FakeServiceHost.withToken(TOKEN));
      assertThat(a.text()).containsAnyOf("did not answer in time", "cut off");
      assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(3));
    }
  }

  @Test
  void anAnswerThatIsNotAnAccountIsSaidInWords() {
    graph.on("GET", "/me", FakeGraph.Reply.ok("<html>please log in</html>"));
    assertThat(run(FakeServiceHost.withToken(TOKEN)).text()).contains("not with an account");
  }
}
