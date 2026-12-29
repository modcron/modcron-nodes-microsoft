// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class MsMailTest {
  FakeGraph graph;
  final MsMail node = new MsMail();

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
    GraphClients.sleeper = null;
  }

  static MsMail.Config config(String op) {
    return config(op, b -> {});
  }

  /** A config for the operation with fields set by the caller; the rest empty. */
  static MsMail.Config config(String op, java.util.function.Consumer<Fields> set) {
    Fields f = new Fields();
    f.operation = op;
    set.accept(f);
    return f.build();
  }

  static final class Fields {
    String operation, mailbox = "me", messageId = "{{payload.id}}", folder = "inbox";
    String destinationFolder,
        search,
        filter,
        subject,
        body,
        bodyType,
        attachmentId,
        folderName,
        extra;
    String read, importance, flag, resultPath;
    Integer top = 25;
    List<String> to, cc, bcc, attach, categories;
    Boolean saveToSentItems;

    MsMail.Config build() {
      return new MsMail.Config(
          "conn",
          operation,
          mailbox,
          messageId,
          folder,
          destinationFolder,
          search,
          filter,
          top,
          to,
          cc,
          bcc,
          subject,
          body,
          bodyType,
          saveToSentItems,
          attach,
          attachmentId,
          read,
          categories,
          importance,
          flag,
          folderName,
          extra,
          resultPath);
    }
  }

  TestHost<MsMail.Config> host(MsMail.Config c) {
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok-1");
    return h;
  }

  JsonNode run(MsMail.Config c, String payload) throws Exception {
    return runMessage(c, TestMessage.of(payload)).payload();
  }

  Message runMessage(MsMail.Config c, Message m) throws Exception {
    var out = node.onMessage(m, host(c));
    assertThat(out.emissions()).hasSize(1);
    return out.emissions().getFirst().message();
  }

  @Test
  void listsTheInboxNewestFirstAndFollowsPaging() throws Exception {
    graph.on(
        "GET",
        "/me/mailFolders/inbox/messages",
        s ->
            s.params().containsKey("page")
                ? Reply.ok("{\"value\":[{\"id\":\"m3\"}]}")
                : Reply.ok(
                    "{\"value\":[{\"id\":\"m1\"},{\"id\":\"m2\"}],\"@odata.nextLink\":\""
                        + graph.base()
                        + "/me/mailFolders/inbox/messages?page=2\"}"));
    var p = run(config("list"), "{}");
    assertThat(p.get("count").asInt()).isEqualTo(3);
    assertThat(p.get("items").get(2).get("id").asString()).isEqualTo("m3");
    var first = graph.requests("GET", "/me/mailFolders/inbox/messages").getFirst();
    assertThat(first.params()).containsEntry("$orderby", "receivedDateTime desc");
    assertThat(first.headers().get("authorization")).isEqualTo("Bearer tok-1");

    // The most items cap stops paging early.
    var capped = run(config("list", f -> f.top = 2), "{}");
    assertThat(capped.get("count").asInt()).isEqualTo(2);
  }

  @Test
  void listWithAFilterAndASharedMailbox() throws Exception {
    graph.on(
        "GET", "/users/shared%40x\\.com/mailFolders/archive/messages", Reply.ok("{\"value\":[]}"));
    var c =
        config(
            "list",
            f -> {
              f.mailbox = "{{payload.box}}";
              f.folder = "archive";
              f.filter = "isRead eq false";
            });
    assertThat(run(c, "{\"box\":\"shared@x.com\"}").get("count").asInt()).isZero();
    var q = graph.seen.getFirst().params();
    assertThat(q).containsEntry("$filter", "isRead eq false").doesNotContainKey("$orderby");
  }

  @Test
  void searchesAllMail() throws Exception {
    graph.on("GET", "/me/messages", Reply.ok("{\"value\":[{\"id\":\"s1\"}]}"));
    var c = config("search", f -> f.search = "from:\"anna\" {{payload.word}}");
    var p = run(c, "{\"word\":\"invoice\"}");
    assertThat(p.get("count").asInt()).isEqualTo(1);
    assertThat(graph.seen.getFirst().params().get("$search")).isEqualTo("\"from:anna invoice\"");
  }

  @Test
  void getsOneMessageByTheIdInThePayload() throws Exception {
    graph.on("GET", "/me/messages/AAA%3D", Reply.ok("{\"id\":\"AAA=\",\"subject\":\"Hi\"}"));
    var p = run(config("get"), "{\"id\":\"AAA=\"}");
    assertThat(p.get("subject").asString()).isEqualTo("Hi");
    assertThatThrownBy(() -> run(config("get"), "{}"))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining("no message id");
  }

  @Test
  void sendsMailWithAnAttachmentFromTheMessage() throws Exception {
    graph.on("POST", "/me/sendMail", Reply.empty(202));
    var c =
        config(
            "send",
            f -> {
              f.to = List.of("{{payload.who}}", "b@x.com");
              f.cc = List.of("c@x.com");
              f.subject = "Report {{payload.n}}";
              f.body = "<b>Hello</b>\n";
              f.bodyType = "html";
              f.attach = List.of("report.txt");
              f.importance = "high";
              f.extra = "{\"isReadReceiptRequested\":true}";
              f.saveToSentItems = false;
            });
    Message m =
        TestMessage.of("{\"who\":\"a@x.com\",\"n\":7}")
            .withAttachment("report.txt", "text/plain", "data".getBytes());
    var out = runMessage(c, m);
    assertThat(out.payload().get("ok").asBoolean()).isTrue();
    var body = graph.requests("POST", "/me/sendMail").getFirst().body();
    var msg = body.get("message");
    assertThat(body.get("saveToSentItems").asBoolean()).isFalse();
    assertThat(msg.get("subject").asString()).isEqualTo("Report 7");
    assertThat(msg.get("body").get("contentType").asString()).isEqualTo("html");
    assertThat(msg.get("body").get("content").asString()).isEqualTo("<b>Hello</b>\n");
    assertThat(msg.get("toRecipients").get(0).get("emailAddress").get("address").asString())
        .isEqualTo("a@x.com");
    assertThat(msg.get("ccRecipients")).hasSize(1);
    assertThat(msg.get("importance").asString()).isEqualTo("high");
    assertThat(msg.get("isReadReceiptRequested").asBoolean()).isTrue();
    var att = msg.get("attachments").get(0);
    assertThat(att.get("@odata.type").asString()).isEqualTo("#microsoft.graph.fileAttachment");
    assertThat(att.get("name").asString()).isEqualTo("report.txt");
    assertThat(java.util.Base64.getDecoder().decode(att.get("contentBytes").asString()))
        .isEqualTo("data".getBytes());
  }

  @Test
  void sendNeedsAnAddressAndAKnownAttachment() {
    assertThatThrownBy(() -> run(config("send", f -> f.subject = "x"), "{}"))
        .hasMessageContaining("no address");
    var c =
        config(
            "send",
            f -> {
              f.to = List.of("a@x.com");
              f.attach = List.of("nope");
            });
    assertThatThrownBy(() -> run(c, "{}")).hasMessageContaining("no attachment named nope");
  }

  @Test
  void sendRefusesExtraFieldsThatLeaveNoAddressToSendTo() {
    graph.on("POST", "/me/sendMail", Reply.empty(202));
    for (String extra :
        List.of(
            "{\"toRecipients\":[]}",
            "{\"toRecipients\":null}",
            "{\"toRecipients\":\"a@x.com\"}",
            "{\"toRecipients\":[],\"ccRecipients\":[],\"bccRecipients\":[]}")) {
      var c =
          config(
              "send",
              f -> {
                f.to = List.of("a@x.com");
                f.extra = extra;
              });
      assertThatThrownBy(() -> run(c, "{}"))
          .as(extra)
          .isInstanceOf(NodeError.class)
          .hasMessageContaining("no address to send to")
          .hasMessageContaining("Extra fields");
    }
    assertThat(graph.requests("POST", "/me/sendMail")).isEmpty();
  }

  @Test
  void sendRefusesRecipientsInExtraFieldsThatAreNotOneAddressEach() {
    graph.on("POST", "/me/sendMail", Reply.empty(202));
    for (String extra :
        List.of(
            "{\"toRecipients\":[{\"emailAddress\":{\"address\":\"a@x.com; b@y.com\"}}]}",
            "{\"toRecipients\":[{\"emailAddress\":{}}]}",
            "{\"toRecipients\":[\"a@x.com\"]}",
            "{\"ccRecipients\":[{\"emailAddress\":{\"address\":\"nobody\"}}]}",
            "{\"bccRecipients\":\"b@x.com\"}")) {
      var c =
          config(
              "send",
              f -> {
                f.to = List.of("a@x.com");
                f.extra = extra;
              });
      assertThatThrownBy(() -> run(c, "{}"))
          .as(extra)
          .isInstanceOf(NodeError.class)
          .hasMessageContaining("Extra fields");
    }
    assertThat(graph.requests("POST", "/me/sendMail")).isEmpty();
  }

  @Test
  void anEntryWithSeveralAddressesIsSplitIntoRecipients() throws Exception {
    graph.on("POST", "/me/sendMail", Reply.empty(202));
    graph.on("POST", "/me/messages", Reply.json(201, "{\"id\":\"d1\"}"));
    graph.on("POST", "/me/messages/m1/forward", Reply.empty(202));
    var c =
        config(
            "send",
            f -> {
              f.to =
                  List.of(
                      "a@x.com; b@y.com",
                      "c@x.com, d@y.com;",
                      "Pat <pat@x.com>, \"Doe, Ann\" <ann@x.com>; e@x.com",
                      "{{payload.list}}");
              f.cc = List.of("{{payload.one}}");
              f.bcc = List.of("f@x.com;g@x.com");
            });
    var p = run(c, "{\"list\":[\"h@x.com\",\"Ian <i@x.com>\"],\"one\":\"j@x.com\"}");
    var msg = graph.requests("POST", "/me/sendMail").getFirst().body().get("message");
    List<String> to = new java.util.ArrayList<>();
    msg.get("toRecipients").forEach(r -> to.add(r.get("emailAddress").get("address").asString()));
    assertThat(to)
        .containsExactly(
            "a@x.com",
            "b@y.com",
            "c@x.com",
            "d@y.com",
            "pat@x.com",
            "ann@x.com",
            "e@x.com",
            "h@x.com",
            "i@x.com");
    assertThat(msg.get("toRecipients").get(5).get("emailAddress").get("name").asString())
        .isEqualTo("Doe, Ann");
    assertThat(msg.get("toRecipients").get(8).get("emailAddress").get("name").asString())
        .isEqualTo("Ian");
    assertThat(msg.get("ccRecipients")).hasSize(1);
    assertThat(msg.get("bccRecipients")).hasSize(2);
    assertThat(p.get("to").asInt()).isEqualTo(9);
    assertThat(p.get("cc").asInt()).isEqualTo(1);
    // Forward and create-draft split the same way.
    run(config("forward", f -> f.to = List.of("a@x.com; b@y.com")), "{\"id\":\"m1\"}");
    assertThat(
            graph.requests("POST", "/me/messages/m1/forward").getFirst().body().get("toRecipients"))
        .hasSize(2);
    run(config("create-draft", f -> f.to = List.of("a@x.com, b@y.com")), "{}");
    assertThat(graph.requests("POST", "/me/messages").getFirst().body().get("toRecipients"))
        .hasSize(2);
  }

  @Test
  void aPathThatRendersTextGivesOneAddressNotSeveral() {
    // Text from a message (a form, a webhook) must not fan out to everyone it lists.
    graph.on("POST", "/me/sendMail", Reply.empty(202));
    for (String value :
        List.of("a@x.com, b@y.com", "a@x.com; b@y.com", "a@x.com;", "Pat <p@x.com>, b@y.com")) {
      for (String field : List.of("to", "cc", "bcc")) {
        var c =
            config(
                "send",
                f -> {
                  f.to = List.of(field.equals("to") ? "{{payload.v}}" : "ok@x.com");
                  if (field.equals("cc")) {
                    f.cc = List.of("{{payload.v}}");
                  }
                  if (field.equals("bcc")) {
                    f.bcc = List.of("{{payload.v}}");
                  }
                });
        String payload = "{\"v\":" + GraphClient.JSON.writeValueAsString(value) + "}";
        assertThatThrownBy(() -> run(c, payload))
            .as(field + " " + value)
            .isInstanceOf(NodeError.class)
            .hasMessage(
                "'"
                    + (field.equals("to") ? "To" : field.equals("cc") ? "Cc" : "Bcc")
                    + "' from payload.v holds more than one address: give a list to send to"
                    + " several");
      }
    }
    // Each element of a rendered list is one address too.
    var list = config("send", f -> f.to = List.of("{{payload.v}}"));
    assertThatThrownBy(() -> run(list, "{\"v\":[\"a@x.com; b@y.com\"]}"))
        .hasMessageContaining("'a@x.com; b@y.com'");
    var fwd = config("forward", f -> f.to = List.of("{{payload.v}}"));
    assertThatThrownBy(() -> run(fwd, "{\"id\":\"m1\",\"v\":\"a@x.com, b@y.com\"}"))
        .hasMessageContaining("give a list");
    assertThat(graph.requests("POST", ".*")).isEmpty();
  }

  @Test
  void aPartThatIsStillNotOneAddressAfterSplittingIsRefusedNamingIt() {
    graph.on("POST", "/me/sendMail", Reply.empty(202));
    graph.on("POST", "/me/messages", Reply.json(201, "{\"id\":\"d1\"}"));
    graph.on("POST", "/me/messages/m1/forward", Reply.empty(202));
    // entry -> the part named in the refusal
    var cases =
        java.util.Map.of(
            "a@x.com b@y.com", "a@x.com b@y.com",
            "nobody", "nobody",
            "a@x.com; nobody", "nobody",
            "a@b@x.com", "a@b@x.com",
            "Pat <pat@x.com; ann@x.com>", "Pat <pat@x.com; ann@x.com>",
            "a@x.com Bob <b@x.com>", "a@x.com Bob <b@x.com>");
    cases.forEach((bad, part) -> {
      for (String op : List.of("send", "create-draft")) {
        var to = config(op, f -> f.to = List.of("ok@x.com", bad));
        assertThatThrownBy(() -> run(to, "{}"))
            .as(op + " to " + bad)
            .isInstanceOf(NodeError.class)
            .hasMessageContaining("To")
            .hasMessageContaining("'" + part + "'")
            .hasMessageContaining("not an address");
        var cc =
            config(
                op,
                f -> {
                  f.to = List.of("ok@x.com");
                  f.cc = List.of(bad);
                });
        assertThatThrownBy(() -> run(cc, "{}")).as(op + " cc " + bad).hasMessageContaining("Cc");
        var bcc =
            config(
                op,
                f -> {
                  f.to = List.of("ok@x.com");
                  f.bcc = List.of(bad);
                });
        assertThatThrownBy(() -> run(bcc, "{}")).as(op + " bcc " + bad).hasMessageContaining("Bcc");
      }
      var fwd = config("forward", f -> f.to = List.of(bad));
      assertThatThrownBy(() -> run(fwd, "{\"id\":\"m1\"}"))
          .as("forward " + bad)
          .hasMessageContaining("not an address");
    });
    // A rendered list with something that is not an address in it.
    var list = config("send", f -> f.to = List.of("{{payload.to}}"));
    assertThatThrownBy(() -> run(list, "{\"to\":[\"a@x.com\",\"nobody\"]}"))
        .hasMessageContaining("'nobody'");
    assertThatThrownBy(() -> run(list, "{\"to\":[\"a@x.com\",{\"x\":1}]}"))
        .hasMessageContaining("not an address");
    assertThat(graph.requests("POST", "/me/sendMail")).isEmpty();
    assertThat(graph.requests("POST", "/me/messages")).isEmpty();
    assertThat(graph.requests("POST", "/me/messages/m1/forward")).isEmpty();
  }

  @Test
  void aNameAndAnAddressAreSentAsTheRecipientsNameAndAddress() throws Exception {
    graph.on("POST", "/me/sendMail", Reply.empty(202));
    var c =
        config(
            "send",
            f ->
                f.to =
                    List.of(
                        "Pat Example <pat@x.com>",
                        "\"Doe, Ann\" <ann@x.com>",
                        "<bob@x.com>",
                        " plain@x.com "));
    run(c, "{}");
    var to =
        graph.requests("POST", "/me/sendMail").getFirst().body().get("message").get("toRecipients");
    assertThat(to).hasSize(4);
    assertThat(to.get(0).get("emailAddress").get("address").asString()).isEqualTo("pat@x.com");
    assertThat(to.get(0).get("emailAddress").get("name").asString()).isEqualTo("Pat Example");
    assertThat(to.get(1).get("emailAddress").get("address").asString()).isEqualTo("ann@x.com");
    assertThat(to.get(1).get("emailAddress").get("name").asString()).isEqualTo("Doe, Ann");
    assertThat(to.get(2).get("emailAddress").get("address").asString()).isEqualTo("bob@x.com");
    assertThat(to.get(2).get("emailAddress").has("name")).isFalse();
    assertThat(to.get(3).get("emailAddress").get("address").asString()).isEqualTo("plain@x.com");
    assertThat(to.get(3).get("emailAddress").has("name")).isFalse();
  }

  @Test
  void theDraftCheckNamesAPartThatIsNotAnAddress() {
    var draft = TestHost.draft(false, false, Set.of());
    var problems =
        node.validate(
            config(
                "send",
                f -> {
                  f.to =
                      List.of(
                          "a@x.com; b@y.com", "{{payload.to}}", "Pat <pat@x.com>", "x; y@x.com");
                  f.cc = List.of("nobody");
                  f.bcc = List.of("c@x.com, d@x.com");
                }),
            draft);
    assertThat(problems).hasSize(2);
    assertThat(problems.get(0).field()).isEqualTo("to");
    assertThat(problems.get(0).message()).contains("'x'", "not an address");
    assertThat(problems.get(1).field()).isEqualTo("cc");
    assertThat(problems.get(1).message()).contains("'nobody'");
    // Fields the operation does not use are not checked.
    assertThat(node.validate(config("list", f -> f.cc = List.of("nobody")), draft)).isEmpty();
    assertThat(node.validate(config("forward", f -> f.to = List.of("x; y")), draft)).hasSize(2);
  }

  @Test
  void aSendAnswersWhatMicrosoftAcceptedNotJustOk() throws Exception {
    graph.on("POST", "/me/sendMail", Reply.empty(202));
    var p =
        run(
            config(
                "send",
                f -> {
                  f.to = List.of("a@x.com", "b@x.com");
                  f.cc = List.of("c@x.com");
                  f.extra = "{\"bccRecipients\":[{\"emailAddress\":{\"address\":\"d@x.com\"}}]}";
                }),
            "{}");
    assertThat(p.get("ok").asBoolean()).isTrue();
    assertThat(p.get("accepted").asBoolean()).isTrue();
    assertThat(p.get("mailbox").asString()).isEqualTo("me");
    assertThat(p.get("to").asInt()).isEqualTo(2);
    assertThat(p.get("cc").asInt()).isEqualTo(1);
    assertThat(p.get("bcc").asInt()).isEqualTo(1); // counted on what was posted
    assertThat(p.get("savedToSentItems").asBoolean()).isTrue();
    assertThat(p.get("graphStatus").asInt()).isEqualTo(202);

    graph.on("POST", "/users/shared%40x\\.com/sendMail", Reply.empty(202));
    var other =
        run(
            config(
                "send",
                f -> {
                  f.mailbox = "{{payload.box}}";
                  f.to = List.of("a@x.com");
                  f.saveToSentItems = false;
                }),
            "{\"box\":\"shared@x.com\"}");
    assertThat(other.get("mailbox").asString()).isEqualTo("shared@x.com");
    assertThat(other.get("savedToSentItems").asBoolean()).isFalse();
    assertThat(other.get("cc").asInt()).isZero();
  }

  @Test
  void sendDraftRepliesAndForwardAnswerWhatMicrosoftAccepted() throws Exception {
    graph.on("POST", "/me/messages/m1/send", Reply.empty(202));
    graph.on("POST", "/me/messages/m1/reply", Reply.empty(202));
    graph.on("POST", "/me/messages/m1/replyAll", Reply.empty(202));
    graph.on("POST", "/me/messages/m1/forward", Reply.empty(202));
    for (String op : List.of("send-draft", "reply", "reply-all", "forward")) {
      var p = run(config(op, f -> f.to = List.of("z@x.com", "y@x.com")), "{\"id\":\"m1\"}");
      assertThat(p.get("ok").asBoolean()).as(op).isTrue();
      assertThat(p.get("accepted").asBoolean()).as(op).isTrue();
      assertThat(p.get("mailbox").asString()).as(op).isEqualTo("me");
      assertThat(p.get("messageId").asString()).as(op).isEqualTo("m1");
      assertThat(p.get("graphStatus").asInt()).as(op).isEqualTo(202);
      // Only forward names its recipients; the others go to whom the message says.
      assertThat(p.has("to")).as(op).isEqualTo(op.equals("forward"));
    }
    var fwd = run(config("forward", f -> f.to = List.of("z@x.com", "y@x.com")), "{\"id\":\"m1\"}");
    assertThat(fwd.get("to").asInt()).isEqualTo(2);
  }

  @Test
  void sendTakesRecipientsGivenInExtraFields() throws Exception {
    graph.on("POST", "/me/sendMail", Reply.empty(202));
    var c =
        config(
            "send",
            f -> {
              f.to = List.of("a@x.com");
              f.extra =
                  "{\"toRecipients\":[{\"emailAddress\":{\"address\":\"b@x.com\",\"name\":\"B\"}}]}";
            });
    assertThat(run(c, "{}").get("ok").asBoolean()).isTrue();
    var to =
        graph.requests("POST", "/me/sendMail").getFirst().body().get("message").get("toRecipients");
    assertThat(to).hasSize(1);
    assertThat(to.get(0).get("emailAddress").get("address").asString()).isEqualTo("b@x.com");
  }

  @Test
  void repliesRepliesToAllAndForwards() throws Exception {
    graph.on("POST", "/me/messages/m1/reply", Reply.empty(202));
    graph.on("POST", "/me/messages/m1/replyAll", Reply.empty(202));
    graph.on("POST", "/me/messages/m1/forward", Reply.empty(202));
    run(
        config("reply", f -> f.body = "Thanks {{payload.name}}"),
        "{\"id\":\"m1\",\"name\":\"Ada\"}");
    run(config("reply-all", f -> f.body = "All"), "{\"id\":\"m1\"}");
    run(
        config(
            "forward",
            f -> {
              f.body = "FYI";
              f.to = List.of("z@x.com");
            }),
        "{\"id\":\"m1\"}");
    assertThat(
            graph
                .requests("POST", "/me/messages/m1/reply")
                .getFirst()
                .body()
                .get("comment")
                .asString())
        .isEqualTo("Thanks Ada");
    assertThat(graph.requests("POST", "/me/messages/m1/replyAll")).hasSize(1);
    var fwd = graph.requests("POST", "/me/messages/m1/forward").getFirst().body();
    assertThat(fwd.get("toRecipients").get(0).get("emailAddress").get("address").asString())
        .isEqualTo("z@x.com");
    assertThatThrownBy(() -> run(config("forward"), "{\"id\":\"m1\"}"))
        .hasMessageContaining("no address");
  }

  @Test
  void createsADraftAndSendsIt() throws Exception {
    graph.on("POST", "/me/messages", Reply.json(201, "{\"id\":\"d1\",\"isDraft\":true}"));
    graph.on("POST", "/me/messages/d1/send", Reply.empty(202));
    var c =
        config(
            "create-draft",
            f -> {
              f.to = List.of("a@x.com");
              f.subject = "Draft";
              f.folder = "";
            });
    var draft = run(c, "{}");
    assertThat(draft.get("id").asString()).isEqualTo("d1");
    run(config("send-draft"), draft.toString());
    assertThat(graph.requests("POST", "/me/messages/d1/send")).hasSize(1);
  }

  @Test
  void updatesFlagsAndNothingElse() throws Exception {
    graph.on("PATCH", "/me/messages/m1", Reply.ok("{\"id\":\"m1\",\"isRead\":true}"));
    var c =
        config(
            "update",
            f -> {
              f.read = "read";
              f.categories = List.of("Red", "{{payload.cat}}");
              f.flag = "flagged";
              f.importance = "low";
            });
    run(c, "{\"id\":\"m1\",\"cat\":\"Blue\"}");
    var body = graph.requests("PATCH", "/me/messages/m1").getFirst().body();
    assertThat(body.get("isRead").asBoolean()).isTrue();
    assertThat(body.get("categories").toString()).isEqualTo("[\"Red\",\"Blue\"]");
    assertThat(body.get("flag").get("flagStatus").asString()).isEqualTo("flagged");
    assertThat(body.get("importance").asString()).isEqualTo("low");
    assertThatThrownBy(() -> run(config("update"), "{\"id\":\"m1\"}"))
        .hasMessageContaining("nothing to update");
  }

  @Test
  void movesCopiesAndDeletes() throws Exception {
    graph.on("POST", "/me/messages/m1/move", Reply.ok("{\"id\":\"m1-moved\"}"));
    graph.on("POST", "/me/messages/m1/copy", Reply.ok("{\"id\":\"m1-copy\"}"));
    graph.on("DELETE", "/me/messages/m1", Reply.empty(204));
    var c = config("move", f -> f.destinationFolder = "archive");
    assertThat(run(c, "{\"id\":\"m1\"}").get("id").asString()).isEqualTo("m1-moved");
    assertThat(
            graph
                .requests("POST", "/me/messages/m1/move")
                .getFirst()
                .body()
                .get("destinationId")
                .asString())
        .isEqualTo("archive");
    assertThat(
            run(config("copy", f -> f.destinationFolder = "x"), "{\"id\":\"m1\"}")
                .get("id")
                .asString())
        .isEqualTo("m1-copy");
    assertThat(run(config("delete"), "{\"id\":\"m1\"}").get("ok").asBoolean()).isTrue();
    assertThatThrownBy(() -> run(config("move"), "{\"id\":\"m1\"}"))
        .hasMessageContaining("destination folder");
  }

  @Test
  void listsAndGetsAttachmentsAsMessageAttachments() throws Exception {
    graph.on(
        "GET",
        "/me/messages/m1/attachments",
        s ->
            s.params().containsKey("$select") && s.params().get("$select").equals("id")
                ? Reply.ok("{\"value\":[{\"id\":\"a1\"},{\"id\":\"a2\"}]}")
                : Reply.ok("{\"value\":[{\"id\":\"a1\",\"name\":\"one.txt\",\"size\":3}]}"));
    graph.on(
        "GET",
        "/me/messages/m1/attachments/a1",
        Reply.ok(
            "{\"id\":\"a1\",\"name\":\"one.txt\",\"contentType\":\"text/plain\",\"contentBytes\":\"b25l\"}"));
    graph.on(
        "GET",
        "/me/messages/m1/attachments/a2",
        Reply.ok(
            "{\"id\":\"a2\",\"@odata.type\":\"#microsoft.graph.itemAttachment\",\"name\":\"fwd\"}"));
    var list = run(config("list-attachments"), "{\"id\":\"m1\"}");
    assertThat(list.get("items").get(0).get("name").asString()).isEqualTo("one.txt");

    Message got = runMessage(config("get-attachment"), TestMessage.of("{\"id\":\"m1\"}"));
    assertThat(new String(got.attachments().get("one.txt").copyBytes())).isEqualTo("one");
    assertThat(got.attachments().get("one.txt").contentType()).isEqualTo("text/plain");
    assertThat(got.payload().get("count").asInt()).isEqualTo(1); // the item attachment has no bytes

    Message one =
        runMessage(
            config("get-attachment", f -> f.attachmentId = "a1"),
            TestMessage.of("{\"id\":\"m1\"}"));
    assertThat(one.attachments()).containsKey("one.txt");
  }

  /** A mail m1 whose attachments a0, a1 ... have these names; the bytes of each are its id. */
  private void mailWithAttachments(String... names) {
    var list = GraphClient.JSON.createArrayNode();
    for (int i = 0; i < names.length; i++) {
      String id = "a" + i;
      list.addObject().put("id", id).put("size", 2);
      var one = GraphClient.object().put("id", id).put("name", names[i]);
      one.put("contentType", "image/png").put("contentBytes", Support.base64(id.getBytes()));
      graph.on("GET", "/me/messages/m1/attachments/" + id, Reply.ok(one.toString()));
    }
    graph.on(
        "GET",
        "/me/messages/m1/attachments",
        Reply.ok(GraphClient.object().set("value", list).toString()));
  }

  /** The attachments of a message as name=text, in name order. */
  private static List<String> contents(Message m) {
    return m.attachments().entrySet().stream()
        .map(e -> e.getKey() + "=" + new String(e.getValue().copyBytes()))
        .sorted()
        .toList();
  }

  /** Two attachments of one name: the second used to replace the first without a word. */
  @Test
  void attachmentsOfTheSameNameAreAllKeptAndTheResultSaysWhichIsWhich() throws Exception {
    mailWithAttachments("image.png", "image.png", "image.png", "notes", "notes", ".env", ".env");
    var got = runMessage(config("get-attachment"), TestMessage.of("{\"id\":\"m1\"}"));
    assertThat(contents(got))
        .containsExactlyInAnyOrder(
            "image.png=a0",
            "image (2).png=a1",
            "image (3).png=a2",
            "notes=a3",
            "notes (2)=a4",
            ".env=a5",
            ".env (2)=a6");
    var listed = got.payload().get("attachments");
    assertThat(got.payload().get("count").asInt()).isEqualTo(7);
    assertThat(listed.get(1).get("id").asString()).isEqualTo("a1");
    assertThat(listed.get(1).get("name").asString()).isEqualTo("image (2).png");
    assertThat(listed.get(1).get("originalName").asString()).isEqualTo("image.png");
    assertThat(listed.get(0).has("originalName")).isFalse(); // it kept its name
  }

  @Test
  void aNumberedNameNeverTakesTheNameOfAnotherAttachment() throws Exception {
    mailWithAttachments("image (2).png", "image.png", "image.png", "image (4).png");
    var in =
        TestMessage.of("{\"id\":\"m1\"}")
            .withAttachment("image (3).png", "image/png", "mine".getBytes());
    assertThat(contents(runMessage(config("get-attachment"), in)))
        .containsExactlyInAnyOrder(
            "image (2).png=a0",
            "image.png=a1",
            "image (3).png=mine",
            "image (4).png=a2",
            "image (4) (2).png=a3");
  }

  @Test
  void renamedAttachmentsAreLoggedInOneLineForTheMail() throws Exception {
    mailWithAttachments("a\nb.png", "a\nb.png", "a\nb.png");
    var h = host(config("get-attachment"));
    node.onMessage(TestMessage.of("{\"id\":\"m1\"}"), h);
    assertThat(h.logLines).hasSize(1);
    assertThat(h.logLines.getFirst())
        .contains("'a b.png' is now 'a b (2).png'", "'a b.png' is now 'a b (3).png'")
        .doesNotContain("\n");
  }

  @Test
  void theLogNamesFiveOfSixRenamedAttachmentsAndCountsTheRest() throws Exception {
    mailWithAttachments("a.png", "a.png", "a.png", "a.png", "a.png", "a.png", "a.png");
    var h = host(config("get-attachment"));
    node.onMessage(TestMessage.of("{\"id\":\"m1\"}"), h);
    assertThat(h.logLines).hasSize(1);
    assertThat(h.logLines.getFirst()).endsWith("'a.png' is now 'a (6).png', and 1 more");
  }

  @Test
  void theLogNamesAllOfFiveRenamedAttachments() throws Exception {
    mailWithAttachments("a.png", "a.png", "a.png", "a.png", "a.png", "a.png");
    var h = host(config("get-attachment"));
    node.onMessage(TestMessage.of("{\"id\":\"m1\"}"), h);
    assertThat(h.logLines.getFirst()).endsWith("'a.png' is now 'a (6).png'");
  }

  @Test
  void aVeryLongAttachmentNameIsCutInTheLogButNotInTheResult() throws Exception {
    String emoji = "\uD83D\uDE00"; // two chars: after the one letter, a cut at 80 chars would halve one
    String name = "n" + emoji.repeat(2500) + ".png";
    mailWithAttachments(name, name);
    var h = host(config("get-attachment"));
    var got =
        node.onMessage(TestMessage.of("{\"id\":\"m1\"}"), h).emissions().getFirst().message();
    assertThat(h.logLines.getFirst()).contains("'n" + emoji.repeat(79) + "…'").hasSizeLessThan(500);
    assertThat(got.payload().get("attachments").get(1).get("originalName").asString())
        .isEqualTo(name);
  }

  @Test
  void attachmentsOfDifferentNamesKeepThemAndNothingIsLogged() throws Exception {
    mailWithAttachments("one.png", "two.png");
    var h = host(config("get-attachment"));
    var got =
        node.onMessage(TestMessage.of("{\"id\":\"m1\"}"), h).emissions().getFirst().message();
    assertThat(contents(got)).containsExactly("one.png=a0", "two.png=a1");
    assertThat(got.payload().toString()).doesNotContain("originalName");
    assertThat(h.logLines).isEmpty();
  }

  @Test
  void addsAttachmentsToAMessage() throws Exception {
    graph.on("POST", "/me/messages/m1/attachments", Reply.json(201, "{\"id\":\"new\"}"));
    Message m =
        TestMessage.of("{\"id\":\"m1\"}")
            .withAttachment("a.txt", "text/plain", "A".getBytes())
            .withAttachment("b.txt", "text/plain", "B".getBytes());
    var out = runMessage(config("add-attachment"), m);
    assertThat(out.payload().get("count").asInt()).isEqualTo(2);
    assertThat(graph.requests("POST", "/me/messages/m1/attachments")).hasSize(2);
    assertThatThrownBy(() -> run(config("add-attachment"), "{\"id\":\"m1\"}"))
        .hasMessageContaining("no attachment to add");
    var big =
        TestMessage.of("{\"id\":\"m1\"}")
            .withAttachment("big", "x/y", new byte[3 * 1024 * 1024 + 1]);
    assertThatThrownBy(() -> runMessage(config("add-attachment"), big))
        .hasMessageContaining("over 3 MB");
  }

  @Test
  void listsAndCreatesFolders() throws Exception {
    graph.on(
        "GET",
        "/me/mailFolders",
        Reply.ok("{\"value\":[{\"id\":\"f1\",\"displayName\":\"Inbox\"}]}"));
    graph.on("GET", "/me/mailFolders/f1/childFolders", Reply.ok("{\"value\":[]}"));
    graph.on("POST", "/me/mailFolders", Reply.json(201, "{\"id\":\"f2\"}"));
    graph.on("POST", "/me/mailFolders/f1/childFolders", Reply.json(201, "{\"id\":\"f3\"}"));
    assertThat(run(config("list-folders", f -> f.folder = ""), "{}").get("count").asInt())
        .isEqualTo(1);
    assertThat(run(config("list-folders", f -> f.folder = "f1"), "{}").get("count").asInt())
        .isZero();
    assertThat(
            run(
                    config(
                        "create-folder",
                        f -> {
                          f.folder = "";
                          f.folderName = "Projects";
                        }),
                    "{}")
                .get("id")
                .asString())
        .isEqualTo("f2");
    assertThat(
            graph
                .requests("POST", "/me/mailFolders")
                .getFirst()
                .body()
                .get("displayName")
                .asString())
        .isEqualTo("Projects");
    assertThat(
            run(
                    config(
                        "create-folder",
                        f -> {
                          f.folder = "f1";
                          f.folderName = "Sub";
                        }),
                    "{}")
                .get("id")
                .asString())
        .isEqualTo("f3");
  }

  @Test
  void graphErrorsCarryTheStatusCodeAndMessage() {
    graph.on(
        "GET",
        "/me/messages/gone",
        Reply.error(404, "ErrorItemNotFound", "The specified object was not found in the store."));
    assertThatThrownBy(() -> run(config("get"), "{\"id\":\"gone\"}"))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining("404")
        .hasMessageContaining("ErrorItemNotFound")
        .hasMessageContaining("not found in the store");
  }

  @Test
  void aThrottledCallIsRepeatedAfterRetryAfter() throws Exception {
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    graph.on(
        "GET",
        "/me/messages/t1",
        s ->
            calls.incrementAndGet() < 3
                ? new Reply(
                    429,
                    "{\"error\":{\"code\":\"TooManyRequests\",\"message\":\"slow\"}}".getBytes(),
                    java.util.Map.of("Retry-After", "7"))
                : Reply.ok("{\"id\":\"t1\"}"));
    var waits = new java.util.ArrayList<Long>();
    GraphClients.sleeper = waits::add;
    assertThat(run(config("get"), "{\"id\":\"t1\"}").get("id").asString()).isEqualTo("t1");
    assertThat(waits).containsExactly(7000L, 7000L);

    // Throttling that never clears ends as an error after the tries.
    graph.on(
        "GET",
        "/me/messages/t2",
        Reply.json(503, "{\"error\":{\"code\":\"serviceNotAvailable\",\"message\":\"busy\"}}"));
    waits.clear();
    assertThatThrownBy(() -> run(config("get"), "{\"id\":\"t2\"}"))
        .hasMessageContaining("503")
        .hasMessageContaining("serviceNotAvailable");
    assertThat(waits).hasSize(4);
  }

  @Test
  void aMissingTokenAndBadConfigAreErrors() {
    var h = new TestHost<>(config("get"));
    assertThatThrownBy(() -> node.onMessage(TestMessage.of("{\"id\":\"x\"}"), h))
        .hasMessageContaining("Microsoft 365 is not signed in yet: open the service 'conn'");
    assertThatThrownBy(() -> run(config("nope"), "{}")).hasMessageContaining("Unknown operation");
    assertThatThrownBy(() -> run(config("get", f -> f.resultPath = "tags"), "{\"id\":\"m1\"}"))
        .isInstanceOf(Exception.class);
  }

  @Test
  void theResultPathKeepsTheRestOfThePayload() throws Exception {
    graph.on("GET", "/me/messages/m1", Reply.ok("{\"id\":\"m1\"}"));
    var p = run(config("get", f -> f.resultPath = "payload.mail"), "{\"id\":\"m1\",\"keep\":1}");
    assertThat(p.get("keep").asInt()).isEqualTo(1);
    assertThat(p.get("mail").get("id").asString()).isEqualTo("m1");
  }

  @Test
  void validates() {
    var draft = TestHost.draft(false, false, Set.of());
    assertThat(node.validate(config("list"), draft)).isEmpty();
    assertThat(node.validate(config("send"), draft)).hasSize(1); // no address
    assertThat(node.validate(config("move"), draft)).hasSize(1);
    assertThat(node.validate(config("search"), draft)).hasSize(1);
    assertThat(node.validate(config("nope"), draft)).hasSize(1);
    assertThat(node.validate(config("create-folder"), draft)).hasSize(1);
    assertThat(
            node.validate(
                config(
                    "get",
                    f -> {
                      f.messageId = "{{bad path}}";
                      f.extra = "[1]";
                      f.resultPath = "tags";
                    }),
                draft))
        .hasSize(3);
    assertThat(MsMail.class.getAnnotation(com.modcron.node.NodeType.class).simulateSafe())
        .isFalse();
  }

  @Test
  void everyFieldHasHelp() {
    for (var rc : MsMail.Config.class.getRecordComponents()) {
      var f = rc.getAnnotation(com.modcron.node.Field.class);
      assertThat(f).as(rc.getName()).isNotNull();
      assertThat(f.help()).as(rc.getName()).isNotBlank();
    }
  }
}
