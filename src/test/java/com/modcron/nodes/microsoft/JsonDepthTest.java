// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.NodeError;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** JSON from Graph nested deeper than 200 levels is refused. */
class JsonDepthTest {
  FakeGraph graph;
  final MsGraph node = new MsGraph();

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
    GraphClients.sleeper = Thread::sleep;
  }

  static String nested(int levels) {
    return "[".repeat(levels) + "]".repeat(levels);
  }

  static MsGraph.Config get(String path, boolean paging) {
    return new MsGraph.Config(
        "conn", "GET", path, null, null, null, null, null, null, paging, null, null, null, null, null);
  }

  com.modcron.node.Message run(MsGraph.Config c) throws Exception {
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    return node.onMessage(TestMessage.of("{}"), h).emissions().getFirst().message();
  }

  @Test
  void anAnswerNestedTwoHundredLevelsIsReadAndOneMoreGoesToTheErrorOutput() throws Exception {
    graph.on("GET", "/deep", Reply.ok(nested(200)));
    assertThat(run(get("/deep", false)).payload().isArray()).isTrue();
    graph.on("GET", "/deeper", Reply.ok(nested(201)));
    assertThatThrownBy(() -> run(get("/deeper", false)))
        .isInstanceOf(NodeError.class)
        .hasMessage("Graph's answer is nested deeper than 200 levels");
  }

  @Test
  void aPageNestedTwoHundredLevelsIsReadAndOneMoreGoesToTheErrorOutput() throws Exception {
    // The page object is level 1; "value" holds the other levels.
    graph.on("GET", "/pages", Reply.ok("{\"value\":" + nested(199) + "}"));
    assertThat(run(get("/pages", true)).payload().path("count").asInt()).isEqualTo(1);
    graph.on("GET", "/morepages", Reply.ok("{\"value\":" + nested(200) + "}"));
    assertThatThrownBy(() -> run(get("/morepages", true)))
        .isInstanceOf(NodeError.class)
        .hasMessage("Graph's answer is nested deeper than 200 levels");
  }

  @Test
  void theMapperIsTheOneSharedByTheNodes() {
    assertThat(GraphClient.JSON.tokenStreamFactory().streamReadConstraints().getMaxNestingDepth())
        .isEqualTo(200);
    assertThat(Map.of("t", Json.TOO_DEEP_TEXT)).containsEntry("t", "nested deeper than 200 levels");
  }
}
