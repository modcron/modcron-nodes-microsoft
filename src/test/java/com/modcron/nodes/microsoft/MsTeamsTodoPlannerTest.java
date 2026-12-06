// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.ScheduledRun;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class MsTeamsTodoPlannerTest {
  FakeGraph graph;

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

  <C extends Record> TestHost<C> host(C c) {
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    return h;
  }

  // ---- Teams

  static MsTeams.Config teams(String op, String team, String channel, String chat, String content) {
    return new MsTeams.Config(
        "conn",
        op,
        team,
        channel,
        chat,
        "{{payload.id}}",
        content,
        null,
        "Subject {{payload.n}}",
        50,
        null,
        null);
  }

  JsonNode runTeams(MsTeams.Config c, String payload) throws Exception {
    return new MsTeams()
        .onMessage(TestMessage.of(payload), host(c))
        .emissions()
        .getFirst()
        .message()
        .payload();
  }

  @Test
  void teamsListsAndSends() throws Exception {
    graph.on("GET", "/me/joinedTeams", Reply.ok("{\"value\":[{\"id\":\"t1\"}]}"));
    graph.on("GET", "/teams/t1/channels", Reply.ok("{\"value\":[{\"id\":\"c1\"}]}"));
    graph.on("POST", "/teams/t1/channels/c1/messages", Reply.json(201, "{\"id\":\"m1\"}"));
    graph.on(
        "POST", "/teams/t1/channels/c1/messages/m1/replies", Reply.json(201, "{\"id\":\"r1\"}"));
    graph.on("GET", "/teams/t1/channels/c1/messages", Reply.ok("{\"value\":[{\"id\":\"m1\"}]}"));
    graph.on("GET", "/me/chats", Reply.ok("{\"value\":[{\"id\":\"ch1\"}]}"));
    graph.on("POST", "/chats/ch1/messages", Reply.json(201, "{\"id\":\"cm1\"}"));
    graph.on("GET", "/chats/ch1/messages", Reply.ok("{\"value\":[]}"));

    assertThat(runTeams(teams("list-teams", null, null, null, null), "{}").get("count").asInt())
        .isEqualTo(1);
    assertThat(
            runTeams(teams("list-channels", "{{payload.t}}", null, null, null), "{\"t\":\"t1\"}")
                .get("items")
                .get(0)
                .get("id")
                .asString())
        .isEqualTo("c1");
    assertThat(
            runTeams(
                    teams("send-channel-message", "t1", "c1", null, "Hello {{payload.n}}"),
                    "{\"n\":3}")
                .get("id")
                .asString())
        .isEqualTo("m1");
    var body = graph.requests("POST", "/teams/t1/channels/c1/messages").getFirst().body();
    assertThat(body.get("body").get("content").asString()).isEqualTo("Hello 3");
    assertThat(body.get("body").get("contentType").asString()).isEqualTo("text");
    assertThat(body.get("subject").asString()).isEqualTo("Subject 3");
    assertThat(
            runTeams(teams("reply-to-message", "t1", "c1", null, "Re"), "{\"id\":\"m1\"}")
                .get("id")
                .asString())
        .isEqualTo("r1");
    assertThat(
            runTeams(teams("list-channel-messages", "t1", "c1", null, null), "{}")
                .get("count")
                .asInt())
        .isEqualTo(1);
    assertThat(runTeams(teams("list-chats", null, null, null, null), "{}").get("count").asInt())
        .isEqualTo(1);
    runTeams(teams("send-chat-message", null, null, "ch1", "Hi"), "{}");
    assertThat(graph.requests("POST", "/chats/ch1/messages").getFirst().body().has("subject"))
        .isFalse();
    assertThat(
            runTeams(teams("list-chat-messages", null, null, "ch1", null), "{}")
                .get("count")
                .asInt())
        .isZero();
  }

  @Test
  void teamsErrors() {
    assertThatThrownBy(() -> runTeams(teams("list-channels", null, null, null, null), "{}"))
        .hasMessageContaining("no team id");
    assertThatThrownBy(() -> runTeams(teams("send-chat-message", null, null, "ch1", "  "), "{}"))
        .hasMessageContaining("no message");
    graph.on("POST", "/chats/ch1/messages", Reply.error(403, "Forbidden", "No permission."));
    assertThatThrownBy(() -> runTeams(teams("send-chat-message", null, null, "ch1", "Hi"), "{}"))
        .hasMessageContaining("403 Forbidden: No permission.");
    var draft = TestHost.draft(false, false, Set.of());
    assertThat(new MsTeams().validate(teams("send-channel-message", null, null, null, null), draft))
        .hasSize(3);
    assertThat(new MsTeams().validate(teams("list-teams", null, null, null, null), draft))
        .isEmpty();
  }

  // ---- To Do

  static MsTodo.Config todo(String op, java.util.function.Consumer<String[]> set) {
    String[] f = new String[8]; // listId, taskId, listName, title, notes, dueDate, status, extra
    f[1] = "{{payload.id}}";
    set.accept(f);
    return new MsTodo.Config(
        "conn",
        op,
        f[0],
        f[1],
        f[2],
        f[3],
        f[4],
        f[5],
        "Europe/London",
        "high",
        f[6],
        null,
        100,
        f[7],
        null);
  }

  JsonNode runTodo(MsTodo.Config c, String payload) throws Exception {
    return new MsTodo()
        .onMessage(TestMessage.of(payload), host(c))
        .emissions()
        .getFirst()
        .message()
        .payload();
  }

  @Test
  void todoLists() throws Exception {
    graph.on("GET", "/me/todo/lists", Reply.ok("{\"value\":[{\"id\":\"l1\"}]}"));
    graph.on("POST", "/me/todo/lists", Reply.json(201, "{\"id\":\"l2\"}"));
    graph.on("GET", "/me/todo/lists/l1/tasks", Reply.ok("{\"value\":[{\"id\":\"k1\"}]}"));
    graph.on("GET", "/me/todo/lists/l1/tasks/k1", Reply.ok("{\"id\":\"k1\",\"title\":\"T\"}"));
    graph.on("POST", "/me/todo/lists/l1/tasks", Reply.json(201, "{\"id\":\"k2\"}"));
    graph.on("PATCH", "/me/todo/lists/l1/tasks/k1", Reply.ok("{\"id\":\"k1\"}"));
    graph.on("DELETE", "/me/todo/lists/l1/tasks/k1", Reply.empty(204));

    assertThat(runTodo(todo("list-lists", f -> {}), "{}").get("count").asInt()).isEqualTo(1);
    assertThat(runTodo(todo("create-list", f -> f[2] = "Groceries"), "{}").get("id").asString())
        .isEqualTo("l2");
    assertThat(
            graph
                .requests("POST", "/me/todo/lists")
                .getFirst()
                .body()
                .get("displayName")
                .asString())
        .isEqualTo("Groceries");
    assertThat(
            runTodo(
                    todo(
                        "list-tasks",
                        f -> {
                          f[0] = "l1";
                        }),
                    "{}")
                .get("count")
                .asInt())
        .isEqualTo(1);
    assertThat(
            runTodo(todo("get-task", f -> f[0] = "l1"), "{\"id\":\"k1\"}").get("title").asString())
        .isEqualTo("T");

    runTodo(
        todo(
            "create-task",
            f -> {
              f[0] = "l1";
              f[3] = "Buy {{payload.what}}";
              f[4] = "notes";
              f[5] = "2026-12-31";
              f[7] = "{\"isReminderOn\":true}";
            }),
        "{\"what\":\"milk\"}");
    var body = graph.requests("POST", "/me/todo/lists/l1/tasks").getFirst().body();
    assertThat(body.get("title").asString()).isEqualTo("Buy milk");
    assertThat(body.get("dueDateTime").get("dateTime").asString()).isEqualTo("2026-12-31T00:00:00");
    assertThat(body.get("dueDateTime").get("timeZone").asString()).isEqualTo("Europe/London");
    assertThat(body.get("importance").asString()).isEqualTo("high");
    assertThat(body.get("isReminderOn").asBoolean()).isTrue();

    runTodo(
        todo(
            "update-task",
            f -> {
              f[0] = "l1";
              f[6] = "inProgress";
            }),
        "{\"id\":\"k1\"}");
    assertThat(
            graph
                .requests("PATCH", "/me/todo/lists/l1/tasks/k1")
                .getFirst()
                .body()
                .get("status")
                .asString())
        .isEqualTo("inProgress");
    runTodo(todo("complete-task", f -> f[0] = "l1"), "{\"id\":\"k1\"}");
    assertThat(
            graph
                .requests("PATCH", "/me/todo/lists/l1/tasks/k1")
                .get(1)
                .body()
                .get("status")
                .asString())
        .isEqualTo("completed");
    assertThat(
            runTodo(todo("delete-task", f -> f[0] = "l1"), "{\"id\":\"k1\"}").get("ok").asBoolean())
        .isTrue();
    assertThatThrownBy(() -> runTodo(todo("list-tasks", f -> {}), "{}"))
        .hasMessageContaining("no list id");
    assertThatThrownBy(() -> runTodo(todo("create-task", f -> f[0] = "l1"), "{}"))
        .hasMessageContaining("no title");
  }

  @Test
  void todoInPollsTaskChanges() throws Exception {
    graph.on(
        "GET",
        "/me/todo/lists/l1/tasks/delta",
        Reply.ok(
            "{\"value\":[{\"id\":\"k1\"},{\"id\":\"k2\"}],\"@odata.deltaLink\":\""
                + graph.base()
                + "/me/todo/lists/l1/tasks/delta?$deltatoken=1\"}"));
    var h = host(new MsTodoIn.Config("conn", "l1", 60, "emit-existing", false));
    new MsTodoIn().start(h);
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    assertThat(h.emitted).hasSize(2);
    assertThat(
            new MsTodoIn()
                .validate(
                    new MsTodoIn.Config("conn", "", 1, null, null),
                    TestHost.draft(false, false, Set.of())))
        .hasSize(2);
  }

  // ---- Planner

  static MsPlanner.Config planner(String op, java.util.function.Consumer<String[]> set) {
    String[] f = new String[6]; // groupId, planId, bucketId, taskId, title, dueDate
    f[3] = "{{payload.id}}";
    set.accept(f);
    return new MsPlanner.Config(
        "conn", op, f[0], f[1], f[2], f[3], f[4], List.of("u1"), f[5], null, 100, null, null);
  }

  JsonNode runPlanner(MsPlanner.Config c, String payload) throws Exception {
    return new MsPlanner()
        .onMessage(TestMessage.of(payload), host(c))
        .emissions()
        .getFirst()
        .message()
        .payload();
  }

  @Test
  void plannerReadsWritesAndUsesTheEtag() throws Exception {
    graph.on("GET", "/me/planner/plans", Reply.ok("{\"value\":[{\"id\":\"p1\"}]}"));
    graph.on("GET", "/groups/g1/planner/plans", Reply.ok("{\"value\":[]}"));
    graph.on("GET", "/planner/plans/p1/buckets", Reply.ok("{\"value\":[{\"id\":\"b1\"}]}"));
    graph.on("GET", "/planner/plans/p1/tasks", Reply.ok("{\"value\":[{\"id\":\"t1\"}]}"));
    graph.on("GET", "/me/planner/tasks", Reply.ok("{\"value\":[]}"));
    graph.on(
        "GET", "/planner/tasks/t1", Reply.ok("{\"id\":\"t1\",\"@odata.etag\":\"W/\\\"abc\\\"\"}"));
    graph.on("POST", "/planner/tasks", Reply.json(201, "{\"id\":\"t2\"}"));
    graph.on("PATCH", "/planner/tasks/t1", Reply.ok("{\"id\":\"t1\",\"percentComplete\":100}"));
    graph.on("DELETE", "/planner/tasks/t1", Reply.empty(204));

    assertThat(runPlanner(planner("list-plans", f -> {}), "{}").get("count").asInt()).isEqualTo(1);
    assertThat(runPlanner(planner("list-plans", f -> f[0] = "g1"), "{}").get("count").asInt())
        .isZero();
    assertThat(runPlanner(planner("list-buckets", f -> f[1] = "p1"), "{}").get("count").asInt())
        .isEqualTo(1);
    assertThat(runPlanner(planner("list-tasks", f -> f[1] = "p1"), "{}").get("count").asInt())
        .isEqualTo(1);
    assertThat(runPlanner(planner("list-tasks", f -> {}), "{}").get("count").asInt()).isZero();
    assertThat(runPlanner(planner("get-task", f -> {}), "{\"id\":\"t1\"}").get("id").asString())
        .isEqualTo("t1");

    runPlanner(
        planner(
            "create-task",
            f -> {
              f[1] = "p1";
              f[2] = "b1";
              f[4] = "Write docs";
              f[5] = "2026-12-31";
            }),
        "{}");
    var body = graph.requests("POST", "/planner/tasks").getFirst().body();
    assertThat(body.get("planId").asString()).isEqualTo("p1");
    assertThat(body.get("bucketId").asString()).isEqualTo("b1");
    assertThat(body.get("dueDateTime").asString()).isEqualTo("2026-12-31T00:00:00Z");
    assertThat(body.get("assignments").get("u1").get("@odata.type").asString())
        .isEqualTo("#microsoft.graph.plannerAssignment");
    assertThat(graph.requests("POST", "/planner/tasks").getFirst().headers().get("prefer"))
        .isEqualTo("return=representation");

    assertThat(
            runPlanner(planner("complete-task", f -> {}), "{\"id\":\"t1\"}")
                .get("percentComplete")
                .asInt())
        .isEqualTo(100);
    var patch = graph.requests("PATCH", "/planner/tasks/t1").getFirst();
    assertThat(patch.headers().get("if-match")).isEqualTo("W/\"abc\"");
    assertThat(patch.body().get("percentComplete").asInt()).isEqualTo(100);

    runPlanner(planner("update-task", f -> f[4] = "New title"), "{\"id\":\"t1\"}");
    assertThat(graph.requests("PATCH", "/planner/tasks/t1").get(1).body().get("title").asString())
        .isEqualTo("New title");
    assertThat(runPlanner(planner("delete-task", f -> {}), "{\"id\":\"t1\"}").get("ok").asBoolean())
        .isTrue();
    assertThat(graph.requests("DELETE", "/planner/tasks/t1").getFirst().headers().get("if-match"))
        .isEqualTo("W/\"abc\"");
  }

  @Test
  void plannerErrorsAndValidation() {
    assertThatThrownBy(() ->
            runPlanner(
                planner(
                    "create-task",
                    f -> {
                      f[1] = "p1";
                      f[4] = "x";
                    }),
                "{}"))
        .hasMessageContaining("no bucket id");
    assertThatThrownBy(() -> runPlanner(planner("list-buckets", f -> {}), "{}"))
        .hasMessageContaining("no plan id");
    var bare =
        new MsPlanner.Config(
            "conn",
            "update-task",
            null,
            null,
            null,
            "{{payload.id}}",
            null,
            null,
            null,
            null,
            100,
            null,
            null);
    assertThatThrownBy(() -> runPlanner(bare, "{\"id\":\"t1\"}"))
        .hasMessageContaining("nothing to update");
    var draft = TestHost.draft(false, false, Set.of());
    assertThat(new MsPlanner().validate(planner("create-task", f -> {}), draft)).hasSize(3);
    assertThat(new MsPlanner().validate(planner("list-tasks", f -> {}), draft)).isEmpty();
    assertThat(new MsTodo().validate(todo("create-task", f -> {}), draft)).hasSize(2);
    for (Class<? extends Record> k :
        List.of(
            MsTeams.Config.class,
            MsTodo.Config.class,
            MsTodoIn.Config.class,
            MsPlanner.Config.class)) {
      for (var rc : k.getRecordComponents()) {
        assertThat(rc.getAnnotation(com.modcron.node.Field.class).help())
            .as(k.getSimpleName() + "." + rc.getName())
            .isNotBlank();
      }
    }
  }
}
