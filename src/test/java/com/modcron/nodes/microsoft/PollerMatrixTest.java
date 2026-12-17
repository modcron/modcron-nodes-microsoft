// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.NodeReport;
import com.modcron.node.Context;
import com.modcron.node.NodeStatus;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The error matrix of the Graph delta pollers in a real engine (NodeHarness): an error on the saved
 * delta link or the start path, seven polls, then the fake heals and a new item is waiting.
 * Time is the harness's clock; one fake serves every case, told
 * apart by its access token, so the cases run at once.
 */
class PollerMatrixTest {

  record Trig(String name, Class<?> type, Map<String, Object> config, String path) {}

  /** {@link MsMailIn} whose ticks are given again while the poll at start still runs. */
  @com.modcron.node.NodeType(id = "t-ms-mail-in", name = "t", category = "triggers")
  public static class TMsMailIn extends MsMailIn {
    @Override
    public void start(com.modcron.node.TriggerHost<MsMailIn.Config> host) {
      super.start(PollTicks.patient(host));
    }
  }

  /** {@link MsCalendarIn} whose ticks are given again while the poll at start still runs. */
  @com.modcron.node.NodeType(id = "t-ms-calendar-in", name = "t", category = "triggers")
  public static class TMsCalendarIn extends MsCalendarIn {
    @Override
    public void start(com.modcron.node.TriggerHost<MsCalendarIn.Config> host) {
      super.start(PollTicks.patient(host));
    }
  }

  /** {@link MsContactsIn} whose ticks are given again while the poll at start still runs. */
  @com.modcron.node.NodeType(id = "t-ms-contacts-in", name = "t", category = "triggers")
  public static class TMsContactsIn extends MsContactsIn {
    @Override
    public void start(com.modcron.node.TriggerHost<MsContactsIn.Config> host) {
      super.start(PollTicks.patient(host));
    }
  }

  /** {@link MsTodoIn} whose ticks are given again while the poll at start still runs. */
  @com.modcron.node.NodeType(id = "t-ms-todo-in", name = "t", category = "triggers")
  public static class TMsTodoIn extends MsTodoIn {
    @Override
    public void start(com.modcron.node.TriggerHost<MsTodoIn.Config> host) {
      super.start(PollTicks.patient(host));
    }
  }

  /** {@link MsFilesIn} whose ticks are given again while the poll at start still runs. */
  @com.modcron.node.NodeType(id = "t-ms-files-in", name = "t", category = "triggers")
  public static class TMsFilesIn extends MsFilesIn {
    @Override
    public void start(com.modcron.node.TriggerHost<MsFilesIn.Config> host)
        throws com.modcron.node.NodeError {
      super.start(PollTicks.patient(host));
    }
  }

  static final Trig MAIL =
      new Trig(
          "ms-mail-in",
          TMsMailIn.class,
          Map.of("firstRun", "from-now"),
          "/me/mailFolders/inbox/messages/delta");
  static final Trig CAL =
      new Trig("ms-calendar-in", TMsCalendarIn.class, Map.of(), "/me/calendarView/delta");
  static final Trig CONTACTS =
      new Trig(
          "ms-contacts-in",
          TMsContactsIn.class,
          Map.of(),
          "/me/contactFolders/contacts/contacts/delta");
  static final Trig TODO =
      new Trig(
          "ms-todo-in", TMsTodoIn.class, Map.of("listId", "L1"), "/me/todo/lists/L1/tasks/delta");
  static final Trig FILES =
      new Trig("ms-files-in", TMsFilesIn.class, Map.of(), "/me/drive/root/delta");

  static final Instant T0 = Instant.parse("2026-12-03T00:00:00Z");
  static final Duration ADVANCE = Duration.ofSeconds(60);

