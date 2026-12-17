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

class MsContactsUsersTest {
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

  static MsContacts.Config contacts(String op) {
    return new MsContacts.Config(
        "conn",
        op,
        "me",
        null,
        "{{payload.id}}",
        null,
        50,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  <C extends Record> TestHost<C> host(C c) {
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    return h;
  }

  JsonNode run(MsContacts.Config c, String payload) throws Exception {
    return new MsContacts()
        .onMessage(TestMessage.of(payload), host(c))
        .emissions()
        .getFirst()
        .message()
        .payload();
  }

  @Test
  void contactsListGetCreateUpdateDelete() throws Exception {
    graph.on("GET", "/me/contacts", Reply.ok("{\"value\":[{\"id\":\"c1\"}]}"));
    graph.on("GET", "/me/contactFolders/f1/contacts", Reply.ok("{\"value\":[]}"));
    graph.on("GET", "/me/contacts/c1", Reply.ok("{\"id\":\"c1\",\"displayName\":\"Ada\"}"));
    graph.on("POST", "/me/contacts", Reply.json(201, "{\"id\":\"c2\"}"));
    graph.on("PATCH", "/me/contacts/c1", Reply.ok("{\"id\":\"c1\",\"jobTitle\":\"CTO\"}"));
    graph.on("DELETE", "/me/contacts/c1", Reply.empty(204));

    assertThat(run(contacts("list"), "{}").get("count").asInt()).isEqualTo(1);
    var inFolder =
        new MsContacts.Config(
            "conn",
            "list",
            "me",
            "f1",
            null,
            "companyName eq 'X'",
            5,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    assertThat(run(inFolder, "{}").get("count").asInt()).isZero();
    assertThat(graph.requests("GET", "/me/contactFolders/f1/contacts").getFirst().params())
        .containsEntry("$filter", "companyName eq 'X'")
        .containsEntry("$top", "5");
    assertThat(run(contacts("get"), "{\"id\":\"c1\"}").get("displayName").asString())
        .isEqualTo("Ada");

    var create =
        new MsContacts.Config(
            "conn",
            "create",
            "me",
            null,
            null,
            null,
            50,
            "{{payload.first}}",
            "Lovelace",
            null,
            List.of("ada@x.com"),
            "+44 1",
            List.of("+44 2"),
            "Analytical",
            null,
            "{\"categories\":[\"VIP\"]}",
            null);
    assertThat(run(create, "{\"first\":\"Ada\"}").get("id").asString()).isEqualTo("c2");
    var body = graph.requests("POST", "/me/contacts").getFirst().body();
    assertThat(body.get("givenName").asString()).isEqualTo("Ada");
    assertThat(body.get("emailAddresses").get(0).get("address").asString()).isEqualTo("ada@x.com");
    assertThat(body.get("businessPhones").get(0).asString()).isEqualTo("+44 2");
    assertThat(body.get("categories").get(0).asString()).isEqualTo("VIP");

    var update =
        new MsContacts.Config(
            "conn",
            "update",
            "me",
            null,
            "{{payload.id}}",
            null,
            50,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            "CTO",
            null,
            null);
    assertThat(run(update, "{\"id\":\"c1\"}").get("jobTitle").asString()).isEqualTo("CTO");
    assertThat(run(contacts("delete"), "{\"id\":\"c1\"}").get("ok").asBoolean()).isTrue();
    assertThatThrownBy(() -> run(contacts("update"), "{\"id\":\"c1\"}"))
        .hasMessageContaining("nothing to update");
    assertThatThrownBy(() -> run(contacts("create"), "{}")).hasMessageContaining("no name");
    assertThatThrownBy(() -> run(contacts("get"), "{}")).hasMessageContaining("no contact id");
  }

  @Test
  void contactsInWatchesAFolderByDelta() throws Exception {
    graph.on(
        "GET",
        "/me/contactFolders/contacts/contacts/delta",
        Reply.ok(
            "{\"value\":[{\"id\":\"c1\"}],\"@odata.deltaLink\":\""
                + graph.base()
                + "/me/contactFolders/contacts/contacts/delta?$deltatoken=1\"}"));
    var c = new MsContactsIn.Config("conn", "me", "contacts", 60, "emit-existing", false);
    var h = host(c);
    new MsContactsIn().start(h);
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    assertThat(h.emitted).hasSize(1);
    assertThat(
            new MsContactsIn()
                .validate(
                    new MsContactsIn.Config("", "me", null, 1, "x", null),
                    TestHost.draft(false, false, Set.of())))
        .hasSize(2); // the empty service is the server's check, said once there
  }

  // ---- Users and groups

  static MsUsers.Config users(String op, String search, String filter) {
    return new MsUsers.Config(
        "conn", op, "{{payload.id}}", "{{payload.id}}", search, filter, null, 100, null);
  }

  JsonNode runUsers(MsUsers.Config c, String payload) throws Exception {
    return new MsUsers()
        .onMessage(TestMessage.of(payload), host(c))
        .emissions()
        .getFirst()
        .message()
        .payload();
  }

  @Test
  void usersAndGroups() throws Exception {
    graph.on("GET", "/me", Reply.ok("{\"id\":\"me1\",\"displayName\":\"Me\"}"));
    graph.on("GET", "/users/u1", Reply.ok("{\"id\":\"u1\"}"));
    graph.on("GET", "/users", Reply.ok("{\"value\":[{\"id\":\"u1\"},{\"id\":\"u2\"}]}"));
    graph.on("GET", "/groups", Reply.ok("{\"value\":[{\"id\":\"g1\"}]}"));
    graph.on("GET", "/groups/g1", Reply.ok("{\"id\":\"g1\",\"displayName\":\"Team\"}"));
    graph.on("GET", "/groups/g1/members", Reply.ok("{\"value\":[{\"id\":\"u1\"}]}"));
    graph.on("GET", "/users/u1/memberOf", Reply.ok("{\"value\":[{\"id\":\"g1\"}]}"));

    assertThat(runUsers(users("get-me", null, null), "{}").get("displayName").asString())
        .isEqualTo("Me");
    assertThat(runUsers(users("get-user", null, null), "{\"id\":\"u1\"}").get("id").asString())
        .isEqualTo("u1");
    assertThat(runUsers(users("list-users", "displayName:Anna", null), "{}").get("count").asInt())
        .isEqualTo(2);
    var q = graph.requests("GET", "/users").getFirst();
    assertThat(q.params())
        .containsEntry("$search", "\"displayName:Anna\"")
        .containsEntry("$count", "true");
    assertThat(q.headers().get("consistencylevel")).isEqualTo("eventual");
    assertThat(runUsers(users("list-groups", null, null), "{}").get("count").asInt()).isEqualTo(1);
    assertThat(
            runUsers(users("get-group", null, null), "{\"id\":\"g1\"}")
                .get("displayName")
                .asString())
        .isEqualTo("Team");
    assertThat(
            runUsers(users("list-group-members", null, null), "{\"id\":\"g1\"}")
                .get("count")
                .asInt())
        .isEqualTo(1);
    assertThat(
            runUsers(users("list-user-groups", null, null), "{\"id\":\"u1\"}").get("count").asInt())
        .isEqualTo(1);
    assertThatThrownBy(() -> runUsers(users("get-user", null, null), "{}"))
        .hasMessageContaining("no user id");
  }

  @Test
  void validationAndHelp() {
    var draft = TestHost.draft(false, false, Set.of());
    assertThat(new MsContacts().validate(contacts("list"), draft)).isEmpty();
    assertThat(new MsContacts().validate(contacts("nope"), draft)).hasSize(1);
    assertThat(new MsUsers().validate(users("get-me", null, null), draft)).isEmpty();
    assertThat(new MsUsers().validate(users("nope", null, null), draft)).hasSize(1);
    for (Class<? extends Record> k :
        List.of(MsContacts.Config.class, MsContactsIn.Config.class, MsUsers.Config.class)) {
      for (var rc : k.getRecordComponents()) {
        assertThat(rc.getAnnotation(com.modcron.node.Field.class).help())
            .as(k.getSimpleName() + "." + rc.getName())
            .isNotBlank();
      }
    }
  }
}
