// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.ScheduledRun;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The waits between tries of a throttled call can be ended: a processing node waits with {@code
 * host.sleep}, a trigger with a wait its stop ends (never a plain {@code Thread.sleep}).
 */
class GraphClientsWaitTest {
  FakeGraph graph;

  @BeforeEach
  void start() throws Exception {
    graph = new FakeGraph();
    GraphClients.base = graph.base();
    GraphClients.sleeper = null; // the real waits
    DeltaPoller.immediate = false;
  }

  @AfterEach
  void stop() {
    graph.close();
    GraphClients.base = GraphClient.DEFAULT_BASE;
    GraphClients.sleeper = null;
    DeltaPoller.immediate = true;
  }

  static Reply throttled(String seconds) {
    return new Reply(
        429,
        "{\"error\":{\"code\":\"TooManyRequests\",\"message\":\"slow\"}}".getBytes(),
        Map.of("Retry-After", seconds));
  }

  @Test
  void aProcessingNodeWaitsWithHostSleep() throws Exception {
    var n = new java.util.concurrent.atomic.AtomicInteger();
    graph.on("GET", "/me", s -> n.incrementAndGet() == 1 ? throttled("7") : Reply.ok("{}"));
    var h = new TestHost<>(MsMailInTest.config("from-now", false));
    h.secrets.put("conn", "tok");
    GraphClients.of(h, "conn").get("/me", null);
    assertThat(h.sleeps).containsExactly(Duration.ofSeconds(7));
  }

  @Test
  void aTriggerStoppedDuringAWaitEndsAtOnceAndIsNotFailed() throws Exception {
    graph.on("GET", "/me/mailFolders/inbox/messages/delta", throttled("60"));
    var h = new TestHost<>(MsMailInTest.config("from-now", false));
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    var node = new MsMailIn();
    node.start(h);
    Thread poll =
        Thread.ofVirtual()
            .start(() -> h.tick.accept(new ScheduledRun(Instant.now(), Instant.now())));
    // The poll is waiting 60 s before trying again.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (h.logLines.stream().noneMatch(l -> l.contains("waiting 60 s"))
        && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertThat(h.logLines).anyMatch(l -> l.contains("waiting 60 s"));
    long stopAt = System.nanoTime();
    node.stop(h);
    assertThat(poll.join(Duration.ofSeconds(30))).as("the poll ended").isTrue();
    assertThat(Duration.ofNanos(System.nanoTime() - stopAt)).isLessThan(Duration.ofSeconds(30));
    assertThat(h.failures).isEmpty();
    assertThat(h.logLines).noneMatch(l -> l.startsWith("warn: ") || l.startsWith("error: "));
  }

  /**
   * The poll at start (a tick due at once; on a server, on a thread of its own): a stop interrupts
   * it in the middle of its Graph call, and it saves, sends and reports nothing afterwards.
   */
  @Test
  void aStopEndsThePollAtStartPartWayAndItSavesNothing() throws Exception {
    var answer = new java.util.concurrent.CountDownLatch(1);
    var asked = new java.util.concurrent.CountDownLatch(1);
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s -> {
          asked.countDown();
          try {
            answer.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return Reply.ok(
              "{\"value\":[{\"id\":\"a\"}],\"@odata.deltaLink\":\""
                  + graph.base()
                  + "/me/mailFolders/inbox/messages/delta?$deltatoken=1\"}");
        });
    DeltaPoller.immediate = true;
    var h = new TestHost<>(MsMailInTest.config("emit-existing", false));
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    var node = new MsMailIn();
    node.start(h);
    assertThat(asked.await(5, TimeUnit.SECONDS)).isTrue(); // the poll at start is under way
    node.stop(h);
    Thread.sleep(300);
    answer.countDown(); // Graph answers after the stop
    Thread.sleep(500);
    assertThat(h.emitted).isEmpty();
    assertThat(h.contexts.getOrDefault(com.modcron.node.Context.Level.NODE, Map.of()))
        .doesNotContainKey(DeltaPoller.STATE_KEY);
    assertThat(h.failures).isEmpty();
    assertThat(h.logLines).noneMatch(l -> l.startsWith("warn: ") || l.startsWith("error: "));
  }
}