  /** What a case must show. */
  enum Expect {
    /** Handled by the trigger (410): enabled throughout, the new item is sent. */
    HANDLED,
    /** Cannot reach Graph: enabled, no crash, the alarm raised; on recovery it ends, item sent. */
    OUTAGE,
    /** Stuck: fails (one crash) after 5 polls; when it clears, it recovers. */
    STUCK,
    /** One item can never be read: skipped visibly (the alarm names it), the next one sent. */
    SKIPPED,
    /**
     * May need signing in again (401, 403, not signed in): the alarm at once, failed after 5 polls
     * in a row (one crash in seven polls); when it clears, the alarm ends and the item is sent.
     */
    SIGN_IN,
    /** Disabled: nothing happens; after enabling, the item is sent. */
    DISABLED
  }

  record Case(
      Trig trig,
      String label,
      Expect expect,
      Function<FakeGraph.Seen, Reply> deltaError,
      Function<FakeGraph.Seen, Reply> startError,
      boolean tokenFails,
      boolean disable,
      List<String> sentAfter) {
    static Case delta(Trig t, String label, Expect e, Function<FakeGraph.Seen, Reply> err) {
      return new Case(t, label, e, err, null, false, false, List.of("new1"));
    }
  }

  /** Per access token: what the fake does now for that case (null: healthy). */
  record State(
      AtomicReference<Function<FakeGraph.Seen, Reply>> delta,
      AtomicReference<Function<FakeGraph.Seen, Reply>> start) {}

  static final Map<String, State> STATES = new ConcurrentHashMap<>();

  FakeGraph graph;

  @BeforeEach
  void fake() throws Exception {
    graph = new FakeGraph();
    GraphClients.base = graph.base();
    GraphClients.sleeper = ms -> {};
    for (Trig t : List.of(MAIL, CAL, CONTACTS, TODO, FILES)) {
      String link = graph.base() + t.path();
      graph.on(
          "GET",
          t.path(),
          s -> {
            State st = STATES.get(s.headers().getOrDefault("authorization", ""));
            boolean delta = s.params().containsKey("$deltatoken") || s.params().containsKey("next");
            if (!delta) {
              var f = st == null ? null : st.start().get();
              if (f != null) return f.apply(s);
              return Reply.ok(
                  "{\"value\":[{\"id\":\"old\"}],\"@odata.deltaLink\":\""
                      + link
                      + "?$deltatoken=1\"}");
            }
            var f = st == null ? null : st.delta().get();
            if (f != null) return f.apply(s);
            return "1".equals(s.params().get("$deltatoken"))
                ? Reply.ok(
                    "{\"value\":[{\"id\":\"new1\",\"file\":{}}],\"@odata.deltaLink\":\""
                        + link
                        + "?$deltatoken=2\"}")
                : Reply.ok("{\"value\":[],\"@odata.deltaLink\":\"" + link + "?$deltatoken=2\"}");
          });
    }
  }

  @AfterEach
  void restore() {
    graph.close();
    GraphClients.base = GraphClient.DEFAULT_BASE;
    GraphClients.sleeper = null;
    DeltaPoller.immediate = true;
  }

  record Outcome(
      Case c,
      NodeReport during,
      boolean alarmDuring,
      int emittedDuring,
      NodeReport after,
      boolean alarmAfter,
      List<String> emitted,
      List<String> lines) {
    String row() {
      return String.format(
          "RESULT %-15s %-34s | during: %s crashes=%d alarm=%s emitted=%d | after heal: %s"
              + " alarm=%s emitted=%s | %s",
          c.trig().name(),
          c.label(),
          during.status(),
          during.crashes(),
          alarmDuring,
          emittedDuring,
          after.status(),
          alarmAfter,
          emitted,
          String.join(" | ", lines));
    }
  }

