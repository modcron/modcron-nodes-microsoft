// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.engine.Engine;
import com.modcron.engine.NodeTypeInfo;
import com.modcron.node.AlreadyBeingTriggered;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.ScheduledRun;
import com.modcron.node.TriggerNode;
import com.modcron.node.Triggerable;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

/** The delta pollers, triggered by hand: one poll now, through the same path as a tick. */
class TriggerByHandTest {
  FakeGraph graph;

  /** When set, the mailbox answers this instead. */
  volatile Reply failure;

  @BeforeEach
  void start() throws Exception {
    graph = new FakeGraph();
    GraphClients.base = graph.base();
    GraphClients.sleeper = millis -> {};
    DeltaPoller.immediate = false;
  }

  @AfterEach
  void stop() {
    graph.close();
    GraphClients.base = GraphClient.DEFAULT_BASE;
    GraphClients.sleeper = null;
    DeltaPoller.immediate = true;
  }

  static <C extends Record> TestHost<C> host(C config) {
    var h = new TestHost<>(config);
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    return h;
  }

  static void tick(TestHost<?> h) {
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
  }

  static tools.jackson.databind.JsonNode place(TestHost<?> h) {
    return h.context(com.modcron.node.Context.Level.NODE).get(DeltaPoller.STATE_KEY);
  }

  String delta(String suffix) {
    return graph.base() + "/me/mailFolders/inbox/messages/delta?" + suffix;
  }

  List<String> ids(TestHost<?> h) {
    return h.emitted.stream().map(e -> ((Message) e[1]).payload().path("id").asString()).toList();
  }

