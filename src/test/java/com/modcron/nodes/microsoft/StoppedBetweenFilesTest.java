// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.LogQuery;
import com.modcron.engine.ShutdownMode;
import com.modcron.engine.configuration.Connection;
import com.modcron.engine.configuration.EngineSettings;
import com.modcron.engine.configuration.Flow;
import com.modcron.engine.configuration.Node;
import com.modcron.engine.spi.InMemoryConfigurationRepository;
import com.modcron.engine.spi.InMemoryContextRepository;
import com.modcron.engine.spi.InMemoryInboxRepository;
import com.modcron.node.Context;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.WaitCancelled;
import com.modcron.node.Triggerable;
import com.modcron.testing.TestServices;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import com.modcron.testing.NodeHarness;
import java.nio.charset.StandardCharsets;
import com.modcron.node.NodeError;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/**
 * Guards against files added to a draft twice: a stop or a deploy that falls in the node's wait
 * between two files puts the message back into the inbox, and the node, handling it again from the
 * start, once added the first files a second time.
 */
class StoppedBetweenFilesTest {
  private static final Map<String, BlockingQueue<Message>> SEEN = new ConcurrentHashMap<>();

  /** What happens as the node is about to wait, before the engine's own wait begins; null: nothing. */
  private static volatile Consumer<NodeHost<?>> beforeTheWait;

  /** The threads of the handlers that are about to wait; their next park is the engine's wait. */
  private static final Set<Thread> WAITING = ConcurrentHashMap.newKeySet();

  private static BlockingQueue<Message> seen(String node) {
    return SEEN.computeIfAbsent(node, k -> new LinkedBlockingQueue<>());
  }

  /** The node as it is, on a host whose waits a test sees coming. */
  @NodeType(id = "ms-mail-cut", name = "Microsoft Mail", category = "microsoft")
  public static class Cut extends MsMail {
    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
      return super.onMessage(in, watched(host));
    }

