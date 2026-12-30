// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Context;
import com.modcron.node.ContextFull;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * A refused context write (ContextFull) in a delta poller: the place stays, the node's
 * alarm says the context is full, the failure is not counted towards the 5-in-a-row rule, and no
 * item is lost or sent twice across the episode. The harness's engine has a tiny share
 * (contextBytes); a ballast key fills it.
 */
class ContextFullTest {
  static final String PATH = "/me/mailFolders/inbox/messages/delta";
  static final Instant T0 = Instant.parse("2026-12-05T00:00:00Z");

  FakeGraph graph;

  @BeforeEach
  void fake() throws Exception {
    graph = new FakeGraph();
    GraphClients.base = graph.base();
    GraphClients.sleeper = ms -> {};
    DeltaPoller.immediate = false; // the ticks make the polls
  }

  @AfterEach
  void restore() {
    graph.close();
    GraphClients.base = GraphClient.DEFAULT_BASE;
    GraphClients.sleeper = null;
    DeltaPoller.immediate = true;
  }

  String link(String query) {
    return graph.base() + PATH + "?" + query;
  }

  static JsonNode text(int chars) {
    return com.modcron.nodes.microsoft.Support.F.stringNode("x".repeat(chars));
  }

  /** Fills the node's context to the brim: after this, any growth is refused. */
  static void fill(NodeHarness h) {
    var ops = h.engine().operate();
    int lo = 0;
    int hi = 1 << 20;
    while (lo < hi) {
      int mid = (lo + hi + 1) / 2;
      try {
        ops.setContext("test", Context.Level.NODE, NodeHarness.NODE_ID, "ballast", text(mid));
        lo = mid;
      } catch (ContextFull e) {
        hi = mid - 1;
      }
    }
  }

  static void tick(NodeHarness h) throws InterruptedException {
    h.advance(Duration.ofSeconds(60));
    PollerMatrixTest.settle(h);
    Thread.sleep(150); // what the poll sent reaches the output
  }

  String savedLink(NodeHarness h) {
    return h.context(Context.Level.NODE).get(DeltaPoller.STATE_KEY).path("link").asString();
  }

  List<String> sent(NodeHarness h) {
    return h.received("out").stream().map(m -> m.payload().path("id").asString()).toList();
  }

  @Test
  void aRefusedPlaceKeepsThePlaceRaisesTheAlarmAndLosesAndRepeatsNothing() throws Exception {
    String d1 = link("$deltatoken=d1");
    String p2 = link("$skiptoken=" + "p".repeat(300)); // a longer place than the one saved
    String d2 = link("$deltatoken=d2");
    String[] aModified = {"2026-12-05T00:00:01Z"};
    graph.on(
        "GET",
        PATH,
        s ->
            s.params().containsKey("$skiptoken")
                ? Reply.ok("{\"value\":[{\"id\":\"c\"}],\"@odata.deltaLink\":\"" + d2 + "\"}")
                : s.params().containsKey("$deltatoken")
                    ? Reply.ok(
                        "{\"value\":[{\"id\":\"a\",\"lastModifiedDateTime\":\""
                            + aModified[0]
                            + "\"},{\"id\":\"b\"}],\"@odata.nextLink\":\""
                            + p2
                            + "\"}")
                    : Reply.ok(
                        "{\"value\":[{\"id\":\"old\"}],\"@odata.deltaLink\":\"" + d1 + "\"}"));
    try (NodeHarness h =
        NodeHarness.of(PollerMatrixTest.TMsMailIn.class)
            .config(java.util.Map.of("service", "conn", "firstRun", "from-now"))
            .service("conn", new Microsoft365("common", "cid", null, null))
            .accessToken("conn", "tok")
            .startingAt(T0)
            .contextBytes(64 * 1024)
            .start()) {
      tick(h); // the first run: quiet, saves the delta link
      assertThat(savedLink(h)).isEqualTo(d1);
      assertThat(sent(h)).isEmpty();
      fill(h);

      // Six polls, more than the count that stops a trigger on refused sign-ins: page 1 is read, a and b
      // are sent once, saving the place is refused each time.
      for (int i = 0; i < 6; i++) {
        tick(h);
        assertThat(h.alarm()).as("poll " + i).isNotNull();
        assertThat(h.alarm().text()).containsIgnoringCase("context is full");
        assertThat(h.alarm().text()).contains("the trigger's place could not be saved");
        assertThat(savedLink(h)).as("the place has not moved").isEqualTo(d1);
        assertThat(sent(h)).as("poll " + i).containsExactly("a", "b");
        assertThat(h.report().crashes()).as("a full context is no failure").isZero();
      }

      // Item a is changed in Graph while the place cannot be saved: that change is sent too.
      aModified[0] = "2026-12-05T00:09:00Z";
      tick(h);
      assertThat(sent(h)).containsExactly("a", "b", "a");
      tick(h);
      assertThat(sent(h)).as("each version once").containsExactly("a", "b", "a");

      // Room again: the next poll saves the place, goes on to page 2, and clears the alarm.
      h.engine()
          .operate()
          .deleteContext("test", Context.Level.NODE, NodeHarness.NODE_ID, "ballast");
      tick(h);
      assertThat(h.alarm()).isNull();
      assertThat(savedLink(h)).isEqualTo(d2);
      assertThat(sent(h)).containsExactly("a", "b", "a", "c");
      assertThat(h.report().crashes()).isZero();
    }
  }
}