  void mailbox() {
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s ->
            failure != null
                ? failure
                : s.params().containsKey("$deltatoken")
                    ? Reply.ok(
                        "{\"value\":[{\"id\":\"new\"}],\"@odata.deltaLink\":\""
                            + delta("$deltatoken=d2")
                            + "\"}")
                    : Reply.ok(
                        "{\"value\":[{\"id\":\"a\"},{\"id\":\"b\"}],\"@odata.deltaLink\":\""
                            + delta("$deltatoken=d1")
                            + "\"}"));
  }

  @Test
  void mailInPollsOnceNowAndKeepsItsPlaceAsATickWould() throws Exception {
    mailbox();
    var node = new MsMailIn();
    var h = host(new MsMailIn.Config("conn", "me", "inbox", 60, "emit-existing", false, null));
    node.start(h);
    node.trigger(h, null);
    assertThat(ids(h)).containsExactly("a", "b");
    assertThat(place(h).path("link").asString()).endsWith("d1");
    // The next poll, a tick or by hand, goes on from the saved place.
    node.trigger(h, null);
    assertThat(ids(h)).containsExactly("a", "b", "new");
    tick(h);
    assertThat(place(h).path("link").asString()).endsWith("d2");
    assertThat(graph.requests("GET", "/me/mailFolders/inbox/messages/delta")).hasSize(3);
    assertThat(h.failures).isEmpty();
  }

  /** Polled by hand while the flow is backed up: the caller is told, and the alarm is raised. */
  @Test
  void aBackedUpFlowFailsAPollByHandInWords() throws Exception {
    mailbox();
    var node = new MsMailIn();
    var h = host(new MsMailIn.Config("conn", "me", "inbox", 60, "emit-existing", false, null));
    node.start(h);
    h.backedUp = "the inbox of Output out is closed for want of memory";
    assertThatThrownBy(() -> node.trigger(h, null))
        .isInstanceOf(NodeError.class)
        .hasMessage("The server has no room for this now: the inbox of Output out is closed for want of memory");
    assertThat(h.alarm).startsWith("Polling Microsoft Graph was refused room")
        .contains("(the inbox of Output out");
    h.backedUp = null;
    node.trigger(h, null);
    assertThat(ids(h)).containsExactly("a", "b");
    assertThat(h.alarm).isNull();
    assertThat(h.failures).isEmpty();
  }

  @Test
  void aPayloadIsRefused() {
    mailbox();
    var node = new MsMailIn();
    var h = host(new MsMailIn.Config("conn", "me", "inbox", 60, "emit-existing", false, null));
    node.start(h);
    assertThatThrownBy(() -> node.trigger(h, JsonNodeFactory.instance.objectNode()))
        .isInstanceOf(NodeError.class)
        .hasMessage("This trigger takes no payload");
    assertThat(graph.seen).isEmpty();
  }

  @Test
  void aPollAlreadyRunningRefusesTheTriggerByHand() throws Exception {
    CountDownLatch inPoll = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s -> {
          inPoll.countDown();
          try {
            release.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return Reply.ok(
              "{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=d1") + "\"}");
        });
    var node = new MsMailIn();
    var h = host(new MsMailIn.Config("conn", "me", "inbox", 60, "from-now", false, null));
    node.start(h);
    var scheduled = CompletableFuture.runAsync(() -> tick(h));
    assertThat(inPoll.await(10, TimeUnit.SECONDS)).isTrue();
    assertThatThrownBy(() -> node.trigger(h, null))
        .isInstanceOf(AlreadyBeingTriggered.class)
        .hasMessage("It is already being triggered");
    release.countDown();
    scheduled.get(10, TimeUnit.SECONDS);
    node.trigger(h, null); // free again
  }

  @Test
  void aFailedPollIsTheCallersNotACrashAndKeepsThePlace() throws Exception {
    mailbox();
    var node = new MsMailIn();
    var h = host(new MsMailIn.Config("conn", "me", "inbox", 60, "emit-existing", false, null));
    node.start(h);
    node.trigger(h, null);
    var place = place(h).deepCopy();

    failure = Reply.error(500, "boom", "oops");
    assertThatThrownBy(() -> node.trigger(h, null))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining("500");
    assertThat(place(h)).isEqualTo(place);

    // Even an error that would stop a tick (403) is only reported: the next tick deals with it.
    failure = Reply.error(403, "ErrorAccessDenied", "Access is denied.");
    assertThatThrownBy(() -> node.trigger(h, null))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining("403");
    assertThat(h.failures).isEmpty();
    assertThat(h.registrationClosed).isFalse();
    assertThat(place(h)).isEqualTo(place);
    assertThat(h.logLines).anyMatch(l -> l.contains("triggered by hand"));
  }

  @Test
  void aStoppedTriggerIsNotPolled() throws Exception {
    var node = new MsMailIn();
    var h = host(new MsMailIn.Config("conn", "me", "inbox", 60, "from-now", false, null));
    node.start(h);
    node.stop(h);
    assertThatThrownBy(() -> node.trigger(h, null)).isInstanceOf(NodeError.class);
  }

  /** Each of the five: polls its own delta now, refuses a payload, and reports Graph's error. */
  @Test
  void everyDeltaPollerCanBeTriggeredByHand() throws Exception {
    check(new MsMailIn(), new MsMailIn.Config("conn", "me", "inbox", 60, "from-now", false, null));
    check(
        new MsCalendarIn(),
        new MsCalendarIn.Config("conn", "me", null, 1, 30, 60, "from-now", false));
    check(
        new MsContactsIn(),
        new MsContactsIn.Config("conn", "me", "contacts", 60, "from-now", false));
    check(
        new MsFilesIn(),
        new MsFilesIn.Config("conn", "me", null, "/Docs", false, 60, "from-now", false));
    check(new MsTodoIn(), new MsTodoIn.Config("conn", "l1", 60, "from-now", false));
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  <C extends Record> void check(TriggerNode<C> node, C config) throws Exception {
    String name = node.getClass().getSimpleName();
    assertThat(node).as(name).isInstanceOf(Triggerable.class);
    Triggerable<C> t = (Triggerable<C>) node;
    var h = host(config);
    node.start(h);
    int before = graph.seen.size();
    assertThatThrownBy(() -> t.trigger(h, JsonNodeFactory.instance.numberNode(1)))
        .as(name)
        .hasMessage("This trigger takes no payload");
    assertThat(graph.seen).as(name).hasSize(before);
    // The fake has no route for it: Graph's 404 reaches the caller; the trigger is not failed.
    assertThatThrownBy(() -> t.trigger(h, null)).as(name).isInstanceOf(NodeError.class);
    assertThat(graph.seen.size()).as(name).isGreaterThan(before);
    assertThat(h.failures).as(name).isEmpty();
    node.stop(h);
  }

  @Test
  void theCatalogueSaysTheyCanBeTriggeredByHand() {
    Engine engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(
                Microsoft365.class,
                MsMailIn.class,
                MsCalendarIn.class,
                MsContactsIn.class,
                MsFilesIn.class,
                MsTodoIn.class,
                MsMail.class)
            .build();
    engine.start();
    try {
      List<NodeTypeInfo> types = engine.monitor().nodeTypes();
      assertThat(types)
          .filteredOn(i -> i.id().endsWith("-in"))
          .hasSize(5)
          .allMatch(NodeTypeInfo::triggerable)
          .allMatch(i -> i.description().contains("Can be triggered by hand: runs one poll now"));
      assertThat(types)
          .filteredOn(i -> i.id().equals("ms-mail"))
          .noneMatch(NodeTypeInfo::triggerable);
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }
}