    @SuppressWarnings("unchecked")
    private static NodeHost<Config> watched(NodeHost<Config> host) {
      return (NodeHost<Config>)
          Proxy.newProxyInstance(
              Cut.class.getClassLoader(),
              new Class<?>[] {NodeHost.class},
              (proxy, method, args) -> {
                if (method.getName().equals("sleep")) {
                  Consumer<NodeHost<?>> first = beforeTheWait;
                  if (first != null) {
                    beforeTheWait = null;
                    first.accept(host);
                  }
                  WAITING.add(Thread.currentThread());
                }
                try {
                  return method.invoke(host, args);
                } catch (InvocationTargetException e) {
                  throw e.getCause();
                }
              });
    }
  }

  @NodeType(id = "t-manual", name = "Manual")
  public static class Manual implements TriggerNode<Manual.Config>, Triggerable<Manual.Config> {
    public record Config(String note) {}

    @Override
    public void start(TriggerHost<Config> host) {}

    @Override
    public void trigger(TriggerHost<Config> host, JsonNode payload) {
      Message m = host.newMessage(payload);
      for (int i = 1; i <= payload.path("files").asInt(); i++) {
        m = m.withAttachment(i + payload.path("name").asString(".txt"), "text/plain", ("file " + i).getBytes(StandardCharsets.UTF_8));
      }
      host.emit("out", m);
    }
  }

  @NodeType(id = "t-collect", name = "Collect", outputs = {})
  public static class Collect implements ProcessNode<Collect.Config> {
    public record Config(String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      seen(host.node().id()).add(in);
      return Outputs.none();
    }
  }

  /** A clock a test moves by hand. */
  private static final class HandClock extends Clock {
    private volatile Instant now = Instant.parse("2026-01-05T10:00:00Z");

    void pass(Duration d) {
      now = now.plus(d);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }

  private final InMemoryConfigurationRepository configurations = new InMemoryConfigurationRepository();
  private final InMemoryInboxRepository inboxes = new InMemoryInboxRepository();
  private final InMemoryContextRepository contexts = new InMemoryContextRepository();
  private final HandClock clock = new HandClock();
  private FakeGraph graph;

  private String realBase;
  private TestServices services;
  private Engine engine;

  @BeforeEach
  void up() throws Exception {
    SEEN.clear();
    WAITING.clear();
    beforeTheWait = null;
    graph = new FakeGraph();
    realBase = GraphClients.base;
    GraphClients.base = graph.base();
    services = new TestServices().service("m365", new Microsoft365("t", "c", "s", List.of())).accessToken("m365", "token");
    engine = server();
    services.putInto(engine);
  }

  @AfterEach
  void down() {
    // not close(): it would drain, and a message a test leaves waiting holds that up for a minute
    engine.shutdown(ShutdownMode.SOFT, Duration.ZERO);
    graph.close();
    GraphClients.base = realBase;
  }

  private Engine server() {
    Engine e =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(Cut.class, Manual.class, Collect.class, Microsoft365.class)
            .configurationRepository(configurations)
            .inboxRepository(inboxes)
            .contextRepository(contexts)
            .serviceCredentials(services.credentials())
            .clock(clock)
            .build();
    e.start();
    return e;
  }

  private static Node node(String id, String type, String config) {
    return new Node(id, null, id, type, FakeGraph.J.readTree(config.replace('\'', '"')), null, null);
  }

  private static Connection wire(String from, String output, String to) {
    return new Connection(from + "-" + output, new Connection.From(from, output), new Connection.To(to));
  }

  private void deploy(String config) {
    deploy(config, 1, "err");
  }

  /** @param errorsTo the node the error output goes to: "err", or "p" for a loop that tries again */
  private void deploy(String config, int workers, String errorsTo) {
    EngineSettings settings =
        new EngineSettings(null, 1, null, null, null, workers, null, null, null, null);
    String namespace = engine.configure().draft().configuration().namespaces().getFirst().id();
    engine
        .configure()
        .putFlow(
            new Flow(
                "f", namespace, "f", "",
                List.of(
                    node("m", "t-manual", "{}"),
                    new Node("p", null, "p", "ms-mail-cut", node("p", "ms-mail-cut", config).config(), settings, null),
                    node("got", "t-collect", "{}"),
                    node("err", "t-collect", "{}")),
                List.of(wire("m", "out", "p"), wire("p", "out", "got"), wire("p", "error", errorsTo)),
                List.of()));
    engine.configure().deploy("test");
  }

  private void send() {
    send(files(4));
  }

  private void send(String payload) {
    String namespace = engine.configure().draft().configuration().namespaces().getFirst().id();
    engine.operate().trigger(namespace, "m", FakeGraph.J.readTree(payload), null, null);
  }

  /** Until a handler is in the engine's wait: a cut before it is another case. */
  private void awaitTheWait() throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < end) {
      if (WAITING.stream()
          .map(Thread::getState)
          .anyMatch(s -> s == Thread.State.WAITING || s == Thread.State.TIMED_WAITING)) {
        return;
      }
      Thread.sleep(5);
    }
    throw new AssertionError("The node never waited; error output: " + seen("err"));
  }

  private void stopAndStart() {
    engine.shutdown(ShutdownMode.SOFT, Duration.ZERO);
    engine = server();
  }

  private Map<String, JsonNode> kept() {
    return engine.operate().context(Context.Level.NODE, "p");
  }

  private static final String PATH = "/me/messages/m1/attachments";

  private static final String CONFIG = "{'service':'m365','operation':'add-attachment','messageId':'m1'}";

  private static final String CHANGED = CONFIG.replace("}", ",'resultPath':'payload.other'}");

  private static String files(int count) {
    return "{\"files\":" + count + "}";
  }

  /** Every file is taken, but the request with this number (from 1) is told once to wait. */
  private void waitsAtRequest(int number) {
    AtomicInteger asked = new AtomicInteger();
    graph.on(
        "POST",
        PATH,
        s ->
            asked.incrementAndGet() == number
                ? new FakeGraph.Reply(429, new byte[0], Map.of("Retry-After", "50"))
                : FakeGraph.Reply.json(201, "{\"id\":\"a" + asked.get() + "\"}"));
  }

  /** The requests, as they arrived: the refused one too. */
  private int sends() {
    return graph.requests("POST", PATH).size();
  }

  @ParameterizedTest
  @ValueSource(strings = {"deploy", "stop"})
  void filesThatWereAddedAreNotAddedAgainAndTheErrorSaysWhichWere(String cut) throws Exception {
    waitsAtRequest(3);
    deploy(CONFIG);
    send();
    awaitTheWait();
    assertThat(sends()).isEqualTo(3);
    if (cut.equals("deploy")) {
      deploy(CHANGED);
    } else {
      stopAndStart();
    }
    Message err = seen("err").poll(30, TimeUnit.SECONDS);
    assertThat(err).as("the message leaves by the error output; sent on: " + seen("got")).isNotNull();
    assertThat(err.error().what())
        .isEqualTo(
            "The node was stopped or changed, or it crashed, while it added files to the draft: 2 of 4 files were"
                + " added. Files 3 and 4 were not added, and nothing was added again. If the server was killed or"
                + " the node crashed, more may have been added than counted: look at the draft first. To complete"
                + " it, add only the rest of the files.");
    assertThat(sends()).as("nothing was added again").isEqualTo(3);
    assertThat(seen("got")).isEmpty();
    assertThat(kept()).isEmpty();
  }

  @Test
  void oneFileAddedAndOneLeftAreSaidAsOne() throws Exception {
    waitsAtRequest(2);
    deploy(CONFIG);
    send(files(2));
    awaitTheWait();
    stopAndStart();
    assertThat(seen("err").poll(30, TimeUnit.SECONDS).error().what())
        .contains("1 of 2 files was added. File 2 was not added, and nothing");
  }

  @Test
  void moreThanTwoFilesLeftAreSaidAsARange() throws Exception {
    waitsAtRequest(3);
    deploy(CONFIG);
    send(files(5));
    awaitTheWait();
    stopAndStart();
    assertThat(seen("err").poll(30, TimeUnit.SECONDS).error().what()).contains("Files 3 to 5 were not added");
  }

  @Test
  void aServiceThatIsSignedOutAfterAStopDoesNotHideWhatWasAdded() throws Exception {
    waitsAtRequest(3);
    deploy(CONFIG);
    send();
    awaitTheWait();
    services.accessTokenNeedsSigningIn("m365");
    stopAndStart();
    assertThat(seen("err").poll(30, TimeUnit.SECONDS).error().what()).contains("2 of 4 files were added");
  }

  @Test
  void aCrashBetweenTwoFilesThatTheEngineRetriesAddsNothingAgain() throws Exception {
    waitsAtRequest(3);
    beforeTheWait =
        host -> {
          throw new IllegalStateException("a crash between two requests");
        };
    deploy(CONFIG);
    send();
    Message err = seen("err").poll(30, TimeUnit.SECONDS);
    assertThat(err).as("sent on: " + seen("got")).isNotNull();
    assertThat(beforeTheWait).as("the crash happened").isNull();
    assertThat(err.error().what()).contains("or it crashed").contains("2 of 4 files were added");
    assertThat(sends()).isEqualTo(3);
    assertThat(kept()).isEmpty();
  }

  @Test
  void aStopThatCameBeforeTheWaitAddsNothingAgainAndTheNodeLogSaysHowMuchWasAdded() throws Exception {
    waitsAtRequest(3);
    AtomicReference<Thread> stop = new AtomicReference<>();
    beforeTheWait =
        host -> {
          stop.set(Thread.ofVirtual().start(() -> deploy(CHANGED)));
          untilTheStopHasBegun(host);
        };
    deploy(CONFIG);
    send();
    assertThat(seen("err").poll(30, TimeUnit.SECONDS)).as("sent on: " + seen("got")).isNotNull();
    stop.get().join();
    assertThat(sends()).as("nothing was added again").isEqualTo(3);
    assertThat(engine.operate().log(new LogQuery(null, null, null, "p", null, 100, null)))
        .anyMatch(l -> l.text().contains("2 of 4 files were added") && l.text().endsWith(" so far"));
  }

  /** Asks the engine, on the handler's own thread, until it refuses as the node is being stopped. */
  private static void untilTheStopHasBegun(NodeHost<?> host) {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < end) {
      try {
        host.take("no such message");
        Thread.sleep(5);
      } catch (WaitCancelled stopping) {
        return;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  @Test
  void aFirstFileThatWaitsIsAddedAfterADeployAsNothingWasAdded() throws Exception {
    waitsAtRequest(1);
    deploy(CONFIG);
    send();
    awaitTheWait();
    deploy(CHANGED); // not a stop: the second engine of this test does not have the first one's attachments
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).as("error output: " + seen("err")).isNotNull();
    assertThat(sends()).as("the refused one and the four").isEqualTo(5);
  }

  @Test
  void aMessageALoopSendsBackAfterAResetIsAddedAgainFromTheStart() throws Exception {
    // a reset leaves what was sent kept; the loop's delivery has a new id, so it is not taken for the cut one
    waitsAtRequest(3);
    deploy(CONFIG, 1, "p");
    send();
    awaitTheWait();
    engine.operate().perform("test", "p", "reset", null);
    Message got = seen("got").poll(30, TimeUnit.SECONDS);
    assertThat(got).isNotNull();
    // a refusal would go round the loop once more and end in the same number of sends
    assertThat(got.error() == null ? "" : got.error().what()).doesNotContain("files were added");
    assertThat(sends()).as("the three, and all four as the loop asked").isEqualTo(7);
  }

  @Test
  void theEndOfOneMessageLeavesWhatIsKeptOfAnother() throws Exception {
    waitsAtRequest(3);
    deploy(CONFIG, 2, "err");
    send();
    awaitTheWait();
    send();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).as("the second message").isNotNull();
    assertThat(kept()).as("the first still waits").hasSize(1);
  }

  @Test
  void whatWasAddedIsStillKnownAfterAStopOfMoreThanTheTimeItIsKept() throws Exception {
    waitsAtRequest(3);
    deploy(CONFIG);
    send();
    awaitTheWait();
    clock.pass(AddedSoFar.KEPT.plusDays(1));
    stopAndStart();
    // the words count: without them the message would leave here too, as its files are not in this engine
    assertThat(seen("err").poll(30, TimeUnit.SECONDS).error().what()).contains("2 of 4 files were added");
    assertThat(sends()).isEqualTo(3);
  }

  @Test
  void whatIsKeptOfAMessageThatNeverCameBackIsLetGoAfterTheTimeItIsKept() throws Exception {
    waitsAtRequest(3);
    deploy(CONFIG);
    send();
    awaitTheWait();
    engine.operate().perform("test", "p", "reset", null); // the message leaves by the error output
    assertThat(seen("err").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(kept()).hasSize(1);
    clock.pass(AddedSoFar.KEPT.plusDays(1));
    send();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(kept()).isEmpty();
  }

  @Test
  void aFileThatFailsAfterOthersSaysHowManyWereAddedAndLeavesNothingKept() throws Exception {
    AtomicInteger asked = new AtomicInteger();
    graph.on("POST", PATH, s -> asked.incrementAndGet() < 3
        ? FakeGraph.Reply.json(201, "{\"id\":\"a\"}") : FakeGraph.Reply.error(400, "ErrorInvalid", "not this one."));
    deploy(CONFIG);
    send();
    assertThat(seen("err").poll(30, TimeUnit.SECONDS).error().what())
        .startsWith("2 of 4 files were added to the draft; file 3 (3.txt) failed: ")
        .contains("not this one")
        .doesNotContain("..")
        .endsWith(". File 4 was not tried");
    assertThat(kept()).isEmpty();
    asked.set(1); // the second of the next message is then refused
    send(files(5));
    assertThat(seen("err").poll(30, TimeUnit.SECONDS).error().what())
        .startsWith("1 of 5 files was added to the draft; file 2 (2.txt) failed: ")
        .endsWith(". Files 3 to 5 were not tried");
    asked.set(1);
    send("{\"files\":2,\"name\":\"a\\nb.txt\"}");
    assertThat(seen("err").poll(30, TimeUnit.SECONDS).error().what())
        .contains("file 2 (2a b.txt) failed: ")
        .doesNotContain("\n")
        .doesNotContain("not tried");
  }

  @Test
  void aMessageThatIsAddedWholeLeavesNothingKept() throws Exception {
    waitsAtRequest(0);
    deploy(CONFIG);
    send();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).as("error output: " + seen("err")).isNotNull();
    assertThat(sends()).isEqualTo(4);
    assertThat(kept()).isEmpty();
  }

  @Test
  void aFullContextIsSaidAndAllFilesAreAddedAllTheSame() {
    waitsAtRequest(0);
    try (NodeHarness h =
        NodeHarness.of(MsMail.class)
            .config(Map.of("service", "m365", "operation", "add-attachment", "messageId", "m1"))
            .service("m365", new Microsoft365("t", "c", "s", List.of()))
            .accessToken("m365", "token")
            .contextBytes(1)
            .start()) {
      h.send(TestMessage.of("{}").withAttachment("a.txt", "text/plain", new byte[1]).withAttachment("b.txt", "text/plain", new byte[1]));
      h.next("out");
      assertThat(sends()).isEqualTo(2);
      assertThat(h.log()).anyMatch(l -> l.contains("that 1 of 2 files were added could not be remembered"));
    }
  }
}