  Outcome run(Case c, int n) throws Exception {
    String svc = "conn" + n;
    State st = new State(new AtomicReference<>(), new AtomicReference<>());
    STATES.put("Bearer tok" + n, st);
    try {
      Map<String, Object> config = new HashMap<>(c.trig().config());
      config.put("service", svc);
      var b =
          NodeHarness.of(c.trig().type())
              .config(config)
              .service(svc, new Microsoft365("common", "cid", null, null))
              .startingAt(T0)
              .accessToken(svc, "tok" + n);
      try (NodeHarness h = b.start()) {
        if (DeltaPoller.immediate) {
          h.advance(Duration.ZERO); // the poll at start: a tick due at once
          awaitPlace(h);
        }
        st.start().set(c.startError());
        st.delta().set(c.deltaError());
        if (c.tokenFails()) {
          h.accessTokenNeedsSigningIn(svc);
        }
        if (c.disable()) {
          h.disable();
        }
        boolean alarmDuring = false;
        for (int i = 0; i < 7; i++) {
          h.advance(ADVANCE);
          settle(h);
          alarmDuring |= h.alarm() != null;
        }
        NodeReport during = h.report();
        int emittedDuring = h.received("out").size();
        st.start().set(null);
        st.delta().set(null);
        if (c.tokenFails()) {
          h.accessToken(svc, "tok" + n);
        }
        if (c.disable()) {
          h.enable();
        }
        for (int i = 0; i < 3; i++) {
          h.advance(Duration.ofMinutes(15)); // past any back-off
          settle(h);
        }
        NodeReport after = h.report();
        List<String> out =
            h.received("out").stream().map(m -> m.payload().path("id").asString()).toList();
        List<String> lines =
            h.logLines().stream()
                .filter(l -> l.level().ordinal() >= 2)
                .map(l -> l.level() + " " + l.text())
                .distinct()
                .limit(8)
                .map(t -> t.length() > 400 ? t.substring(0, 400) : t)
                .toList();
        return new Outcome(
            c, during, alarmDuring, emittedDuring, after, h.alarm() != null, out, lines);
      }
    } finally {
      STATES.remove("Bearer tok" + n);
    }
  }

  /** Waits until the first run has saved a place. */
  static void awaitPlace(NodeHarness h) throws InterruptedException {
    long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (h.context(Context.Level.NODE).get(DeltaPoller.STATE_KEY) == null
        && System.nanoTime() < end) {
      Thread.sleep(20);
    }
    assertThat(h.context(Context.Level.NODE)).containsKey(DeltaPoller.STATE_KEY);
  }

  /** Lets a crash restart happen (1 s, then 2 s, on real time) before time moves on. */
  static void settle(NodeHarness h) throws InterruptedException {
    long crashes = h.report().crashes();
    Thread.sleep(50);
    PollTicks.awaitNoTickRunning(); // a tick may be given again while the poll at start finishes
    if (h.report().crashes() > crashes || h.report().status() == NodeStatus.SOFT_FAILED) {
      long end = System.nanoTime() + Duration.ofSeconds(6).toNanos();
      while (h.report().status() == NodeStatus.SOFT_FAILED && System.nanoTime() < end) {
        Thread.sleep(50);
      }
      Thread.sleep(200);
    }
  }

  static Function<FakeGraph.Seen, Reply> status(int code) {
    return s -> Reply.error(code, "Err" + code, "status " + code);
  }

