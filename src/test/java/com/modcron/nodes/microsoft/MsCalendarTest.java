// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.NodeError;
import com.modcron.node.ScheduledRun;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class MsCalendarTest {
  FakeGraph graph;
  final MsCalendar node = new MsCalendar();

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

  static final class F {
    String operation, owner = "me", calendar, eventId = "{{payload.id}}", start, end, timeZone;
    String subject, body, bodyType, location, comment, extra, resultPath;
    Integer top = 50, minutes;
    List<String> attendees;
    Boolean allDay, onlineMeeting, sendResponse;
  }

  static MsCalendar.Config config(String op, java.util.function.Consumer<F> set) {
    F f = new F();
    f.operation = op;
    set.accept(f);
    return new MsCalendar.Config(
        "conn",
        f.operation,
        f.owner,
        f.calendar,
        f.eventId,
        f.start,
        f.end,
        f.timeZone,
        f.top,
        f.subject,
        f.body,
        f.bodyType,
        f.location,
        f.attendees,
        f.allDay,
        f.onlineMeeting,
        f.comment,
        f.sendResponse,
        f.minutes,
        f.extra,
        f.resultPath);
  }

  JsonNode run(MsCalendar.Config c, String payload) throws Exception {
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    var out = node.onMessage(TestMessage.of(payload), h);
    return out.emissions().getFirst().message().payload();
  }

  @Test
  void listsAnEventRangeAsACalendarViewInATimeZone() throws Exception {
    graph.on(
        "GET",
        "/me/calendar/calendarView",
        Reply.ok("{\"value\":[{\"id\":\"e1\"},{\"id\":\"e2\"}]}"));
    var c =
        config(
            "list",
            f -> {
              f.start = "{{payload.from}}";
              f.end = "2026-12-04T00:00:00";
              f.timeZone = "Europe/London";
            });
    var p = run(c, "{\"from\":\"2026-12-03T00:00:00\"}");
    assertThat(p.get("count").asInt()).isEqualTo(2);
    var s = graph.seen.getFirst();
    assertThat(s.params())
        .containsEntry("startDateTime", "2026-12-03T00:00:00")
        .containsEntry("endDateTime", "2026-12-04T00:00:00");
    assertThat(s.headers().get("prefer")).isEqualTo("outlook.timezone=\"Europe/London\"");
  }

  @Test
  void listsAllEventsOfASpecificCalendarWhenThereIsNoRange() throws Exception {
    graph.on("GET", "/me/calendars/cal1/events", Reply.ok("{\"value\":[{\"id\":\"e1\"}]}"));
    assertThat(run(config("list", f -> f.calendar = "cal1"), "{}").get("count").asInt())
        .isEqualTo(1);
    assertThatThrownBy(() -> run(config("list", f -> f.start = "2026-12-03T00:00:00"), "{}"))
        .hasMessageContaining("both a start and an end");
  }

  @Test
  void getsUpdatesAndDeletesByTheIdInThePayload() throws Exception {
    graph.on("GET", "/me/events/e1", Reply.ok("{\"id\":\"e1\",\"subject\":\"Lunch\"}"));
    graph.on("PATCH", "/me/events/e1", Reply.ok("{\"id\":\"e1\",\"subject\":\"Dinner\"}"));
    graph.on("DELETE", "/me/events/e1", Reply.empty(204));
    assertThat(run(config("get", f -> {}), "{\"id\":\"e1\"}").get("subject").asString())
        .isEqualTo("Lunch");
    var upd =
        config(
            "update",
            f -> {
              f.subject = "Dinner";
              f.start = "2026-12-03T19:00:00";
              f.location = "Pub";
            });
    assertThat(run(upd, "{\"id\":\"e1\"}").get("subject").asString()).isEqualTo("Dinner");
    var body = graph.requests("PATCH", "/me/events/e1").getFirst().body();
    assertThat(body.get("start").get("dateTime").asString()).isEqualTo("2026-12-03T19:00:00");
    assertThat(body.get("start").get("timeZone").asString()).isEqualTo("UTC");
    assertThat(body.get("location").get("displayName").asString()).isEqualTo("Pub");
    assertThat(body.has("end")).isFalse();
    assertThat(run(config("delete", f -> {}), "{\"id\":\"e1\"}").get("ok").asBoolean()).isTrue();
    assertThatThrownBy(() -> run(config("update", f -> {}), "{\"id\":\"e1\"}"))
        .hasMessageContaining("nothing to update");
    assertThatThrownBy(() -> run(config("get", f -> {}), "{}")).hasMessageContaining("no event id");
  }

  @Test
  void createsAnEventWithAttendeesAndATeamsMeeting() throws Exception {
    graph.on("POST", "/me/calendar/events", Reply.json(201, "{\"id\":\"new\"}"));
    var c =
        config(
            "create",
            f -> {
              f.subject = "Planning {{payload.n}}";
              f.body = "Agenda";
              f.start = "2026-12-03T10:00:00";
              f.end = "2026-12-03T11:00:00";
              f.timeZone = "UTC";
              f.attendees = List.of("a@x.com", "{{payload.b}}");
              f.onlineMeeting = true;
              f.extra = "{\"showAs\":\"busy\"}";
            });
    assertThat(run(c, "{\"n\":2,\"b\":\"b@x.com\"}").get("id").asString()).isEqualTo("new");
    var body = graph.requests("POST", "/me/calendar/events").getFirst().body();
    assertThat(body.get("subject").asString()).isEqualTo("Planning 2");
    assertThat(body.get("attendees")).hasSize(2);
    assertThat(body.get("attendees").get(1).get("emailAddress").get("address").asString())
        .isEqualTo("b@x.com");
    assertThat(body.get("isOnlineMeeting").asBoolean()).isTrue();
    assertThat(body.get("onlineMeetingProvider").asString()).isEqualTo("teamsForBusiness");
    assertThat(body.get("showAs").asString()).isEqualTo("busy");
    assertThatThrownBy(() -> run(config("create", f -> f.subject = "x"), "{}"))
        .hasMessageContaining("start or end");
    assertThatThrownBy(() -> run(config("create", f -> {}), "{}"))
        .hasMessageContaining("no subject");
  }

  @Test
  void answersInvitations() throws Exception {
    graph.on("POST", "/me/events/e1/accept", Reply.empty(202));
    graph.on("POST", "/me/events/e1/tentativelyAccept", Reply.empty(202));
    graph.on("POST", "/me/events/e1/decline", Reply.empty(202));
    run(config("accept", f -> f.comment = "See you"), "{\"id\":\"e1\"}");
    run(config("tentatively-accept", f -> f.sendResponse = false), "{\"id\":\"e1\"}");
    run(config("decline", f -> {}), "{\"id\":\"e1\"}");
    var a = graph.requests("POST", "/me/events/e1/accept").getFirst().body();
    assertThat(a.get("comment").asString()).isEqualTo("See you");
    assertThat(a.get("sendResponse").asBoolean()).isTrue();
    assertThat(
            graph
                .requests("POST", "/me/events/e1/tentativelyAccept")
                .getFirst()
                .body()
                .get("sendResponse")
                .asBoolean())
        .isFalse();
    assertThat(graph.requests("POST", "/me/events/e1/decline")).hasSize(1);
  }

  @Test
  void findsMeetingTimesAndReadsFreeBusy() throws Exception {
    graph.on(
        "POST",
        "/me/findMeetingTimes",
        Reply.ok("{\"meetingTimeSuggestions\":[{\"confidence\":100}]}"));
    graph.on(
        "POST",
        "/me/calendar/getSchedule",
        Reply.ok("{\"value\":[{\"scheduleId\":\"a@x.com\",\"availabilityView\":\"0020\"}]}"));
    var find =
        config(
            "find-times",
            f -> {
              f.attendees = List.of("a@x.com");
              f.start = "2026-12-03T08:00:00";
              f.end = "2026-12-03T18:00:00";
              f.minutes = 45;
            });
    assertThat(run(find, "{}").get("meetingTimeSuggestions")).hasSize(1);
    var body = graph.requests("POST", "/me/findMeetingTimes").getFirst().body();
    assertThat(body.get("meetingDuration").asString()).isEqualTo("PT45M");
    assertThat(
            body.get("timeConstraint")
                .get("timeSlots")
                .get(0)
                .get("end")
                .get("dateTime")
                .asString())
        .isEqualTo("2026-12-03T18:00:00");

    var free =
        config(
            "free-busy",
            f -> {
              f.attendees = List.of("a@x.com", "b@x.com");
              f.start = "2026-12-03T08:00:00";
              f.end = "2026-12-03T18:00:00";
            });
    assertThat(run(free, "{}").get("value").get(0).get("availabilityView").asString())
        .isEqualTo("0020");
    var gs = graph.requests("POST", "/me/calendar/getSchedule").getFirst().body();
    assertThat(gs.get("schedules")).hasSize(2);
    assertThat(gs.get("availabilityViewInterval").asInt()).isEqualTo(30);
    assertThatThrownBy(() -> run(config("free-busy", f -> {}), "{}"))
        .hasMessageContaining("no address");
  }

  @Test
  void listsCalendarsAndSharedOnes() throws Exception {
    graph.on(
        "GET", "/me/calendars", Reply.ok("{\"value\":[{\"id\":\"c1\",\"name\":\"Calendar\"}]}"));
    graph.on("GET", "/users/boss%40x\\.com/calendars", Reply.ok("{\"value\":[]}"));
    assertThat(
            run(config("list-calendars", f -> {}), "{}").get("items").get(0).get("name").asString())
        .isEqualTo("Calendar");
    assertThat(
            run(config("list-calendars", f -> f.owner = "boss@x.com"), "{}").get("count").asInt())
        .isZero();
  }

  @Test
  void graphErrorsCarryTheCodeAndMessage() {
    graph.on("GET", "/me/events/x", Reply.error(404, "ErrorItemNotFound", "Not here."));
    assertThatThrownBy(() -> run(config("get", f -> {}), "{\"id\":\"x\"}"))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining("404 ErrorItemNotFound: Not here.");
  }

  @Test
  void validatesAndEveryFieldHasHelp() {
    var draft = TestHost.draft(false, false, Set.of());
    assertThat(node.validate(config("list", f -> {}), draft)).isEmpty();
    assertThat(node.validate(config("create", f -> {}), draft)).hasSize(2);
    assertThat(node.validate(config("find-times", f -> {}), draft)).hasSize(2);
    assertThat(node.validate(config("nope", f -> {}), draft)).hasSize(1);
    for (var rc : MsCalendar.Config.class.getRecordComponents()) {
      assertThat(rc.getAnnotation(com.modcron.node.Field.class).help())
          .as(rc.getName())
          .isNotBlank();
    }
    assertThat(MsCalendar.class.getAnnotation(com.modcron.node.NodeType.class).simulateSafe())
        .isFalse();
  }

  // ---- Calendar In

  static void tick(TestHost<?> h) {
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
  }

  @Test
  void calendarInPollsTheCalendarViewDeltaWithAFixedWindow() throws Exception {
    graph.on(
        "GET",
        "/me/calendarView/delta",
        s ->
            s.params().containsKey("$deltatoken")
                ? Reply.ok(
                    "{\"value\":[{\"id\":\"changed\"},{\"id\":\"cancelled\",\"@removed\":{\"reason\":\"deleted\"}}],\"@odata.deltaLink\":\""
                        + graph.base()
                        + "/me/calendarView/delta?$deltatoken=2\"}")
                : Reply.ok(
                    "{\"value\":[{\"id\":\"existing\"}],\"@odata.deltaLink\":\""
                        + graph.base()
                        + "/me/calendarView/delta?$deltatoken=1\"}"));
    var c = new MsCalendarIn.Config("conn", "me", null, 1, 30, 60, "from-now", true);
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    new MsCalendarIn().start(h);
    tick(h);
    assertThat(h.emitted).isEmpty();
    var first = graph.seen.getFirst().params();
    assertThat(first).containsKeys("startDateTime", "endDateTime");
    assertThat(Instant.parse(first.get("endDateTime")))
        .isAfter(Instant.now().plus(Duration.ofDays(29)))
        .isBefore(Instant.now().plus(Duration.ofDays(31)));
    tick(h);
    assertThat(h.emitted).hasSize(2);
    assertThat(((com.modcron.node.Message) h.emitted.get(1)[1]).tags()).containsExactly("deleted");
    // The saved place keeps its own window: the delta call does not repeat the range.
    assertThat(graph.seen.get(1).params()).doesNotContainKey("startDateTime");
  }

  @Test
  void calendarInRenewsAnOldWindowQuietly() throws Exception {
    graph.on(
        "GET",
        "/me/calendarView/delta",
        s ->
            Reply.ok(
                "{\"value\":["
                    + (s.params().containsKey("$deltatoken") ? "" : "{\"id\":\"e\"}")
                    + "],\"@odata.deltaLink\":\""
                    + graph.base()
                    + "/me/calendarView/delta?$deltatoken=1\"}"));
    var c = new MsCalendarIn.Config("conn", "me", null, 1, 3, 60, "emit-existing", false);
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    var node = new MsCalendarIn();
    node.start(h);
    tick(h);
    assertThat(h.emitted).hasSize(1);
    // Make the saved place older than the window allows.
    var state =
        (tools.jackson.databind.node.ObjectNode)
            h.contexts.get(com.modcron.node.Context.Level.NODE).get("delta");
    state.put("startedAt", Instant.now().minus(Duration.ofDays(5)).toString());
    tick(h);
    assertThat(h.emitted).hasSize(1); // the new window is read quietly
    assertThat(h.logLines).anyMatch(l -> l.contains("renewed"));
    // The old place is read to its end first (nothing waits there), then the new window.
    assertThat(graph.requests("GET", "/me/calendarView/delta")).hasSize(3);
    assertThat(graph.seen.get(1).params()).containsKey("$deltatoken");
    assertThat(graph.seen.get(2).params()).containsKey("startDateTime");
  }

  @Test
  void calendarInSendsTheChangesWaitingInTheOldWindowBeforeRenewingIt() throws Exception {
    // The renewal used to start the new window without reading the old link.
    var windows = new java.util.concurrent.atomic.AtomicInteger();
    graph.on(
        "GET",
        "/me/calendarView/delta",
        s -> {
          var p = s.params();
          String link = graph.base() + "/me/calendarView/delta?";
          if ("1".equals(p.get("$deltatoken"))) {
            return Reply.ok(
                "{\"value\":[{\"id\":\"changed-1\"}],\"@odata.nextLink\":\""
                    + link
                    + "$skiptoken=a\"}");
          }
          if ("a".equals(p.get("$skiptoken"))) {
            return Reply.ok(
                "{\"value\":[{\"id\":\"changed-2\"}],\"@odata.deltaLink\":\""
                    + link
                    + "$deltatoken=2\"}");
          }
          if ("3".equals(p.get("$deltatoken"))) {
            return Reply.ok(
                "{\"value\":[{\"id\":\"after\"}],\"@odata.deltaLink\":\""
                    + link
                    + "$deltatoken=3\"}");
          }
          // A new window: its events are already there, so it is read quietly.
          return Reply.ok(
              "{\"value\":[{\"id\":\"in-window\"}],\"@odata.deltaLink\":\""
                  + link
                  + (windows.incrementAndGet() == 1 ? "$deltatoken=1" : "$deltatoken=3")
                  + "\"}");
        });
    var c = new MsCalendarIn.Config("conn", "me", null, 1, 90, 60, "from-now", false);
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    new MsCalendarIn().start(h);
    tick(h); // the first window, quiet
    assertThat(h.emitted).isEmpty();
    h.advance(Duration.ofDays(89).plusMinutes(1));
    tick(h); // renewal: the waiting changes first, then the new window quietly
    assertThat(
            h.emitted.stream()
                .map(e -> ((com.modcron.node.Message) e[1]).payload().path("id").asString())
                .toList())
        .containsExactly("changed-1", "changed-2");
    var calls = graph.requests("GET", "/me/calendarView/delta");
    assertThat(calls).hasSize(4);
    assertThat(calls.get(1).params()).containsEntry("$deltatoken", "1");
    assertThat(calls.get(2).params()).containsEntry("$skiptoken", "a");
    assertThat(calls.get(3).params()).containsKeys("startDateTime", "endDateTime");
    var saved = h.contexts.get(com.modcron.node.Context.Level.NODE).get("delta");
    assertThat(saved.path("link").asString()).endsWith("$deltatoken=3");
    assertThat(Instant.parse(saved.path("startedAt").asString()))
        .isAfter(Instant.now().plus(Duration.ofDays(88)));
    tick(h); // and the new window is polled as usual
    assertThat(h.emitted).hasSize(3);
  }

  /**
   * A change sent at the renewal (from the old window) came again at the next
   * tick from the new window ([x], then [x, x]). The same event with the same lastModifiedDateTime
   * is not sent twice across the switch; a new change is.
   */
  @Test
  void aChangeSentAtTheRenewalIsNotSentAgainFromTheNewWindow() throws Exception {
    String link = graph.base() + "/me/calendarView/delta?";
    String x = "{\"id\":\"x\",\"lastModifiedDateTime\":\"2026-12-03T01:00:00Z\"}";
    var reads = new java.util.concurrent.atomic.AtomicInteger();
    graph.on(
        "GET",
        "/me/calendarView/delta",
        s -> {
          var p = s.params();
          if ("1".equals(p.get("$deltatoken"))) {
            // The old window's change; read again through the new window, with a new one.
            String value =
                reads.incrementAndGet() == 1
                    ? x
                    : x + ",{\"id\":\"y\",\"lastModifiedDateTime\":\"2026-12-03T02:00:00Z\"}";
            return Reply.ok(
                "{\"value\":[" + value + "],\"@odata.deltaLink\":\"" + link + "$deltatoken=2\"}");
          }
          if ("2".equals(p.get("$deltatoken"))) {
            return Reply.ok("{\"value\":[],\"@odata.deltaLink\":\"" + link + "$deltatoken=2\"}");
          }
          // Each window starts quietly and hands out the same delta link.
          return Reply.ok(
              "{\"value\":[{\"id\":\"old\"}],\"@odata.deltaLink\":\"" + link + "$deltatoken=1\"}");
        });
    var c = new MsCalendarIn.Config("conn", "me", null, 1, 90, 60, "from-now", false);
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    new MsCalendarIn().start(h);
    tick(h); // first window, quiet
    h.advance(Duration.ofDays(89).plusMinutes(1));
    tick(h); // renewal: x from the old window, then the new window quietly
    java.util.function.Supplier<List<String>> ids =
        () ->
            h.emitted.stream()
                .map(e -> ((com.modcron.node.Message) e[1]).payload().path("id").asString())
                .toList();
    assertThat(ids.get()).containsExactly("x");
    tick(h); // the new window: x again (same version) is not sent; y is
    assertThat(ids.get()).containsExactly("x", "y");
    var node = h.contexts.get(com.modcron.node.Context.Level.NODE);
    assertThat(node).doesNotContainKey(DeltaPoller.DRAINED_KEY);
  }

  @Test
  void calendarInRenewsEvenIfTheOldWindowHasAlreadyExpired() throws Exception {
    String link = "/me/calendarView/delta?";
    graph.on(
        "GET",
        "/me/calendarView/delta",
        s ->
            "1".equals(s.params().get("$deltatoken"))
                ? Reply.error(410, "SyncStateNotFound", "gone")
                : Reply.ok(
                    "{\"value\":[{\"id\":\"e\"}],\"@odata.deltaLink\":\""
                        + graph.base()
                        + link
                        + (s.params().containsKey("startDateTime") ? "$deltatoken=1" : "")
                        + "\"}"));
    var c = new MsCalendarIn.Config("conn", "me", null, 1, 3, 60, "from-now", false);
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    new MsCalendarIn().start(h);
    tick(h);
    h.advance(Duration.ofDays(3));
    tick(h);
    assertThat(h.emitted).isEmpty();
    assertThat(h.logLines).anyMatch(l -> l.startsWith("warn: ") && l.contains("410"));
    assertThat(graph.requests("GET", "/me/calendarView/delta")).hasSize(3);
    assertThat(graph.seen.get(2).params()).containsKey("startDateTime");
  }

  @Test
  void calendarInOfASpecificCalendarAndValidation() {
    var c = new MsCalendarIn.Config("conn", "boss@x.com", "c 1", null, null, 2, null, null);
    var h = new TestHost<>(c);
    new MsCalendarIn().start(h);
    assertThat(h.every.toSeconds()).isEqualTo(5);
    var problems =
        new MsCalendarIn()
            .validate(
                new MsCalendarIn.Config("", "me", null, -1, 0, 1, "x", null),
                TestHost.draft(false, false, Set.of()));
    assertThat(problems).hasSize(4); // the empty service is the server's check, said once there
  }
}
