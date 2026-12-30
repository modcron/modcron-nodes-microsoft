// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import com.modcron.node.ScheduledRun;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class MsMailInTest {
  FakeGraph graph;

  /** What host.now() reads for the hosts {@link #started} makes; a test may replace it. */
  java.time.Clock clock = java.time.Clock.systemUTC();

  @BeforeEach
  void start() throws Exception {
    graph = new FakeGraph();
    GraphClients.base = graph.base();
    GraphClients.sleeper = millis -> {};
    DeltaPoller.immediate = false;
  }

  @AfterEach
  void stop() {
    DeltaPoller.jitter = DeltaPoller.SPREAD;
    graph.close();
    GraphClients.base = GraphClient.DEFAULT_BASE;
    GraphClients.sleeper = null;
    DeltaPoller.immediate = true;
  }

  static MsMailIn.Config config(String firstRun, boolean deletions) {
    return new MsMailIn.Config("conn", "me", "inbox", 60, firstRun, deletions, null);
  }

  static MsMailIn.Config every(int seconds) {
    return new MsMailIn.Config("conn", "me", "inbox", seconds, "from-now", false, null);
  }

  TestHost<MsMailIn.Config> started(MsMailIn node, MsMailIn.Config c) {
    var h = new TestHost<>(c);
    h.clock = clock;
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    node.start(h);
    return h;
  }

  static void tick(TestHost<?> h) {
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
  }

  List<String> ids(TestHost<?> h) {
    return h.emitted.stream().map(e -> ((Message) e[1]).payload().path("id").asString()).toList();
  }

  String delta(String suffix) {
    return graph.base() + "/me/mailFolders/inbox/messages/delta?" + suffix;
  }

  @Test
  void fromNowSendsNothingForExistingMailThenOnlyChanges() throws Exception {
    // The first round: two pages, the second ends in a delta link. All of it is existing mail.
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s ->
            s.params().containsKey("$skiptoken")
                ? Reply.ok(
                    "{\"value\":[{\"id\":\"old2\"}],\"@odata.deltaLink\":\""
                        + delta("$deltatoken=d1")
                        + "\"}")
                : s.params().containsKey("$deltatoken")
                    ? Reply.ok(
                        "{\"value\":[{\"id\":\"new1\",\"subject\":\"Hello\"},{\"id\":\"gone1\",\"@removed\":{\"reason\":\"deleted\"}}],"
                            + "\"@odata.deltaLink\":\""
                            + delta("$deltatoken=d2")
                            + "\"}")
                    : Reply.ok(
                        "{\"value\":[{\"id\":\"old1\"}],\"@odata.nextLink\":\""
                            + delta("$skiptoken=p2")
                            + "\"}"));
    var node = new MsMailIn();
    var h = started(node, config("from-now", false));
    assertThat(h.every.toSeconds()).isEqualTo(60);
    tick(h);
    assertThat(h.emitted).isEmpty();

    tick(h);
    assertThat(ids(h)).containsExactly("new1"); // the deletion is not emitted by default
    assertThat(graph.requests("GET", "/me/mailFolders/inbox/messages/delta")).hasSize(3);
    assertThat(graph.seen.getFirst().headers().get("prefer")).isEqualTo("odata.maxpagesize=50");
  }

  @Test
  void emitExistingSendsEverythingAndDeletionsCanBeAskedFor() throws Exception {
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s ->
            s.params().containsKey("$deltatoken")
                ? Reply.ok(
                    "{\"value\":[{\"id\":\"gone\",\"@removed\":{\"reason\":\"deleted\"}}],\"@odata.deltaLink\":\""
                        + delta("$deltatoken=d2")
                        + "\"}")
                : Reply.ok(
                    "{\"value\":[{\"id\":\"a\"},{\"id\":\"b\"}],\"@odata.deltaLink\":\""
                        + delta("$deltatoken=d1")
                        + "\"}"));
    var h = started(new MsMailIn(), config("emit-existing", true));
    tick(h);
    assertThat(ids(h)).containsExactly("a", "b");
    assertThat(graph.seen.getFirst().params()).doesNotContainKey("$filter"); // the whole folder
    tick(h);
    assertThat(ids(h)).containsExactly("a", "b", "gone");
    Message deleted = (Message) h.emitted.get(2)[1];
    assertThat(deleted.tags()).containsExactly("deleted");
    assertThat(deleted.payload().has("@removed")).isTrue();
  }

  @Test
  void theSavedPlaceSurvivesARestart() throws Exception {
    var rounds = new AtomicInteger();
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s ->
            s.params().containsKey("$deltatoken")
                ? Reply.ok(
                    "{\"value\":[{\"id\":\"later\"}],\"@odata.deltaLink\":\""
                        + delta("$deltatoken=d2")
                        + "\"}")
                : Reply.ok(
                    "{\"value\":[{\"id\":\"first\"}],\"@odata.deltaLink\":\""
                        + delta("$deltatoken=d1")
                        + "\"}"));
    var node = new MsMailIn();
    var h = started(node, config("emit-existing", false));
    tick(h);
    assertThat(ids(h)).containsExactly("first");
    node.stop(h);

    // A new instance, the same node context: it carries on from the delta link, not from the start.
    var again = new MsMailIn();
    again.start(h);
    tick(h);
    assertThat(ids(h)).containsExactly("first", "later");
    assertThat(rounds.get()).isZero();
  }

  @Test
  void aChangedSettingDiscardsTheSavedPlace() throws Exception {
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        Reply.ok(
            "{\"value\":[{\"id\":\"x\"}],\"@odata.deltaLink\":\""
                + delta("$deltatoken=d1")
                + "\"}"));
    graph.on(
        "GET",
        "/me/mailFolders/archive/messages/delta",
        Reply.ok(
            "{\"value\":[{\"id\":\"y\"}],\"@odata.deltaLink\":\""
                + graph.base()
                + "/me/mailFolders/archive/messages/delta?$deltatoken=z\"}"));
    var h = started(new MsMailIn(), config("emit-existing", false));
    tick(h);
    var other = new MsMailIn.Config("conn", "me", "archive", 60, "emit-existing", false, null);
    var h2 = new TestHost<>(other);
    h2.secrets.putAll(h.secrets);
    h2.contexts.putAll(h.contexts);
    new MsMailIn().start(h2);
    tick(h2);
    assertThat(ids(h2)).containsExactly("y");
  }

  @Test
  void anExpiredPlaceStartsAgainAsAFirstRun() throws Exception {
    var gone = new AtomicInteger();
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s -> {
          if (s.params().containsKey("$deltatoken")) {
            gone.incrementAndGet();
            return Reply.error(410, "syncStateNotFound", "The sync state is too old.");
          }
          return Reply.ok(
              "{\"value\":[{\"id\":\"all\"}],\"@odata.deltaLink\":\""
                  + delta("$deltatoken=fresh")
                  + "\"}");
        });
    var again = started(new MsMailIn(), config("emit-existing", false));
    tick(again); // first run: all; saves $deltatoken=fresh
    tick(again); // fresh is "expired": starts again, as a first run
    assertThat(gone.get()).isEqualTo(1);
    assertThat(ids(again)).containsExactly("all", "all");
    assertThat(again.logLines).anyMatch(l -> l.contains("410 Gone"));
    assertThat(again.logLines.stream().filter(l -> l.equals("info: first run: emitting existing")))
        .hasSize(2);
    assertThat(again.failures).isEmpty();
  }

  @Test
  void throttlingIsWaitedOut() throws Exception {
    var calls = new AtomicInteger();
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s ->
            calls.incrementAndGet() == 1
                ? new Reply(
                    429,
                    "{\"error\":{\"code\":\"TooManyRequests\",\"message\":\"slow\"}}".getBytes(),
                    java.util.Map.of("Retry-After", "3"))
                : Reply.ok(
                    "{\"value\":[{\"id\":\"a\"}],\"@odata.deltaLink\":\""
                        + delta("$deltatoken=d1")
                        + "\"}"));
    var waits = new java.util.ArrayList<Long>();
    GraphClients.sleeper = waits::add;
    var h = started(new MsMailIn(), config("emit-existing", false));
    tick(h);
    assertThat(waits).containsExactly(3000L);
    assertThat(h.logLines)
        .anyMatch(l -> l.startsWith("info: ") && l.contains("429") && l.contains("3 s"));
    assertThat(ids(h)).containsExactly("a");
  }

  @Test
  void aRefusedRequestAndAMissingSignInRaiseWithoutFailingTheTrigger() throws Exception {
    graph.on("GET", "/me/mailFolders/inbox/messages/delta", Reply.error(400, "boom", "oops"));
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    assertThat(h.failures).isEmpty();
    assertThat(h.logLines).anyMatch(l -> l.contains("400") && l.contains("Someone must change something"));

    var notSignedIn = new TestHost<>(config("from-now", false)); // no token secret
    notSignedIn.recordFailures = true;
    new MsMailIn().start(notSignedIn);
    tick(notSignedIn);
    assertThat(notSignedIn.failures).isEmpty();
    assertThat(notSignedIn.logLines).anyMatch(l -> l.contains("Microsoft 365 is not signed in: open the service 'conn'"));

    var forbidden = new FakeGraph();
    forbidden.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        Reply.error(403, "ErrorAccessDenied", "Access is denied."));
    GraphClients.base = forbidden.base();
    var f = started(new MsMailIn(), config("from-now", false));
    // A 403 is no refused sign-in: the alarm at once, and the trigger never stops.
    for (int i = 1; i <= 8; i++) {
      tick(f);
      assertThat(f.alarm).as("poll " + i).startsWith("Check that what 'Test node' watches");
      f.advance(java.time.Duration.ofMinutes(5));
    }
    assertThat(f.alarm).contains("403 ErrorAccessDenied");
    assertThat(f.failures).isEmpty();
    assertThat(f.registrationClosed).isFalse();
    forbidden.close();
  }

  @Test
  void aDisabledTriggerLosesNothing() throws Exception {
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        Reply.ok(
            "{\"value\":[{\"id\":\"a\"},{\"id\":\"b\"}],\"@odata.deltaLink\":\""
                + delta("$deltatoken=d1")
                + "\"}"));
    var h = started(new MsMailIn(), config("emit-existing", false));
    h.disabled = true;
    tick(h);
    assertThat(h.emitted).isEmpty();
    h.disabled = false;
    tick(h);
    assertThat(ids(h)).containsExactly("a", "b");
  }

  @Test
  void itPollsAtOnceWhenItStarts() throws Exception {
    DeltaPoller.immediate = true;
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        Reply.ok(
            "{\"value\":[{\"id\":\"a\"}],\"@odata.deltaLink\":\""
                + delta("$deltatoken=d1")
                + "\"}"));
    clock = java.time.Clock.fixed(Instant.parse("2026-12-17T08:00:00Z"), java.time.ZoneOffset.UTC);
    var h = started(new MsMailIn(), config("emit-existing", false));
    // On a tick of the engine's schedule, counted from a last run one interval ago: due at once.
    assertThat(h.lastRun).isEqualTo(h.now().minus(h.every));
    long end = System.currentTimeMillis() + 5000;
    while (h.emitted.isEmpty() && System.currentTimeMillis() < end) {
      Thread.sleep(20);
    }
    assertThat(ids(h)).containsExactly("a");
  }

  @Test
  void aStartOnTheSavedPlaceOfTheReleasedVersionPollsAtOnceWithNothingLostOrTwice()
      throws Exception {
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s ->
            !s.params().containsKey("$deltatoken")
                ? Reply.ok(
                    "{\"value\":[{\"id\":\"old\"}],\"@odata.deltaLink\":\""
                        + delta("$deltatoken=d1")
                        + "\"}")
                : "d1".equals(s.params().get("$deltatoken"))
                    ? Reply.ok(
                        "{\"value\":[{\"id\":\"new1\"}],\"@odata.deltaLink\":\""
                            + delta("$deltatoken=d2")
                            + "\"}")
                    : Reply.ok(
                        "{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=d2") + "\"}"));
    var released = new MsMailIn();
    var h = started(released, config("from-now", false));
    tick(h); // the first run: the node context as the released version saved it (delta link d1)
    released.stop(h);
    assertThat(h.emitted).isEmpty();
    DeltaPoller.immediate = true;
    var upgraded = new MsMailIn(); // the new code, started on that context: polls at once
    upgraded.start(h);
    long end = System.currentTimeMillis() + 5000;
    while (h.emitted.isEmpty() && System.currentTimeMillis() < end) {
      Thread.sleep(20);
    }
    Thread.sleep(100);
    tick(h); // and on: nothing again
    upgraded.stop(h);
    assertThat(ids(h)).containsExactly("new1");
    assertThat(h.failures).isEmpty();
  }

  @Test
  void theIntervalHasAMinimumOfFiveSeconds() {
    var c = new MsMailIn.Config("conn", "me", "inbox", 1, null, null, null);
    var h = started(new MsMailIn(), c);
    assertThat(h.every.toSeconds()).isEqualTo(5);
    var problems = new MsMailIn().validate(c, TestHost.draft(false, false, java.util.Set.of()));
    assertThat(problems).hasSize(1);
    assertThat(
            new MsMailIn()
                .validate(
                    config("from-now", false), TestHost.draft(false, false, java.util.Set.of())))
        .isEmpty();
  }

  @Test
  void aSharedMailboxAndFieldsAreUsed() throws Exception {
    graph.on(
        "GET",
        "/users/box%40x\\.com/mailFolders/archive/messages/delta",
        Reply.ok(
            "{\"value\":[],\"@odata.deltaLink\":\""
                + graph.base()
                + "/users/box%40x.com/mailFolders/archive/messages/delta?$deltatoken=1\"}"));
    var c = new MsMailIn.Config("conn", "box@x.com", "archive", 60, null, null, "id,subject");
    var h = started(new MsMailIn(), c);
    tick(h);
    assertThat(graph.seen.getFirst().params()).containsEntry("$select", "id,subject");
  }

  // ------------------------------------------------------------ first run: the filter

  /** A clock that the test moves. */
  static final class TestClock extends java.time.Clock {
    volatile Instant now;

    TestClock(String iso) {
      now = Instant.parse(iso);
    }

    public java.time.ZoneId getZone() {
      return java.time.ZoneOffset.UTC;
    }

    public java.time.Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    public Instant instant() {
      return now;
    }
  }

  static MsMailIn.Config lookBack(Double hours) {
    return new MsMailIn.Config("conn", "me", "inbox", 60, "look-back", false, null, hours);
  }

  static final String DELTA = "/me/mailFolders/inbox/messages/delta";

  /** Mail at the given times; answers the $filter receivedDateTime ge X like Graph does. */
  void mailbox(String... idsAndTimes) {
    graph.on(
        "GET",
        DELTA,
        s -> {
          if (s.params().containsKey("$deltatoken")) {
            return Reply.ok(
                "{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=d2") + "\"}");
          }
          String filter = s.params().get("$filter");
          Instant cutoff =
              filter == null
                  ? Instant.MIN
                  : Instant.parse(filter.substring("receivedDateTime ge ".length()));
          var items = new StringBuilder();
          for (int i = 0; i < idsAndTimes.length; i += 2) {
            if (!Instant.parse(idsAndTimes[i + 1]).isBefore(cutoff)) {
              items.append(items.isEmpty() ? "" : ",");
              items.append(
                  "{\"id\":\""
                      + idsAndTimes[i]
                      + "\",\"receivedDateTime\":\""
                      + idsAndTimes[i + 1]
                      + "\"}");
            }
          }
          return Reply.ok(
              "{\"value\":["
                  + items
                  + "],\"@odata.deltaLink\":\""
                  + delta("$deltatoken=d1")
                  + "\"}");
        });
  }

  @Test
  void fromNowAsksOnlyForMailFromNowOnAndSendsNothing() {
    clock = new TestClock("2026-12-02T16:00:00.789Z");
    mailbox("old", "2026-12-02T15:00:00Z", "later", "2026-12-02T16:30:00Z");
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    assertThat(graph.requests("GET", DELTA)).hasSize(1);
    assertThat(graph.seen.getFirst().params())
        .containsEntry("$filter", "receivedDateTime ge 2026-12-02T16:00:00Z");
    assertThat(h.emitted).isEmpty();
    tick(h); // later rounds follow the delta link, which carries the filter itself
    assertThat(graph.seen.getLast().params()).doesNotContainKey("$filter");
  }

  @Test
  void lookBackSendsOnlyMailNewerThanTheCutoff() {
    clock = new TestClock("2026-12-02T16:00:00Z");
    mailbox(
        "old", "2026-12-02T13:29:59Z",
        "edge", "2026-12-02T13:30:00Z",
        "new", "2026-12-02T15:59:00Z");
    var h = started(new MsMailIn(), lookBack(2.5));
    tick(h);
    assertThat(graph.seen.getFirst().params())
        .containsEntry("$filter", "receivedDateTime ge 2026-12-02T13:30:00Z");
    assertThat(ids(h)).containsExactly("edge", "new");
    assertThat(h.logLines).contains("info: first run: looking back 2.5 h");
  }

  @Test
  void lookBackDefaultsToSeventyTwoHoursWhenTheValueIsMissing() {
    clock = new TestClock("2026-12-05T00:00:00Z");
    mailbox();
    var h = started(new MsMailIn(), lookBack(null));
    tick(h);
    assertThat(graph.seen.getFirst().params().get("$filter"))
        .isEqualTo("receivedDateTime ge 2026-12-02T00:00:00Z");
    assertThat(h.logLines).contains("info: first run: looking back 72 h");
  }

  @Test
  void emitExistingAsksForTheWholeFolderAndSaysSo() {
    mailbox("a", "2020-01-01T00:00:00Z");
    var h = started(new MsMailIn(), config("emit-existing", false));
    tick(h);
    assertThat(graph.seen.getFirst().params()).doesNotContainKey("$filter");
    assertThat(ids(h)).containsExactly("a");
    assertThat(h.logLines).contains("info: first run: emitting existing");
  }

  /** 410 for the saved delta link d1; everything else is a filtered first request or catch-up. */
  void goneAfterFirstRound(String... idsAndTimes) {
    graph.on(
        "GET",
        DELTA,
        s -> {
          if ("d1".equals(s.params().get("$deltatoken"))) {
            return Reply.error(410, "syncStateNotFound", "Too old.");
          }
          String filter = s.params().get("$filter");
          Instant cutoff =
              filter == null
                  ? Instant.MIN
                  : Instant.parse(filter.substring("receivedDateTime ge ".length()));
          var items = new StringBuilder();
          for (int i = 0; i < idsAndTimes.length; i += 2) {
            if (!Instant.parse(idsAndTimes[i + 1]).isBefore(cutoff)) {
              items
                  .append(items.isEmpty() ? "" : ",")
                  .append("{\"id\":\"" + idsAndTimes[i] + "\"}");
            }
          }
          return Reply.ok(
              "{\"value\":["
                  + items
                  + "],\"@odata.deltaLink\":\""
                  + delta("$deltatoken=d1")
                  + "\"}");
        });
  }

  List<String> filters() {
    return graph.requests("GET", DELTA).stream().map(r -> r.params().get("$filter")).toList();
  }

  @Test
  void after410FromNowCatchesUpFromTheLastTimeItWasUpToDateAndEmits() {
    var clock = new TestClock("2026-12-02T16:00:00Z");
    this.clock = clock;
    goneAfterFirstRound("before", "2026-12-02T15:00:00Z", "gap", "2026-12-02T17:00:00Z");
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // up to date at 16:00; sends nothing
    assertThat(h.emitted).isEmpty();
    clock.now = Instant.parse("2026-12-02T20:00:00Z");
    tick(h); // d1 is gone: catch up from 16:00, not from 20:00
    assertThat(filters())
        .containsExactly(
            "receivedDateTime ge 2026-12-02T16:00:00Z",
            null,
            "receivedDateTime ge 2026-12-02T15:59:00Z");
    assertThat(ids(h)).containsExactly("gap");
    assertThat(h.logLines)
        .contains(
            "warn: The saved place expired (410 Gone); catching up from 2026-12-02T15:59:00Z");
    assertThat(h.failures).isEmpty();
  }

  @Test
  void after410LookBackCatchesUpFromTheLastTimeToo() {
    var clock = new TestClock("2026-12-02T16:00:00Z");
    this.clock = clock;
    goneAfterFirstRound(
        "old",
        "2026-12-02T14:00:00Z",
        "mid",
        "2026-12-02T15:30:00Z",
        "gap",
        "2026-12-02T18:00:00Z");
    var h = started(new MsMailIn(), lookBack(1.0));
    tick(h); // cutoff 15:00: sends mid
    // (the fake has no end time: gap is already in the window of the first run)
    assertThat(ids(h)).containsExactly("mid", "gap");
    clock.now = Instant.parse("2026-12-02T20:00:00Z");
    tick(h);
    assertThat(filters().getLast()).isEqualTo("receivedDateTime ge 2026-12-02T15:59:00Z");
    assertThat(ids(h)).containsExactly("mid", "gap", "gap"); // mid is before 16:00: not again
  }

  @Test
  void aFailedCatchUpKeepsTheSavedPlaceAndTheNextPollTriesAgainFromTheSameTime() {
    var clock = new TestClock("2026-12-02T16:00:00Z");
    this.clock = clock;
    var failing = new java.util.concurrent.atomic.AtomicBoolean();
    graph.on(
        "GET",
        DELTA,
        s -> {
          if ("d1".equals(s.params().get("$deltatoken"))) {
            return Reply.error(410, "syncStateNotFound", "Too old.");
          }
          if (s.params().containsKey("$filter") && failing.get()) {
            return Reply.error(500, "boom", "oops");
          }
          return Reply.ok(
              "{\"value\":[{\"id\":\"m\"}],\"@odata.deltaLink\":\""
                  + delta("$deltatoken=d1")
                  + "\"}");
        });
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // up to date at 16:00 (m is emitted only if it were not quiet)
    assertThat(h.emitted).isEmpty();
    clock.now = Instant.parse("2026-12-02T20:00:00Z");
    failing.set(true);
    tick(h); // 410, then the catch-up fails
    assertThat(h.emitted).isEmpty();
    assertThat(h.contexts.get(com.modcron.node.Context.Level.NODE).get("delta")).isNotNull();
    clock.now = Instant.parse("2026-12-02T21:00:00Z");
    failing.set(false);
    tick(h); // 410 again; the catch-up starts from the same original time and works
    assertThat(filters().getLast()).isEqualTo("receivedDateTime ge 2026-12-02T15:59:00Z");
    assertThat(ids(h)).containsExactly("m");
    assertThat(h.logLines.stream().filter(l -> l.contains("catching up from 2026-12-02T15:59:00Z")))
        .hasSize(2);
  }

  @Test
  void aTriggerStoppedDuringACallEmitsAndSavesNothing() throws Exception {
    var node = new MsMailIn();
    var holder = new java.util.concurrent.atomic.AtomicReference<TestHost<MsMailIn.Config>>();
    var stopReturned = new java.util.concurrent.CountDownLatch(1);
    graph.on(
        "GET",
        DELTA,
        s -> {
          node.stop(holder.get());
          stopReturned.countDown();
          return Reply.ok(
              "{\"value\":[{\"id\":\"a\"}],\"@odata.deltaLink\":\""
                  + delta("$deltatoken=d1")
                  + "\"}");
        });
    var h = started(node, config("emit-existing", false));
    holder.set(h);
    tick(h);
    // stop interrupts the poll (this thread) before it closes the schedule: the tick can return
    // first, with the interrupt flag still set
    Thread.interrupted();
    assertThat(stopReturned.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    assertThat(h.emitted).isEmpty();
    assertThat(h.contexts.getOrDefault(com.modcron.node.Context.Level.NODE, java.util.Map.of()))
        .doesNotContainKey("delta");
    assertThat(h.registrationClosed).isTrue();
  }

  @Test
  void a410OnTheRestartIsNotLoopedOn() {
    graph.on("GET", DELTA, s -> Reply.error(410, "syncStateNotFound", "Too old."));
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    assertThat(graph.requests("GET", DELTA)).hasSize(2); // the restart is tried once, not again
    assertThat(h.failures).isEmpty();
  }

  @Test
  void after410WithoutALastTimeItMakesTheFirstRunAgain() {
    // A saved place from before caughtUpAt existed.
    var clock = new TestClock("2026-12-02T16:00:00Z");
    this.clock = clock;
    goneAfterFirstRound("a", "2026-12-02T10:00:00Z", "b", "2026-12-02T17:00:00Z");
    var old = com.modcron.nodes.microsoft.Support.F.objectNode();
    old.put("source", "mail:/me/mailFolders/inbox/messages/delta?{}");
    old.put("link", delta("$deltatoken=d1"));
    old.put("silent", false);
    old.put("startedAt", "2026-12-01T00:00:00Z");
    var h = started(new MsMailIn(), config("from-now", false));
    h.context(com.modcron.node.Context.Level.NODE).set("delta", old);
    tick(h);
    assertThat(filters()).containsExactly(null, "receivedDateTime ge 2026-12-02T16:00:00Z");
    assertThat(h.emitted).isEmpty(); // from-now: quiet
    assertThat(h.logLines).contains("info: first run: from now");

    var lb = started(new MsMailIn(), lookBack(10.0));
    lb.context(com.modcron.node.Context.Level.NODE).set("delta", old);
    tick(lb);
    assertThat(ids(lb))
        .containsExactly("a", "b"); // look-back: the first run emits its window (06:00 on)
  }

  @Test
  void a410DuringTheFirstRunItselfMakesTheFirstRunAgain() {
    var clock = new TestClock("2026-12-02T16:00:00Z");
    this.clock = clock;
    var calls = new AtomicInteger();
    graph.on(
        "GET",
        DELTA,
        s -> {
          int n = calls.incrementAndGet();
          if (n == 1) {
            return Reply.ok("{\"value\":[],\"@odata.nextLink\":\"" + delta("$skiptoken=2") + "\"}");
          }
          if (n == 2) {
            clock.now = Instant.parse("2026-12-02T16:10:00Z");
            return Reply.error(410, "syncStateNotFound", "Too old.");
          }
          return Reply.ok(
              "{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=d1") + "\"}");
        });
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    assertThat(filters().getFirst()).isEqualTo("receivedDateTime ge 2026-12-02T16:00:00Z");
    assertThat(filters().getLast()).isEqualTo("receivedDateTime ge 2026-12-02T16:10:00Z");
    assertThat(h.emitted).isEmpty();
    assertThat(h.logLines).noneMatch(l -> l.contains("catching up"));
  }

  @Test
  void theSourceKeyHasNoTimeAndIsTheOneFromBeforeTheFilter() {
    var clock = new TestClock("2026-12-02T16:00:00Z");
    this.clock = clock;
    mailbox();
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    String source =
        h.contexts.get(com.modcron.node.Context.Level.NODE).get("delta").path("source").asString();
    // The same text as the saved place of an earlier version had: a deployed node keeps its place.
    assertThat(source).isEqualTo("mail:/me/mailFolders/inbox/messages/delta?{}");

    clock.now = Instant.parse("2026-12-03T09:00:00Z");
    var again = started(new MsMailIn(), config("from-now", false));
    again.contexts.putAll(h.contexts);
    tick(again); // the same source: no new first run, no filter
    assertThat(graph.seen.getLast().params()).doesNotContainKey("$filter");
    assertThat(again.logLines).noneMatch(l -> l.contains("first run"));
    // The mode does not change the source either.
    var lb = started(new MsMailIn(), lookBack(5.0));
    lb.contexts.putAll(h.contexts);
    tick(lb);
    assertThat(lb.logLines).noneMatch(l -> l.contains("first run"));
  }

  @Test
  void aFirstRunWritesToTheLogAndAQuietRoundDoesNot() {
    // 25 pages, then the delta link.
    graph.on(
        "GET",
        DELTA,
        s -> {
          if (s.params().containsKey("$deltatoken")) {
            return Reply.ok(
                "{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=d2") + "\"}");
          }
          int page = Integer.parseInt(s.params().getOrDefault("$skiptoken", "1"));
          return page < 25
              ? Reply.ok(
                  "{\"value\":[],\"@odata.nextLink\":\""
                      + delta("$skiptoken=" + (page + 1))
                      + "\"}")
              : Reply.ok("{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=d1") + "\"}");
        });
    var h = started(new MsMailIn(), config("emit-existing", false));
    tick(h);
    assertThat(h.logLines)
        .containsExactly(
            "info: first run: emitting existing",
            "info: first run: page 10",
            "info: first run: page 20",
            "info: first run: caught up; watching for changes");
    tick(h);
    assertThat(h.logLines).hasSize(4);
  }

  @Test
  void aTickIsSkippedAtDebugLevelWhileThePollBeforeIsStillRunning() {
    var h = started(new MsMailIn(), config("from-now", false));
    graph.on(
        "GET",
        DELTA,
        s -> {
          try {
            Thread.ofVirtual().start(() -> tick(h)).join(); // another tick, while this one runs
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
          return Reply.ok(
              "{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=d1") + "\"}");
        });
    tick(h);
    assertThat(graph.requests("GET", DELTA)).hasSize(1);
    assertThat(h.logLines).contains("debug: Poll skipped: the last poll is still running");
  }

  @Test
  void theHoursToLookBackAreChecked() {
    var draft = TestHost.draft(false, false, java.util.Set.of());
    assertThat(new MsMailIn().validate(lookBack(null), draft)).hasSize(1);
    assertThat(new MsMailIn().validate(lookBack(0.0), draft)).hasSize(1);
    assertThat(new MsMailIn().validate(lookBack(-3.0), draft)).hasSize(1);
    assertThat(new MsMailIn().validate(lookBack(0.5), draft)).isEmpty();
    // Another mode does not look at the hours.
    assertThat(new MsMailIn().validate(config("from-now", false), draft)).isEmpty();
  }

  // ---------------------------------------------------------------- pages over the answer cap

  /**
   * A delta that honours {@code Prefer: odata.maxpagesize} on every request, as Graph's message
   * delta does: the saved link {@code $deltatoken=1} holds {@code bodies.length} mails, served
   * {@code maxpagesize} at a time through {@code $skiptoken=<offset>} next links.
   */
  void bigMailsBehindTheDeltaLink(int... bodyBytes) {
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s -> {
          var p = s.params();
          if (!p.containsKey("$deltatoken") && !p.containsKey("$skiptoken")) {
            return Reply.ok(
                "{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=1") + "\"}");
          }
          if ("2".equals(p.get("$deltatoken"))) {
            return Reply.ok(
                "{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=2") + "\"}");
          }
          int from = p.containsKey("$skiptoken") ? Integer.parseInt(p.get("$skiptoken")) : 0;
          var m =
              java.util.regex.Pattern.compile("maxpagesize=(\\d+)")
                  .matcher(s.headers().getOrDefault("prefer", ""));
          int size = m.find() ? Integer.parseInt(m.group(1)) : 1000;
          int to = Math.min(bodyBytes.length, from + size);
          StringBuilder page = new StringBuilder("{\"value\":[");
          for (int i = from; i < to; i++) {
            page.append(i > from ? "," : "")
                .append("{\"id\":\"m")
                .append(i)
                .append("\",\"body\":{\"content\":\"")
                .append("x".repeat(bodyBytes[i]))
                .append("\"}}");
          }
          page.append("],")
              .append(to < bodyBytes.length ? "\"@odata.nextLink\":\"" : "\"@odata.deltaLink\":\"")
              .append(to < bodyBytes.length ? delta("$skiptoken=" + to) : delta("$deltatoken=2"))
              .append("\"}");
          return Reply.ok(page.toString());
        });
  }

  @Test
  void aPageOverTheAnswerCapIsAskedForAgainInSmallerPages() {
    int[] bodies = new int[50];
    java.util.Arrays.fill(bodies, 250_000); // 12.5 MB in one page of 50: newsletters
    bigMailsBehindTheDeltaLink(bodies);
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run, quiet, to $deltatoken=1
    tick(h);
    assertThat(ids(h)).hasSize(50).doesNotHaveDuplicates();
    assertThat(h.failures).isEmpty();
    assertThat(
            h.contexts
                .get(com.modcron.node.Context.Level.NODE)
                .get("delta")
                .path("link")
                .asString())
        .endsWith("$deltatoken=2");
    assertThat(h.logLines)
        .anyMatch(l ->
            l.startsWith("warn: ")
                && l.contains("larger than 10 MB")
                && l.contains("25 items at a time"));
    // The next round asks for 50 again.
    tick(h);
    assertThat(graph.seen.getLast().headers().get("prefer")).isEqualTo("odata.maxpagesize=50");
  }

  /** One mail over the answer cap is skipped visibly, like Gmail In's mail too large. */
  @Test
  void oneMailOverTheAnswerCapIsSkippedWithTheAlarmAndTheNextOneIsSent() {
    bigMailsBehindTheDeltaLink(1_000, 11 * 1024 * 1024, 1_000);
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    tick(h);
    assertThat(ids(h)).containsExactly("m0", "m2");
    assertThat(h.failures).isEmpty();
    assertThat(h.logLines)
        .anyMatch(l -> l.startsWith("warn: Skipped the item m1: larger than 10 MB"));
    assertThat(h.alarm).contains("skipped an item, m1: larger than 10 MB");
    assertThat(
            h.contexts
                .get(com.modcron.node.Context.Level.NODE)
                .get("delta")
                .path("link")
                .asString())
        .endsWith("$deltatoken=2");
    tick(h); // the next poll that works clears the alarm
    assertThat(h.alarm).isNull();
    assertThat(ids(h)).containsExactly("m0", "m2");
  }

  /**
   * Maxpagesize is a hint. If Graph still gives several items in the page
   * that is too large, none is skipped: the place stays and the poll counts as stuck.
   */
  @Test
  void aPageOverTheCapWithSeveralItemsAtPageSizeOneSkipsNothing() {
    String big = "x".repeat(6 * 1024 * 1024);
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s ->
            s.params().containsKey("$deltatoken")
                ? Reply.ok(
                    "{\"value\":[{\"id\":\"a\",\"body\":\""
                        + big
                        + "\"},{\"id\":\"b\",\"body\":\""
                        + big
                        + "\"}],\"@odata.deltaLink\":\""
                        + delta("$deltatoken=2")
                        + "\"}")
                : Reply.ok(
                    "{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=1") + "\"}"));
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    tick(h);
    assertThat(ids(h)).isEmpty();
    assertThat(h.logLines).noneMatch(l -> l.contains("Skipped the item"));
    assertThat(h.logLines).anyMatch(l -> l.contains("gave 2 items although asked for one"));
    assertThat(
            h.contexts
                .get(com.modcron.node.Context.Level.NODE)
                .get("delta")
                .path("link")
                .asString())
        .endsWith("$deltatoken=1");
    assertThat(h.alarm).isNotNull();
  }

  /** A removal too large to read is still sent as a removal (its id). */
  @Test
  void aRemovalTooLargeToReadIsSentAsARemoval() {
    String pad = "x".repeat(11 * 1024 * 1024);
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s ->
            s.params().containsKey("$deltatoken")
                ? Reply.ok(
                    "{\"value\":[{\"id\":\"gone\",\"@removed\":{\"reason\":\"deleted\"},"
                        + "\"pad\":\""
                        + pad
                        + "\"}],\"@odata.deltaLink\":\""
                        + delta("$deltatoken=2")
                        + "\"}")
                : Reply.ok(
                    "{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=1") + "\"}"));
    var h = started(new MsMailIn(), config("from-now", true));
    tick(h);
    tick(h);
    assertThat(ids(h)).containsExactly("gone");
    var m = (Message) h.emitted.getFirst()[1];
    assertThat(m.tags()).contains("deleted");
    assertThat(m.payload().has(DeltaPoller.TOO_LARGE)).isFalse();
    assertThat(m.payload().has("pad")).isFalse();
    assertThat(h.logLines).noneMatch(l -> l.contains("Skipped the item"));
  }

  // ------------------------------------------------------- disabled part-way through a page

  @Test
  void aDisablePartWayThroughAPageDoesNotSendItsFirstItemsTwice() {
    savedLinkAnswersPage(
        "{\"value\":[{\"id\":\"a\"},{\"id\":\"b\"},{\"id\":\"c\"},{\"id\":\"d\"}],"
            + "\"@odata.deltaLink\":\""
            + delta("$deltatoken=2")
            + "\"}");
    var h =
        new TestHost<MsMailIn.Config>(config("from-now", false)) {
          @Override
          public void emit(String output, Message message) {
            super.emit(output, message);
            if (emitted.size() == 2) {
              disabled = true; // the operator disables it while the page is being sent
            }
          }
        };
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    new MsMailIn().start(h);
    tick(h); // first run, quiet: place $deltatoken=1
    tick(h); // a, b sent; c refused
    assertThat(ids(h)).containsExactly("a", "b");
    var node = h.contexts.get(com.modcron.node.Context.Level.NODE);
    assertThat(node.get("delta").path("link").asString()).endsWith("$deltatoken=1");
    assertThat(node.get(DeltaPoller.PARTIAL_KEY).path("sent").toString()).contains("a", "b");
    h.disabled = false; // enabled again: the page is read again from the saved place
    tick(h);
    assertThat(ids(h)).containsExactly("a", "b", "c", "d");
    assertThat(node.get("delta").path("link").asString()).endsWith("$deltatoken=2");
    assertThat(node).doesNotContainKey(DeltaPoller.PARTIAL_KEY);
    assertThat(h.failures).isEmpty();
  }

  /**
   * A refusal that comes after the stop (the engine ends a wait for room at a stop with one) is not
   * a busy flow: no alarm, no line, no failure, nothing sent, and the next start carries on from the
   * same place.
   */
  @Test
  void aRefusalAfterTheStopRaisesNoAlarm() {
    savedLinkAnswersPage(
        "{\"value\":[{\"id\":\"a\"}],\"@odata.deltaLink\":\"" + delta("$deltatoken=2") + "\"}");
    var h = new TestHost<MsMailIn.Config>(config("from-now", false));
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    var node = new MsMailIn();
    node.start(h);
    tick(h); // first run, quiet: place $deltatoken=1
    h.beforeRefusal = () -> node.stop(h);
    h.backedUp = "'t' was stopped while its message waited for room in 'b'; nothing was emitted";
    tick(h);
    Thread.interrupted(); // the tick ran on this thread
    assertThat(h.alarm).isNull();
    assertThat(h.logLines).noneMatch(l -> l.contains("was refused room"));
    assertThat(h.failures).isEmpty();
    assertThat(h.emitted).isEmpty();
    h.backedUp = null;
    h.beforeRefusal = null;
    new MsMailIn().start(h); // a new start carries on from the saved place
    tick(h);
    assertThat(ids(h)).containsExactly("a");
  }

  /**
   * The flow backs up part-way through a page: the poll says so in the log and the alarm, does not
   * count towards failing, and the page read again once the flow takes messages sends the rest,
   * none twice, and clears the alarm.
   */
  @Test
  void aBackedUpFlowRaisesTheAlarmAndLosesNothing() {
    savedLinkAnswersPage(
        "{\"value\":[{\"id\":\"a\"},{\"id\":\"b\"},{\"id\":\"c\"},{\"id\":\"d\"}],"
            + "\"@odata.deltaLink\":\""
            + delta("$deltatoken=2")
            + "\"}");
    String why = "the inbox of Output out is closed for want of memory";
    var h =
        new TestHost<MsMailIn.Config>(config("from-now", false)) {
          @Override
          public void emit(String output, Message message) {
            super.emit(output, message);
            if (emitted.size() == 2) {
              backedUp = why; // the flow backs up while the page is being sent
            }
          }
        };
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    new MsMailIn().start(h);
    tick(h); // first run, quiet: place $deltatoken=1
    for (int i = 0; i < DeltaPoller.GIVE_UP_AFTER + 1; i++) {
      tick(h); // a, b sent; c refused, then refused again on every poll
    }
    assertThat(ids(h)).containsExactly("a", "b");
    String text =
        "Polling Microsoft Graph was refused room, so it keeps its place and tries again at the"
            + " next poll ("
            + why
            + ")";
    assertThat(h.alarm).isEqualTo(text);
    assertThat(h.logLines).filteredOn(l -> l.equals("warn: " + text)).hasSize(6);
    assertThat(h.failures).isEmpty(); // a busy flow never fails the trigger
    h.backedUp = null;
    tick(h);
    assertThat(ids(h)).containsExactly("a", "b", "c", "d");
    assertThat(h.alarm).isNull();
    assertThat(h.failures).isEmpty();
  }

  /** After the quiet first run, the saved link answers this page. */
  void savedLinkAnswersPage(String page) {
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s ->
            "1".equals(s.params().get("$deltatoken"))
                ? Reply.ok(page)
                : Reply.ok(
                    s.params().containsKey("$deltatoken")
                        ? "{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=2") + "\"}"
                        : "{\"value\":[],\"@odata.deltaLink\":\""
                            + delta("$deltatoken=1")
                            + "\"}"));
  }

  // ------------------------------------------------------- what only an operator can put right

  /** After the quiet first run, the saved link answers what {@code answer} says per call. */
  void savedLinkAnswers(java.util.function.IntFunction<Reply> answer) {
    var calls = new AtomicInteger();
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        s ->
            s.params().containsKey("$deltatoken")
                ? answer.apply(calls.incrementAndGet())
                : Reply.ok(
                    "{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=1") + "\"}"));
  }

  Reply fine() {
    return Reply.ok("{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=1") + "\"}");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(ints = {400, 403, 404, 405, 410})
  void aRefusedRequestKeepsTryingWithTheAlarmAndHealsByItself(int status) {
    var broken = new java.util.concurrent.atomic.AtomicBoolean(true);
    savedLinkAnswers(
        n -> broken.get() ? Reply.error(status, "someCode", "no") : fine());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    for (int i = 0; i < 12; i++) {
      tick(h);
      h.advance(java.time.Duration.ofMinutes(5));
    }
    if (status != 410) { // a 410 starts the saved place again, and fails on the second one
      assertThat(h.alarm).startsWith("Check that what 'Test node' watches").contains("" + status);
    }
    assertThat(h.failures).isEmpty();
    assertThat(h.registrationClosed).isFalse();
    broken.set(false);
    h.advance(java.time.Duration.ofMinutes(5));
    tick(h);
    assertThat(h.alarm).isNull();
  }

  @ParameterizedTest(name = "{0} is {1}")
  @CsvSource({
    "401, SIGN_IN",
    "302, NOT_NOW",
    "408, NOT_NOW",
    "409, NOT_NOW",
    "423, NOT_NOW",
    "425, NOT_NOW",
    "429, NOT_NOW",
    "500, NOT_NOW",
    "503, NOT_NOW",
    "599, NOT_NOW",
    "400, OPERATOR",
    "403, OPERATOR",
    "404, OPERATOR",
    "410, OPERATOR"
  })
  void eachGraphStatusHasItsKind(int status, DeltaPoller.Trouble kind) {
    var answer = new GraphException(status, "x", "y", "");
    assertThat(DeltaPoller.trouble(answer)).isEqualTo(kind);
    // the look-up of the account wraps Graph's answer
    assertThat(DeltaPoller.trouble(new com.modcron.node.NodeError("wrapped", answer)))
        .isEqualTo(kind);
  }

  @Test
  void whatIsNotKnownIsNotNowAndAnAnswerTooLargeIsForTheOperator() {
    assertThat(DeltaPoller.trouble(new com.modcron.node.NodeError("anything")))
        .isEqualTo(DeltaPoller.Trouble.NOT_NOW);
    assertThat(DeltaPoller.trouble(new GraphClient.Unreachable("cut off", null)))
        .isEqualTo(DeltaPoller.Trouble.UNREACHABLE);
    assertThat(DeltaPoller.trouble(new BadSetting("No service is chosen")))
        .isEqualTo(DeltaPoller.Trouble.OPERATOR);
    assertThat(DeltaPoller.trouble(new AnswerTooLarge("too large", null)))
        .isEqualTo(DeltaPoller.Trouble.OPERATOR);
  }

  // ------------------------------------------------------------------ the refused sign-in

  static final Reply REFUSED_TOKEN =
      Reply.error(401, "InvalidAuthenticationToken", "Access token has expired.");

  @Test
  void fiveRefusedSignInsStopThePollingWithoutFailingAndTheAlarmStays() {
    var refused = new java.util.concurrent.atomic.AtomicBoolean(true);
    savedLinkAnswers(n -> refused.get() ? REFUSED_TOKEN : fine());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    int before = graph.seen.size();
    tick(h);
    assertThat(graph.seen.size() - before).isEqualTo(2); // once more with a current token
    assertThat(h.alarm)
        .startsWith(
            "Graph refused the sign-in of the service 'conn'. Sign the service in again in Settings"
                + " › Services. (Graph answered 401");
    for (int i = 2; i <= 5; i++) {
      later(h);
    }
    assertThat(h.alarm)
        .startsWith(
            "Polling has stopped after 5 refused sign-ins: sign in on the service 'conn' again,"
                + " and the trigger goes on by itself.");
    // what to do is inside what the server shows of an alarm
    assertThat(h.alarm.indexOf("by itself") + "by itself".length()).isLessThan(200);
    assertThat(h.failures).isEmpty();
    int calls = graph.seen.size();
    h.alarm = null; // a disable ends the alarm in the engine
    h.advance(java.time.Duration.ofHours(1));
    tick(h);
    assertThat(graph.seen).hasSize(calls);
    assertThat(h.alarm).startsWith("Polling has stopped after 5");
  }

  @Test
  void afterOneRefusalASignedOutServiceCountsNothingAndGoesOnAfterTheSignIn() {
    var refused = new java.util.concurrent.atomic.AtomicBoolean();
    savedLinkAnswers(n -> refused.get() ? REFUSED_TOKEN : fine());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    refused.set(true);
    tick(h); // the one refusal
    String token = h.secrets.remove("conn"); // and the server signs the service out
    int calls = graph.seen.size();
    for (int i = 0; i < 12; i++) {
      tick(h);
    }
    String why =
        "Microsoft 365 is not signed in: open the service 'conn' in Settings › Services and"
            + " press Sign in. The trigger goes on by itself after that.";
    assertThat(graph.seen).hasSize(calls);
    assertThat(h.alarm).isEqualTo(why);
    assertThat(h.logLines).filteredOn(l -> l.equals("warn: " + why)).hasSize(1);
    assertThat(h.logLines).noneMatch(l -> l.contains("Polling has stopped"));
    refused.set(false);
    h.secrets.put("conn", token); // signed in again
    tick(h);
    assertThat(graph.seen.size()).isGreaterThan(calls);
    assertThat(h.alarm).isNull();
  }

  static final String SIGNED_OUT =
      "Microsoft 365 is not signed in: open the service 'conn' in Settings › Services and"
          + " press Sign in. The trigger goes on by itself after that.";

  @Test
  void theCountOfRefusalsIsKeptOverASignedOutSpell() {
    var refused = new java.util.concurrent.atomic.AtomicBoolean();
    savedLinkAnswers(n -> refused.get() ? REFUSED_TOKEN : fine());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    refused.set(true);
    for (int i = 1; i < DeltaPoller.GIVE_UP_AFTER; i++) {
      later(h);
    }
    String token = h.secrets.remove("conn");
    tick(h);
    tick(h);
    h.secrets.put("conn", token);
    assertThat(h.logLines).noneMatch(l -> l.contains("Polling has stopped"));
    later(h); // the fifth refusal
    assertThat(h.alarm).startsWith("Polling has stopped after 5 refused sign-ins");
  }

  @Test
  void everySignedOutPollRaisesTheAlarmAndEverySpellIsSaidInTheLogAgain() {
    var answer = new java.util.concurrent.atomic.AtomicReference<>(fine());
    savedLinkAnswers(n -> answer.get());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    String token = h.secrets.remove("conn");
    tick(h);
    h.alarm = null; // a disable ends the alarm in the engine
    tick(h);
    assertThat(h.alarm).isEqualTo(SIGNED_OUT);
    assertThat(h.logLines).filteredOn(l -> l.equals("warn: " + SIGNED_OUT)).hasSize(1);
    h.secrets.put("conn", token);
    tick(h); // a poll that works
    h.secrets.remove("conn");
    tick(h);
    assertThat(h.logLines).filteredOn(l -> l.equals("warn: " + SIGNED_OUT)).hasSize(2);
    h.secrets.put("conn", token);
    answer.set(Reply.error(404, "x", "y")); // other trouble, no poll that works
    tick(h);
    h.advance(java.time.Duration.ofMinutes(15));
    h.secrets.remove("conn");
    tick(h);
    assertThat(h.logLines).filteredOn(l -> l.equals("warn: " + SIGNED_OUT)).hasSize(3);
  }

  @Test
  void aServiceSignedOutDuringAnOutageIsNotSaidToHaveReachedGraph() {
    var answer = new java.util.concurrent.atomic.AtomicReference<>(fine());
    savedLinkAnswers(n -> answer.get());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    answer.set(Reply.error(500, "x", "y"));
    tick(h);
    h.advance(java.time.Duration.ofMinutes(15));
    String token = h.secrets.remove("conn");
    tick(h);
    assertThat(h.alarm).isEqualTo(SIGNED_OUT);
    assertThat(h.logLines).noneMatch(l -> l.contains("reached Microsoft Graph again"));
    h.secrets.put("conn", token);
    answer.set(fine());
    tick(h);
    assertThat(h.logLines)
        .filteredOn(l -> l.startsWith("info: Test node reached Microsoft Graph again"))
        .hasSize(1);
  }

  /** A tick after any wait between two tries is over. */
  static void later(TestHost<?> h) {
    h.advance(java.time.Duration.ofMinutes(15));
    tick(h);
  }

  @Test
  void theTriesAreSpreadOverTheSpanOfTheReleasedVersionAndOnlyThenItStops() {
    var asked = new java.util.concurrent.atomic.AtomicInteger();
    savedLinkAnswers(
        n -> {
          asked.set(n);
          return REFUSED_TOKEN;
        });
    var h = started(new MsMailIn(), every(10));
    tick(h); // first run
    var tried = new java.util.ArrayList<Integer>();
    for (int t = 0; t <= 900; t += 10) {
      int before = asked.get();
      tick(h);
      if (asked.get() > before) {
        tried.add(t);
      }
      h.advance(java.time.Duration.ofSeconds(10));
    }
    assertThat(tried).containsExactly(0, 10, 170, 330, 500);
    assertThat(h.alarm).startsWith("Polling has stopped after 5 refused sign-ins");
  }

  @Test
  void atSixtySecondsTheLastTryComesAfterTwentyTwoMinutes() {
    var asked = new java.util.concurrent.atomic.AtomicInteger();
    savedLinkAnswers(
        n -> {
          asked.set(n);
          return REFUSED_TOKEN;
        });
    var h = started(new MsMailIn(), every(60));
    tick(h); // first run
    var tried = new java.util.ArrayList<Integer>();
    for (int t = 0; t <= 1800; t += 60) {
      int before = asked.get();
      tick(h);
      if (asked.get() > before) {
        tried.add(t);
      }
      h.advance(java.time.Duration.ofSeconds(60));
    }
    assertThat(tried).containsExactly(0, 60, 480, 900, 1320);
  }

  @Test
  void aCorrectedSignInIsTriedAtTheNextTickNotAfterTheWait() {
    var refused = new java.util.concurrent.atomic.AtomicBoolean(true);
    savedLinkAnswers(n -> refused.get() ? REFUSED_TOKEN : fine());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    tick(h);
    tick(h); // the second refusal: now a wait of minutes
    int calls = graph.seen.size();
    tick(h);
    assertThat(graph.seen).hasSize(calls);
    refused.set(false);
    h.secrets.put("conn", "another-token");
    tick(h);
    assertThat(graph.seen.size()).isGreaterThan(calls);
    assertThat(h.alarm).isNull();
  }

  @Test
  void atAnIntervalOfOneHundredAndFiftySecondsRefusalsNeverStopThePolling() {
    var asked = new java.util.concurrent.atomic.AtomicInteger();
    var refused = new java.util.concurrent.atomic.AtomicBoolean(true);
    savedLinkAnswers(
        n -> {
          asked.set(n);
          return refused.get() ? REFUSED_TOKEN : fine();
        });
    var h = started(new MsMailIn(), every(150));
    tick(h); // first run
    for (int i = 0; i < 12; i++) {
      h.advance(java.time.Duration.ofSeconds(150));
      tick(h);
    }
    assertThat(asked.get()).isEqualTo(24); // every tick: the call and its one repeat
    String why =
        "Graph refused the sign-in of the service 'conn'; the trigger tries again every 2 minutes"
            + " 30 seconds.";
    assertThat(h.alarm).startsWith(why);
    assertThat(h.logLines).filteredOn(l -> l.startsWith("warn: " + why)).hasSize(1);
    refused.set(false);
    tick(h);
    assertThat(h.alarm).isNull();
    assertThat(h.logLines)
        .contains("info: The sign-in of the service 'conn' is no longer refused");
  }

  /** A new token and a tick: a try that does not wait. */
  static void renewedTick(TestHost<?> h, String token) {
    h.secrets.put("conn", token);
    tick(h);
  }

  @Test
  void fiveRefusalsBeforeTheSpanIsOverDoNotStopThePolling() {
    savedLinkAnswers(n -> REFUSED_TOKEN);
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    tick(h);
    tick(h);
    for (int i = 1; i <= 4; i++) {
      renewedTick(h, "token-" + i);
    }
    assertThat(h.logLines).noneMatch(l -> l.contains("Polling has stopped"));
    later(h);
    later(h);
    assertThat(h.alarm).startsWith("Polling has stopped after");
  }

  @Test
  void theSpanCountsFromTheFirstRefusalSinceThePollThatWorked() {
    var refused = new java.util.concurrent.atomic.AtomicBoolean(true);
    savedLinkAnswers(n -> refused.get() ? REFUSED_TOKEN : fine());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    tick(h);
    tick(h);
    refused.set(false);
    renewedTick(h, "token-works");
    assertThat(h.alarm).isNull();
    h.advance(java.time.Duration.ofHours(1));
    refused.set(true);
    tick(h);
    tick(h);
    for (int i = 1; i <= 4; i++) {
      renewedTick(h, "token-" + i);
    }
    assertThat(h.logLines).noneMatch(l -> l.contains("Polling has stopped"));
  }

  @Test
  void aStoppedTriggerWithNoTokenForNowMakesNoCallAndBeginsNoOutage() {
    savedLinkAnswers(n -> REFUSED_TOKEN);
    var down = new java.util.concurrent.atomic.AtomicBoolean();
    var h =
        new TestHost<MsMailIn.Config>(config("from-now", false)) {
          @Override
          public String accessToken(String serviceName) throws com.modcron.node.NodeError {
            if (down.get()) {
              throw new com.modcron.node.NodeError("the provider does not answer");
            }
            return super.accessToken(serviceName);
          }
        };
    h.clock = clock;
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    new MsMailIn().start(h);
    tick(h); // first run
    for (int i = 0; i < DeltaPoller.GIVE_UP_AFTER; i++) {
      later(h);
    }
    int calls = graph.seen.size();
    down.set(true);
    tick(h);
    later(h);
    assertThat(graph.seen).hasSize(calls);
    assertThat(h.alarm).startsWith("Polling has stopped after");
    assertThat(h.logLines).noneMatch(l -> l.contains("has not reached Microsoft Graph"));
  }

  @Test
  void anOperatorsAnswerToTheOneTryLiftsTheStop() {
    var answer = new java.util.concurrent.atomic.AtomicReference<>(REFUSED_TOKEN);
    savedLinkAnswers(n -> answer.get());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    for (int i = 0; i < DeltaPoller.GIVE_UP_AFTER; i++) {
      later(h);
    }
    answer.set(Reply.error(404, "x", "y"));
    renewedTick(h, "another-token");
    answer.set(REFUSED_TOKEN);
    later(h);
    assertThat(h.alarm).startsWith("Graph refused the sign-in");
  }

  @Test
  void anOutageAfterARefusalKeepsItsOwnAlarmWhileItWaits() {
    DeltaPoller.jitter = () -> 1.0;
    var answer = new java.util.concurrent.atomic.AtomicReference<>(REFUSED_TOKEN);
    savedLinkAnswers(n -> answer.get());
    var h = started(new MsMailIn(), every(10));
    tick(h); // first run
    tick(h);
    h.advance(java.time.Duration.ofSeconds(10));
    tick(h); // the second refusal: a wait between tries begins
    h.advance(java.time.Duration.ofMinutes(3));
    answer.set(Reply.error(500, "x", "y"));
    for (int i = 0; i < 5; i++) {
      tick(h);
      h.advance(java.time.Duration.ofMinutes(1));
    }
    tick(h); // the sixth failure in a row: the next try is about a minute off
    h.advance(java.time.Duration.ofSeconds(10));
    tick(h);
    assertThat(h.alarm).contains("has had no usable answer from Microsoft Graph since");
  }

  @Test
  void aNewSignInStartsAStoppedTriggerAgainWithoutAReset() {
    var refused = new java.util.concurrent.atomic.AtomicBoolean(true);
    savedLinkAnswers(n -> refused.get() ? REFUSED_TOKEN : fine());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    for (int i = 0; i < DeltaPoller.GIVE_UP_AFTER; i++) {
      later(h);
    }
    int calls = graph.seen.size();
    for (int i = 0; i < 30; i++) {
      tick(h);
    }
    assertThat(graph.seen).hasSize(calls); // the same sign-in: nothing is sent
    refused.set(false);
    h.secrets.put("conn", "another-token");
    tick(h);
    assertThat(graph.seen.size()).isGreaterThan(calls);
    assertThat(h.alarm).isNull();
  }

  @Test
  void aNewTokenBuysOneTryAfterTheStopAndARefusalKeepsItStoppedQuietly() {
    var asked = new java.util.concurrent.atomic.AtomicInteger();
    var refused = new java.util.concurrent.atomic.AtomicBoolean(true);
    savedLinkAnswers(
        n -> {
          asked.set(n);
          return refused.get() ? REFUSED_TOKEN : fine();
        });
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    for (int i = 0; i < DeltaPoller.GIVE_UP_AFTER; i++) {
      later(h);
    }
    int before = asked.get();
    long warned = h.logLines.stream().filter(l -> l.startsWith("warn: ")).count();
    h.secrets.put("conn", "another-token");
    for (int i = 0; i < 4; i++) {
      tick(h);
    }
    assertThat(asked.get() - before).isEqualTo(2); // one poll: the call and its one repeat
    assertThat(h.alarm).startsWith("Polling has stopped after 5 refused sign-ins");
    assertThat(h.logLines).filteredOn(l -> l.startsWith("error: Polling has stopped")).hasSize(1);
    assertThat(h.logLines.stream().filter(l -> l.startsWith("warn: ")).count()).isEqualTo(warned);
    refused.set(false);
    h.secrets.put("conn", "a-third-token");
    tick(h);
    assertThat(h.alarm).isNull();
    assertThat(h.logLines)
        .contains("info: The sign-in of the service 'conn' is no longer refused: polling again");
  }

  @Test
  void aRenewedTokenDoesNotStartTheCountAgain() {
    savedLinkAnswers(n -> REFUSED_TOKEN);
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    for (int i = 1; i < DeltaPoller.GIVE_UP_AFTER; i++) {
      later(h);
    }
    h.secrets.put("conn", "another-token");
    later(h);
    assertThat(h.alarm).startsWith("Polling has stopped after 5 refused sign-ins");
  }

  @ParameterizedTest(name = "{0} at the one try")
  @CsvSource({"500", "404"})
  void aTryWithANewTokenThatGetsNoVerdictGoesOnLater(int status) {
    var answer = new java.util.concurrent.atomic.AtomicReference<>(REFUSED_TOKEN);
    savedLinkAnswers(n -> answer.get());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    for (int i = 0; i < DeltaPoller.GIVE_UP_AFTER; i++) {
      later(h);
    }
    answer.set(Reply.error(status, "x", "y"));
    h.secrets.put("conn", "another-token");
    tick(h);
    assertThat(h.alarm).doesNotStartWith("Polling has stopped");
    answer.set(fine());
    h.advance(java.time.Duration.ofMinutes(15));
    tick(h);
    assertThat(h.alarm).isNull();
  }

  @Test
  void aSignInThatComesDuringTheLastRefusedPollStillCountsAsNew() {
    var seen = new java.util.concurrent.atomic.AtomicInteger();
    var host = new java.util.concurrent.atomic.AtomicReference<TestHost<?>>();
    savedLinkAnswers(
        n -> {
          // the second request of the fifth poll: the new sign-in arrives as it is refused
          if (seen.incrementAndGet() == 2 * DeltaPoller.GIVE_UP_AFTER) {
            host.get().secrets.put("conn", "another-token");
          }
          return REFUSED_TOKEN;
        });
    var h = started(new MsMailIn(), config("from-now", false));
    host.set(h);
    tick(h); // first run
    for (int i = 0; i < DeltaPoller.GIVE_UP_AFTER; i++) {
      later(h);
    }
    assertThat(h.alarm).startsWith("Polling has stopped");
    int calls = graph.seen.size();
    tick(h);
    assertThat(graph.seen.size()).isGreaterThan(calls);
  }

  @Test
  void aStoppedTriggerOfASignedOutServiceWaitsAndStartsWithTheSignIn() {
    var refused = new java.util.concurrent.atomic.AtomicBoolean(true);
    savedLinkAnswers(n -> refused.get() ? REFUSED_TOKEN : fine());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    for (int i = 0; i < DeltaPoller.GIVE_UP_AFTER; i++) {
      later(h);
    }
    h.secrets.remove("conn");
    int calls = graph.seen.size();
    tick(h);
    tick(h);
    assertThat(graph.seen).hasSize(calls);
    assertThat(h.alarm).isEqualTo(SIGNED_OUT);
    assertThat(h.logLines).noneMatch(l -> l.contains("reached Microsoft Graph again"));
    refused.set(false);
    h.secrets.put("conn", "another-token");
    tick(h);
    assertThat(h.alarm).isNull();
  }

  @Test
  void aPollByHandThatWorksStartsThePollingAgain() throws Exception {
    var refused = new java.util.concurrent.atomic.AtomicBoolean(true);
    savedLinkAnswers(n -> refused.get() ? REFUSED_TOKEN : fine());
    var node = new MsMailIn();
    var h = started(node, config("from-now", false));
    for (int i = 0; i < 6; i++) {
      later(h);
    }
    org.junit.jupiter.api.Assertions.assertThrows(
        com.modcron.node.NodeError.class, () -> node.trigger(h, null));
    refused.set(false);
    node.trigger(h, null);
    assertThat(h.alarm).isNull();
    int calls = graph.seen.size();
    tick(h);
    assertThat(graph.seen.size()).isGreaterThan(calls);
  }

  @ParameterizedTest(name = "{0} between: stops = {1}")
  @CsvSource({"500, true", "dropped, true", "404, false"})
  void anOutageDoesNotResetTheCountOfRefusalsButAnOperatorsAnswerDoes(
      String between, boolean stops) {
    var now = new java.util.concurrent.atomic.AtomicReference<>("401");
    savedLinkAnswers(
        n -> {
          // a whole poll gets the same answer, however often it asks
          return switch (now.get()) {
            case "401" -> REFUSED_TOKEN;
            case "dropped" -> throw new RuntimeException("drop the connection");
            default -> Reply.error(Integer.parseInt(now.get()), "x", "y");
          };
        });
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    for (int i = 1; i <= 6; i++) {
      now.set(i == 3 ? between : "401");
      tick(h);
      if (i == 3) {
        assertThat(h.alarm)
            .contains(
                switch (between) {
                  case "dropped" -> "has not reached Microsoft Graph since";
                  case "500" -> "has had no usable answer from Microsoft Graph since";
                  default -> "Check that what 'Test node' watches";
                });
      }
      h.advance(java.time.Duration.ofMinutes(15));
    }
    assertThat(h.logLines.stream().anyMatch(l -> l.startsWith("error: Polling has stopped")))
        .isEqualTo(stops);
  }

  // ------------------------------------------------------------------------- the waits

  /** The seconds a long outage of this answer makes the trigger wait, at the longest jitter. */
  String longestWait(Reply answer) {
    DeltaPoller.jitter = () -> 1.2;
    savedLinkAnswers(n -> answer);
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    for (int i = 0; i < 12; i++) {
      tick(h);
      h.advance(java.time.Duration.ofMinutes(15));
    }
    String line =
        h.logLines.stream().filter(l -> l.contains("next ")).reduce((a, b) -> b).orElseThrow();
    return line.replaceAll("(?s).*?next (?:in |try in )about (\\d+) s.*", "$1");
  }

  @ParameterizedTest(name = "{0}: {1} s")
  @CsvSource({"503, 900", "404, 300"})
  void theWaitHasItsOwnBoundForEachKind(int status, String seconds) {
    assertThat(longestWait(Reply.error(status, "x", "y"))).isEqualTo(seconds);
  }

  @Test
  void whileGraphCannotBeReachedTheWaitIsAtMostAMinute() throws Exception {
    DeltaPoller.jitter = () -> 1.2;
    savedLinkAnswers(n -> fine());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    graph.down();
    for (int i = 0; i < 12; i++) {
      tick(h);
      h.advance(java.time.Duration.ofMinutes(15));
    }
    assertThat(h.logLines.getLast()).contains("next in about 60 s");
  }

  @ParameterizedTest(name = "Retry-After {0}: still waiting after {1} s, polls after {2} s")
  @CsvSource({"600, 500, 600", "7200, 800, 900"})
  void aLongRetryAfterIsObeyedUpToFifteenMinutes(int asked, int early, int due) {
    clock = java.time.Clock.fixed(Instant.parse("2026-12-03T01:00:00Z"), java.time.ZoneOffset.UTC);
    var broken = new java.util.concurrent.atomic.AtomicBoolean(true);
    savedLinkAnswers(
        n ->
            broken.get()
                ? new Reply(429, "{}".getBytes(), java.util.Map.of("Retry-After", "" + asked))
                : fine());
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    int before = graph.seen.size();
    tick(h);
    assertThat(graph.seen.size() - before).isEqualTo(1); // not tried again sooner inside the call
    broken.set(false);
    h.advance(java.time.Duration.ofSeconds(early));
    tick(h);
    assertThat(graph.seen.size() - before).isEqualTo(1);
    h.advance(java.time.Duration.ofSeconds(due - early));
    tick(h);
    assertThat(graph.seen.size() - before).isGreaterThan(1);
  }

  /** Ticks are a minute apart: the tick at 120 s is nearer to 130 s but is too early. */
  @Test
  void aRetryAfterThatFallsBetweenTicksIsNotShortened() {
    clock = java.time.Clock.fixed(Instant.parse("2026-12-03T01:00:00Z"), java.time.ZoneOffset.UTC);
    savedLinkAnswers(
        n -> new Reply(429, "{}".getBytes(), java.util.Map.of("Retry-After", "130")));
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    tick(h);
    int calls = graph.seen.size();
    h.advance(java.time.Duration.ofSeconds(120));
    tick(h);
    assertThat(graph.seen).hasSize(calls);
    h.advance(java.time.Duration.ofSeconds(60));
    tick(h);
    assertThat(graph.seen.size()).isGreaterThan(calls);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(ints = {401, 404})
  void theAlarmIsNotEndedAndRaisedAgainWhileTheErrorLasts(int status) {
    savedLinkAnswers(n -> Reply.error(status, "x", "y"));
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    int cleared = h.alarmsCleared.get();
    for (int i = 0; i < 4; i++) {
      tick(h);
      h.advance(java.time.Duration.ofMinutes(5));
    }
    assertThat(h.alarm).isNotNull();
    assertThat(h.alarmsCleared).hasValue(cleared);
  }

  @Test
  void theReasonInTheRefusedRoomLineHasNoFullStopBeforeTheBracket() {
    assertThat(DeltaPoller.busyText(new com.modcron.node.Overloaded("No memory. Add some.")))
        .endsWith("at the next poll (No memory. Add some)");
  }

  @Test
  void noServiceChosenSaysToChangeTheSettings() {
    var h = new TestHost<>(new MsMailIn.Config(null, "me", "inbox", 60, "from-now", false, null));
    h.recordFailures = true;
    new MsMailIn().start(h);
    tick(h);
    assertThat(h.alarm)
        .isEqualTo("Change the settings of 'Test node' and deploy: No service is chosen");
    assertThat(h.failures).isEmpty();
  }

  @Test
  void aSuccessAnswerThatIsNotJsonIsNotNow() {
    savedLinkAnswers(
        n ->
            new Reply(
                200,
                "<html>Please log in to the hotel wifi</html>".getBytes(),
                java.util.Map.of("Content-Type", "text/html")));
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    for (int i = 0; i < 8; i++) {
      tick(h);
      h.advance(java.time.Duration.ofMinutes(15));
    }
    assertThat(h.failures).isEmpty();
    assertThat(h.alarm).contains("no usable answer from Microsoft Graph", "not JSON");
  }

  // ------------------------------------------------- outages and sign-in (poller rule)

  long count(TestHost<?> h, String prefix) {
    return h.logLines.stream().filter(l -> l.startsWith(prefix)).count();
  }

  @Test
  void anOutageNeverFailsTheTriggerAndLogsOneLineAtItsStartAndOneAtItsEnd() throws Exception {
    savedLinkAnswers(
        n -> Reply.ok("{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=1") + "\"}"));
    clock = java.time.Clock.fixed(Instant.parse("2026-12-03T01:02:00Z"), java.time.ZoneOffset.UTC);
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run
    graph.down();
    for (int i = 0; i < 10; i++) {
      tick(h);
      h.advance(java.time.Duration.ofMinutes(15)); // past any back-off, so each tick polls
    }
    assertThat(h.failures).isEmpty();
    assertThat(count(h, "warn: Could not reach Microsoft Graph")).isEqualTo(10);
    assertThat(h.logLines.stream().filter(l -> l.startsWith("error: ")))
        .singleElement()
        .asString()
        .startsWith(
            "error: Test node has not reached Microsoft Graph since 01:02 UTC (Graph could not be"
                + " reached")
        .endsWith("; still retrying");
    // The node's alarm is raised on every failed try, always saying since when, and stays up.
    assertThat(h.alarms)
        .hasSize(10)
        .allMatch(a -> a.startsWith("Test node has not reached Microsoft Graph since 01:02 UTC ("));
    assertThat(h.alarm).isNotNull();
    int cleared = h.alarmsCleared.get();
    graph.up();
    tick(h);
    assertThat(h.logLines.stream().filter(l -> l.startsWith("info: Test node reached")))
        .containsExactly("info: Test node reached Microsoft Graph again after 150 minutes");
    assertThat(h.alarm).isNull();
    assertThat(h.alarmsCleared.get()).isGreaterThan(cleared);
    tick(h);
    assertThat(count(h, "info: Test node reached")).isEqualTo(1);
    assertThat(h.failures).isEmpty();
  }

  @Test
  void anyServerErrorWith500IncludedIsAnOutageNotStuck() {
    for (int status : new int[] {500, 501, 502, 503, 504, 507, 599}) {
      assertThat(DeltaPoller.trouble(new GraphException(status, "x", "y", "")))
          .as("status " + status)
          .isEqualTo(DeltaPoller.Trouble.NOT_NOW);
    }
    savedLinkAnswers(n -> Reply.error(500, "generalException", "broken"));
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    for (int i = 0; i < 8; i++) {
      tick(h);
      h.advance(java.time.Duration.ofMinutes(15));
    }
    assertThat(h.failures).isEmpty();
    assertThat(h.alarm).contains("no usable answer from Microsoft Graph");
  }

  /**
   * The engine ends a node's alarm when it is disabled but keeps the listener; an outage that
   * outlasts a disable and enable raises it again at the next failed try.
   */
  @Test
  void anAlarmEndedByTheEngineComesBackAtTheNextFailedTry() throws Exception {
    savedLinkAnswers(n -> Reply.error(503, "serviceNotAvailable", "later"));
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h); // first run (the start path works)
    tick(h);
    assertThat(h.alarm).isNotNull();
    h.alarm = null; // disable: the engine ends the alarm; enable: the same poller goes on
    h.advance(java.time.Duration.ofMinutes(15));
    tick(h);
    assertThat(h.alarm)
        .startsWith("Test node has had no usable answer from Microsoft Graph since");
    assertThat(count(h, "error: ")).isEqualTo(1); // one error line for the whole outage
  }

  @Test
  void everyGoodPollClearsTheAlarm() {
    savedLinkAnswers(
        n -> Reply.ok("{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=1") + "\"}"));
    var h = started(new MsMailIn(), config("from-now", false));
    tick(h);
    tick(h);
    tick(h);
    assertThat(h.alarmsCleared).hasValue(3);
    assertThat(h.alarms).isEmpty();
  }

  @Test
  void aSignInThatComesBackClearsTheAlarmAndStartsTheCountAgain() {
    var h = new TestHost<>(config("from-now", false)); // not signed in: no token
    h.recordFailures = true;
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages/delta",
        Reply.ok("{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=1") + "\"}"));
    new MsMailIn().start(h);
    for (int i = 0; i < 4; i++) {
      tick(h);
    }
    assertThat(h.alarm).isNotNull();
    h.secrets.put("conn", "tok"); // signed in again
    tick(h);
    assertThat(h.alarm).isNull();
    h.secrets.remove("conn");
    for (int i = 0; i < 4; i++) {
      tick(h);
    }
    assertThat(h.failures).isEmpty();
  }

  @Test
  void theEnginesNeedsSigningInIsASignedOutServiceByType() {
    assertThat(
            DeltaPoller.trouble(
                new com.modcron.node.NeedsSigningIn("conn", "anything, in any words")))
        .isEqualTo(DeltaPoller.Trouble.SIGNED_OUT);
  }

  @Test
  void triggeredByHandDuringAnOutageItTriesAtOnceAndReportsTheRealError() throws Exception {
    var node = new MsMailIn();
    savedLinkAnswers(
        n -> Reply.ok("{\"value\":[],\"@odata.deltaLink\":\"" + delta("$deltatoken=1") + "\"}"));
    var h = started(node, config("from-now", false));
    tick(h);
    graph.down();
    for (int i = 0; i < 8; i++) {
      tick(h); // the waits grow beyond the interval: later ticks are skipped
    }
    assertThatThrownBy(() -> node.trigger(h, null))
        .isInstanceOf(com.modcron.node.NodeError.class)
        .hasMessageStartingWith("Graph could not be reached");
    graph.up();
    node.trigger(h, null);
    assertThat(count(h, "info: Test node reached Microsoft Graph again")).isEqualTo(1);
    assertThat(h.failures).isEmpty();
  }

  /** A listener gone stale during a reset refuses the alarm: a failed poll ends quietly. */
  @Test
  void aStaleHostThatRefusesTheAlarmEndsAFailedPollQuietly() throws Exception {
    savedLinkAnswers(n -> Reply.error(503, "serviceNotAvailable", "later"));
    var h =
        new TestHost<>(config("from-now", false)) {
          @Override
          public void alarm(String text) {
            throw new com.modcron.node.TriggerDisabled("stale");
          }
        };
    h.clock = clock;
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    new MsMailIn().start(h);
    tick(h); // first run
    var uncaught = new java.util.concurrent.atomic.AtomicReference<Throwable>();
    Thread t =
        Thread.ofVirtual()
            .uncaughtExceptionHandler((th, e) -> uncaught.set(e))
            .start(() -> tick(h));
    t.join();
    assertThat(uncaught.get()).isNull();
  }

  /**
   * A token the server could not give (any words) is an outage by type, not "stuck": the
   * node's alarm and a back-off, never a failed trigger after five polls.
   */
  @Test
  void aTokenTheServerCouldNotGiveIsAnOutageByTypeWhateverItsWords() {
    var h =
        new TestHost<>(config("from-now", false)) {
          @Override
          public String accessToken(String serviceName) throws com.modcron.node.NodeError {
            throw new com.modcron.node.NodeError(
                "Service 'conn' could not give a token now: the provider is down; tried again from"
                    + " 12:40");
          }
        };
    h.clock = clock;
    h.recordFailures = true;
    new MsMailIn().start(h);
    for (int i = 0; i < 12; i++) {
      tick(h);
    }
    assertThat(h.failures).as("never fails the trigger").isEmpty();
    assertThat(h.alarm).as("the alarm says so").isNotNull().contains("could not give a token");
  }

  @Test
  void theTokenFailureKeepsItsMessageForNodesThatPutItOnTheErrorOutput() {
    var h = new TestHost<>(config("from-now", false));
    var failure =
        org.junit.jupiter.api.Assertions.assertThrows(
            TokenUnavailable.class,
            () ->
                GraphClients.tokens(
                        new TestHost<>(config("from-now", false)) {
                          @Override
                          public String accessToken(String n) throws com.modcron.node.NodeError {
                            throw new com.modcron.node.NodeError("anything at all");
                          }
                        },
                        "conn")
                    .accessToken());
    assertThat(failure.getMessage()).isEqualTo("anything at all");
    assertThat(DeltaPoller.trouble(failure)).isEqualTo(DeltaPoller.Trouble.UNREACHABLE);
    assertThat(h).isNotNull();
  }
}