  static List<Case> deltaCases() {
    Function<FakeGraph.Seen, Reply> drop =
        s -> {
          throw new RuntimeException("drop the connection");
        };
    String big = "x".repeat(11_000_000);
    // One mail over the cap on the delta link's page, then (next=2) the waiting mail; after that
    // round (token 2) nothing new.
    Function<FakeGraph.Seen, Reply> tooBig =
        s ->
            "2".equals(s.params().get("$deltatoken"))
                ? Reply.ok(
                    "{\"value\":[],\"@odata.deltaLink\":\""
                        + GraphClients.base
                        + MAIL.path()
                        + "?$deltatoken=2\"}")
                : s.params().containsKey("next")
                    ? Reply.ok(
                        "{\"value\":[{\"id\":\"new1\"}],\"@odata.deltaLink\":\""
                            + GraphClients.base
                            + MAIL.path()
                            + "?$deltatoken=2\"}")
                    : Reply.ok(
                        "{\"value\":[{\"id\":\"big\",\"body\":\""
                            + big
                            + "\"}],\"@odata.nextLink\":\""
                            + GraphClients.base
                            + MAIL.path()
                            + "?next=2\"}");
    Function<FakeGraph.Seen, Reply> notJson =
        s -> new Reply(200, "<html>proxy</html>".getBytes(), Map.of("Content-Type", "text/html"));
    Function<FakeGraph.Seen, Reply> noLinks = s -> Reply.ok("{\"value\":[]}");
    Function<FakeGraph.Seen, Reply> retry429 =
        s -> new Reply(429, "{}".getBytes(), Map.of("Retry-After", "1"));
    // Half-way: page 1 of a round comes with a next link; page 2 fails with 500.
    Function<FakeGraph.Seen, Reply> halfway =
        s ->
            s.params().containsKey("next")
                ? Reply.error(500, "Boom", "page 2 failed")
                : Reply.ok(
                    "{\"value\":[{\"id\":\"p1\"}],\"@odata.nextLink\":\""
                        + GraphClients.base
                        + MAIL.path()
                        + "?next=2\"}");
    List<Case> cases = new ArrayList<>();
    for (int code : new int[] {400, 404, 409}) {
      cases.add(Case.delta(MAIL, "delta link -> " + code, Expect.STUCK, status(code)));
    }
    cases.add(Case.delta(MAIL, "delta link -> 401", Expect.SIGN_IN, status(401)));
    cases.add(Case.delta(MAIL, "delta link -> 403", Expect.SIGN_IN, status(403)));
    cases.add(Case.delta(MAIL, "delta link -> 410", Expect.HANDLED, status(410)));
    for (int code : new int[] {429, 500, 501, 502, 503, 504}) {
      cases.add(Case.delta(MAIL, "delta link -> " + code, Expect.OUTAGE, status(code)));
    }
    cases.add(Case.delta(MAIL, "delta link -> 429 Retry-After 1", Expect.OUTAGE, retry429));
    cases.add(Case.delta(MAIL, "delta link -> connection dropped", Expect.OUTAGE, drop));
    cases.add(Case.delta(MAIL, "delta link -> 200 one item over 10 MB", Expect.SKIPPED, tooBig));
    cases.add(Case.delta(MAIL, "delta link -> 200 not JSON", Expect.OUTAGE, notJson));
    cases.add(Case.delta(MAIL, "delta link -> 200 no links", Expect.STUCK, noLinks));
    cases.add(
        new Case(
            MAIL,
            "page 2 of a round -> 500",
            Expect.OUTAGE,
            halfway,
            null,
            false,
            false,
            List.of("p1")));
    cases.add(
        new Case(
            MAIL,
            "token fails (signed out)",
            Expect.SIGN_IN,
            null,
            null,
            true,
            false,
            List.of("new1")));
    cases.add(
        new Case(
            MAIL,
            "disabled while mail arrives",
            Expect.DISABLED,
            null,
            null,
            false,
            true,
            List.of("new1")));
    for (Trig t : List.of(CAL, CONTACTS, TODO, FILES)) {
      cases.add(Case.delta(t, "delta link -> 404", Expect.STUCK, status(404)));
      cases.add(Case.delta(t, "delta link -> 410", Expect.HANDLED, status(410)));
      cases.add(Case.delta(t, "delta link -> 500", Expect.OUTAGE, status(500)));
      cases.add(Case.delta(t, "delta link -> 503", Expect.OUTAGE, status(503)));
      cases.add(Case.delta(t, "delta link -> 403", Expect.SIGN_IN, status(403)));
    }
    return cases;
  }

  @Test
  void everyErrorShowsAndEveryClearedErrorRecovers() throws Exception {
    List<Case> cases = deltaCases();
    String only = System.getProperty("matrix.only");
    if (only != null) {
      cases.removeIf(x -> !(x.trig().name() + " " + x.label()).contains(only));
    }
    List<Outcome> outcomes = runAll(cases);
    for (Outcome o : outcomes) {
      check(o);
    }
  }

  /**
   * The start path failing: the first run is made by the first tick here (NodeHarness refuses a
   * trigger that fails before its start returns, which the poll at start can race).
   */
  @Test
  void aFailingStartPathShowsAndRecovers() throws Exception {
    DeltaPoller.immediate = false;
    List<Case> cases = new ArrayList<>();
    for (Trig t : List.of(MAIL, CAL, CONTACTS, TODO, FILES)) {
      cases.add(
          new Case(
              t,
              "start path 403",
              Expect.SIGN_IN,
              null,
              status(403),
              false,
              false,
              List.of("new1")));
      cases.add(
          new Case(
              t,
              "start path 500, then OK",
              Expect.OUTAGE,
              null,
              status(500),
              false,
              false,
              // The first run is made once Graph answers; new1 comes after it.
              List.of("new1")));
    }
    List<Outcome> outcomes = runAll(cases);
    for (Outcome o : outcomes) {
      check(o);
    }
  }

  List<Outcome> runAll(List<Case> cases) throws Exception {
    var pool = Executors.newFixedThreadPool(16);
    List<Future<Outcome>> fs = new ArrayList<>();
    for (int i = 0; i < cases.size(); i++) {
      int n = i;
      fs.add(pool.submit(() -> run(cases.get(n), n)));
    }
    List<Outcome> outcomes = new ArrayList<>();
    for (var f : fs) {
      outcomes.add(f.get());
    }
    pool.shutdown();
    String table = outcomes.stream().map(Outcome::row).collect(Collectors.joining("\n"));
    System.out.println(table);
    java.nio.file.Files.writeString(
        java.nio.file.Path.of("target", "poller-matrix-microsoft.txt"),
        table + "\n",
        java.nio.file.StandardOpenOption.CREATE,
        java.nio.file.StandardOpenOption.APPEND);
    return outcomes;
  }

  static void check(Outcome o) {
    String what = o.row();
    NodeReport d = o.during();
    NodeReport a = o.after();
    switch (o.c().expect()) {
      case HANDLED -> {
        assertThat(d.crashes()).as(what).isZero();
        assertThat(o.alarmDuring()).as(what).isFalse();
        assertThat(a.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(o.emitted()).as(what).contains("new1");
      }
      case OUTAGE -> {
        assertThat(d.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(d.crashes()).as(what).isZero();
        assertThat(o.alarmDuring()).as(what).isTrue();
        // Nothing new while it lasts (page 2: page 1's item was sent before the failure).
        assertThat(o.emitted().subList(0, o.emittedDuring())).as(what).doesNotContain("new1");
        assertThat(a.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(o.alarmAfter()).as(what).isFalse();
        assertThat(o.emitted()).as(what).containsExactlyElementsOf(o.c().sentAfter());
      }
      case STUCK -> {
        assertThat(d.crashes()).as(what).isEqualTo(1);
        assertThat(o.alarmDuring()).as(what).isTrue(); // a stuck poll raises the alarm too
        assertThat(a.crashes()).as(what).isEqualTo(1);
        assertThat(o.emitted()).as(what).containsAll(o.c().sentAfter());
        assertThat(o.lines()).as(what).anyMatch(l -> l.contains("5 polls in a row"));
        // It polls again and fails no more. The engine shows SOFT_FAILED until the trigger next
        // emits (page 2: its item was sent before the crash): an engine matter.
      }
      case SKIPPED -> {
        // Only one item over 10 MB, which can never be read: skipped, named on the alarm, and the
        // item behind it is sent; the trigger stays enabled.
        assertThat(d.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(d.crashes()).as(what).isZero();
        assertThat(o.alarmDuring()).as(what).isTrue();
        assertThat(o.emitted()).as(what).containsExactly("new1");
        assertThat(o.lines()).as(what).anyMatch(l -> l.contains("Skipped the item big"));
        assertThat(a.status()).as(what).isEqualTo(NodeStatus.ENABLED);
      }
      case SIGN_IN -> {
        assertThat(d.status()).as(what).isNotEqualTo(NodeStatus.HARD_FAILED);
        // A lasting 401/403: the alarm at once, failed after 5 polls in a row (one crash in 7).
        assertThat(d.crashes()).as(what).isEqualTo(1);
        assertThat(o.lines()).as(what).anyMatch(l -> l.contains("5 polls in a row"));
        assertThat(o.alarmDuring()).as(what).isTrue();
        assertThat(o.emittedDuring()).as(what).isZero();
        assertThat(o.lines()).as(what).anyMatch(
                l ->
                    what.contains("token fails (signed out)")
                        // nobody has signed the service in: the next step, in these words only
                        ? l.contains("Microsoft 365 is not signed in yet: open the service")
                        : l.contains("may need signing in again"));
        if (what.contains("token fails (signed out)")) {
          // The words of the alarm and of the stop, whole: no "may need signing in again" in front
          // of the next step, and one full stop before "Polling has stopped".
          assertThat(o.lines()).as(what).noneMatch(l -> l.contains("may need signing in again"));
          assertThat(o.lines())
              .as(what)
              .anyMatch(
                  l ->
                      l.matches(
                          "(?s).*Failed 5 polls in a row: Microsoft 365 is not signed in yet: open"
                              + " the service '[^']+' in Settings › Services and press Sign in\\."
                              + " Polling has stopped; sign in or fix the rights, then reset or"
                              + " deploy the node(?!\\.).*"));
        }
        assertThat(a.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(o.alarmAfter()).as(what).isFalse();
        assertThat(o.emitted()).as(what).containsAll(o.c().sentAfter());
      }
      case DISABLED -> {
        assertThat(d.status()).as(what).isEqualTo(NodeStatus.DISABLED);
        assertThat(o.emittedDuring()).as(what).isZero();
        assertThat(a.status()).as(what).isEqualTo(NodeStatus.ENABLED);
        assertThat(o.emitted()).as(what).containsExactly("new1");
      }
    }
  }

  /**
   * The engine ends the alarm when the trigger is disabled but keeps the listener; an
   * outage that outlasts a disable and enable raises the alarm again, and the recovery clears it.
   */
  @Test
  void anOutageThatOutlastsADisableAndEnableRaisesTheAlarmAgain() throws Exception {
    State st = new State(new AtomicReference<>(), new AtomicReference<>());
    STATES.put("Bearer tokdis", st);
    try (NodeHarness h =
        NodeHarness.of(TMsMailIn.class)
            .config(Map.of("service", "dis", "firstRun", "from-now"))
            .service("dis", new Microsoft365("common", "cid", null, null))
            .startingAt(T0)
            .accessToken("dis", "tokdis")
            .start()) {
      h.advance(Duration.ZERO); // the poll at start: a tick due at once
      awaitPlace(h);
      st.delta().set(status(503));
      int ticks = PollTicks.finished();
      h.advance(ADVANCE);
      PollTicks.awaitFinished(ticks + 1); // its tick, given again if a poll before ran on
      settle(h);
      assertThat(h.alarm()).isNotNull();
      h.disable();
      assertThat(h.alarm()).isNull();
      h.enable();
      h.advance(Duration.ofMinutes(15));
      settle(h);
      assertThat(h.alarm()).as("raised again after enable").isNotNull();
      st.delta().set(null);
      ticks = PollTicks.finished();
      h.advance(Duration.ofMinutes(15));
      PollTicks.awaitFinished(ticks + 1);
      settle(h);
      assertThat(h.alarm()).isNull();
      assertThat(h.report().status()).isEqualTo(NodeStatus.ENABLED);
      assertThat(h.received("out").stream().map(m -> m.payload().path("id").asString()))
          .containsExactly("new1");
    } finally {
      STATES.remove("Bearer tokdis");
    }
  }

  /**
   * The poll at start is a tick of the engine's schedule (inside the engine's call into the node),
   * not a thread of its own: the harness runs a tick due at once only at an advance. After an
   * enable the first poll comes one interval later, never at once; a server start polls at once.
   * Nothing is lost or sent twice across them.
   */
  @Test
  void thePollAtStartIsATickAndAfterAnEnableTheFirstPollComesOneIntervalLater() throws Exception {
    State st = new State(new AtomicReference<>(), new AtomicReference<>());
    STATES.put("Bearer toktick", st);
    try (NodeHarness h =
        NodeHarness.of(TMsMailIn.class)
            .config(Map.of("service", "tick", "firstRun", "from-now", "intervalSeconds", 60))
            .service("tick", new Microsoft365("common", "cid", null, null))
            .startingAt(T0)
            .accessToken("tick", "toktick")
            .start()) {
      Thread.sleep(300);
      assertThat(graph.requests("GET", MAIL.path())).as("no poll outside the engine's ticks").isEmpty();
      h.advance(Duration.ZERO);
      settle(h);
      assertThat(graph.requests("GET", MAIL.path())).as("the first run, in the tick").hasSize(1);
      assertThat(h.context(Context.Level.NODE)).containsKey(DeltaPoller.STATE_KEY);
      h.disable();
      h.enable();
      h.advance(Duration.ZERO);
      h.advance(Duration.ofSeconds(59));
      settle(h);
      assertThat(graph.requests("GET", MAIL.path())).as("no poll before an interval").hasSize(1);
      int ticks = PollTicks.finished();
      h.advance(Duration.ofSeconds(1));
      PollTicks.awaitFinished(ticks + 1);
      settle(h);
      assertThat(graph.requests("GET", MAIL.path())).hasSize(2);
      h.restart(); // a server start: at once
      h.advance(Duration.ZERO);
      settle(h);
      assertThat(graph.requests("GET", MAIL.path())).hasSize(3);
      assertThat(h.received("out").stream().map(m -> m.payload().path("id").asString()))
          .containsExactly("new1");
    } finally {
      STATES.remove("Bearer toktick");
    }
  }

  /**
   * A 403 lasting about five seconds (one poll; a consent still
   * coming through), then healed. The trigger stays ENABLED, its alarm is raised and then cleared,
   * and the item waiting is sent. It used to hard-fail Mail In for good within seconds.
   */
  @Test
  void a403ForFiveSecondsThenHealedStaysEnabledRaisesAndClearsTheAlarmAndSendsTheItem()
      throws Exception {
    State st = new State(new AtomicReference<>(), new AtomicReference<>());
    STATES.put("Bearer tokshort", st);
    try (NodeHarness h =
        NodeHarness.of(TMsMailIn.class)
            .config(Map.of("service", "short", "firstRun", "from-now"))
            .service("short", new Microsoft365("common", "cid", null, null))
            .startingAt(T0)
            .accessToken("short", "tokshort")
            .start()) {
      h.advance(Duration.ZERO); // the poll at start: a tick due at once
      awaitPlace(h);
      st.delta().set(s -> Reply.error(403, "ErrorAccessDenied", "Access is denied."));
      int ticks = PollTicks.finished();
      h.advance(ADVANCE);
      PollTicks.awaitFinished(ticks + 1); // its tick, given again if a poll before ran on
      settle(h);
      assertThat(h.report().status()).isEqualTo(NodeStatus.ENABLED);
      assertThat(h.report().crashes()).isZero();
      assertThat(h.alarm()).isNotNull();
      Thread.sleep(5_000); // the 403 lasts five seconds
      st.delta().set(null); // the consent came through
      ticks = PollTicks.finished();
      h.advance(ADVANCE);
      PollTicks.awaitFinished(ticks + 1);
      settle(h);
      assertThat(h.report().status()).isEqualTo(NodeStatus.ENABLED);
      assertThat(h.report().crashes()).isZero();
      assertThat(h.alarm()).isNull();
      assertThat(h.received("out").stream().map(m -> m.payload().path("id").asString()))
          .containsExactly("new1");
    } finally {
      STATES.remove("Bearer tokshort");
    }
  }
}
