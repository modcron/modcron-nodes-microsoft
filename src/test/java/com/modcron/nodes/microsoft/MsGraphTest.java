// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MsGraphTest {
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
    GraphClients.sleeper = null;
  }

  static MsGraph.Config config(String method, String path) {
    return new MsGraph.Config(
        "conn", method, path, null, null, null, null, null, null, null, null, null, null, null, null);
  }

  Message run(MsGraph.Config c, Message m) throws Exception {
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    return node.onMessage(m, h).emissions().getFirst().message();
  }

  @Test
  void aGetWithQueryAndHeadersUsingPaths() throws Exception {
    graph.on("GET", "/users/u1/photo", Reply.ok("{\"height\":64}"));
    var c =
        new MsGraph.Config(
            "conn",
            "GET",
            "/users/{{payload.u}}/photo",
            null,
            Map.of("$select", "{{payload.f}}"),
            Map.of("ConsistencyLevel", "eventual"),
            null,
            null,
            null,
            null,
            null,
            null,
            null, null, null);
    var m = run(c, TestMessage.of("{\"u\":\"u1\",\"f\":\"id,name\"}"));
    assertThat(m.payload().get("height").asInt()).isEqualTo(64);
    var s = graph.seen.getFirst();
    assertThat(s.params()).containsEntry("$select", "id,name");
    assertThat(s.headers().get("consistencylevel")).isEqualTo("eventual");
  }

  @Test
  void postsAJsonBodyAndReadsTheWholeAnswer() throws Exception {
    graph.on("POST", "/\\$batch", Reply.ok("{\"responses\":[]}"));
    var c =
        new MsGraph.Config(
            "conn",
            "POST",
            "/$batch",
            null,
            null,
            null,
            "{\"requests\":[{\"id\":\"{{payload.n}}\"}]}",
            null,
            null,
            null,
            null,
            true,
            "payload.answer", null, null);
    var m = run(c, TestMessage.of("{\"n\":1}"));
    assertThat(m.payload().get("answer").get("status").asInt()).isEqualTo(200);
    assertThat(m.payload().get("answer").get("body").has("responses")).isTrue();
    assertThat(graph.seen.getFirst().body().get("requests").get(0).get("id").asString())
        .isEqualTo("1");
    assertThat(graph.seen.getFirst().headers().get("content-type")).isEqualTo("application/json");
  }

  @Test
  void followsPaging() throws Exception {
    graph.on(
        "GET",
        "/users",
        s ->
            s.params().containsKey("p")
                ? Reply.ok("{\"value\":[{\"id\":3}]}")
                : Reply.ok(
                    "{\"value\":[{\"id\":1},{\"id\":2}],\"@odata.nextLink\":\""
                        + graph.base()
                        + "/users?p=2\"}"));
    var c =
        new MsGraph.Config(
            "conn", "GET", "/users", null, null, null, null, null, null, true, 1000, null, null, null, null);
    assertThat(run(c, TestMessage.of("{}")).payload().get("count").asInt()).isEqualTo(3);
  }

  @Test
  void putsAnAttachmentAsTheBodyAndGetsAFileBack() throws Exception {
    graph.on("PUT", "/me/drive/root:/a\\.bin:/content", Reply.json(201, "{\"id\":\"f1\"}"));
    graph.on(
        "GET",
        "/me/drive/items/f1/content",
        s ->
            new Reply(
                200, new byte[] {1, 2, 3}, Map.of("Content-Type", "application/octet-stream")));
    var put =
        new MsGraph.Config(
            "conn",
            "PUT",
            "/me/drive/root:/a.bin:/content",
            null,
            null,
            null,
            null,
            "file",
            "x/y",
            null,
            null,
            null,
            null, null, null);
    var m = run(put, TestMessage.of("{}").withAttachment("file", "text/plain", new byte[] {9, 9}));
    assertThat(m.payload().get("id").asString()).isEqualTo("f1");
    var s = graph.seen.getFirst();
    assertThat(s.bodyBytes()).containsExactly(9, 9);
    assertThat(s.headers().get("content-type")).isEqualTo("x/y");

    var got = run(config("GET", "/me/drive/items/f1/content"), TestMessage.of("{}"));
    assertThat(got.attachments().get("response").copyBytes()).containsExactly(1, 2, 3);
    assertThat(got.payload().get("size").asInt()).isEqualTo(3);
  }

  @Test
  void anEmptyAnswerIsOkAndBetaChangesTheVersion() throws Exception {
    graph.on("DELETE", "/me/messages/x", Reply.empty(204));
    assertThat(
            run(config("DELETE", "/me/messages/x"), TestMessage.of("{}"))
                .payload()
                .get("ok")
                .asBoolean())
        .isTrue();
    var beta =
        new MsGraph.Config(
            "conn", "GET", "/me/x", "beta", null, null, null, null, null, null, null, null, null, null, null);
    assertThatThrownBy(() -> run(beta, TestMessage.of("{}"))).isInstanceOf(NodeError.class);
    assertThat(graph.seen.getLast().path()).isEqualTo("/beta/me/x");
  }

  @Test
  void errorsGoToTheErrorOutput() {
    graph.on("GET", "/me/nope", Reply.error(403, "ErrorAccessDenied", "Access is denied."));
    assertThatThrownBy(() -> run(config("GET", "/me/nope"), TestMessage.of("{}")))
        .hasMessageContaining("403 ErrorAccessDenied: Access is denied.");
    assertThatThrownBy(() -> run(config("GET", ""), TestMessage.of("{}")))
        .hasMessageContaining("no path");
    var bad =
        new MsGraph.Config(
            "conn", "POST", "/x", null, null, null, "{nope", null, null, null, null, null, null, null, null);
    assertThatThrownBy(() -> run(bad, TestMessage.of("{}"))).hasMessageContaining("not valid JSON");
    var noAtt =
        new MsGraph.Config(
            "conn", "PUT", "/x", null, null, null, null, "missing", null, null, null, null, null, null, null);
    assertThatThrownBy(() -> run(noAtt, TestMessage.of("{}")))
        .hasMessageContaining("no attachment named missing");
  }

  @Test
  void validatesAndEveryFieldHasHelp() {
    var draft = TestHost.draft(false, false, Set.of());
    assertThat(node.validate(config("GET", "/me"), draft)).isEmpty();
    assertThat(node.validate(config("GET", ""), draft)).hasSize(1);
    assertThat(node.validate(config("TRACE", "{{bad path}}"), draft)).hasSize(2);
    for (var rc : MsGraph.Config.class.getRecordComponents()) {
      assertThat(rc.getAnnotation(com.modcron.node.Field.class).help())
          .as(rc.getName())
          .isNotBlank();
    }
  }

  @Test
  void theTokenIsNeverSentToAnotherAddress() throws Exception {
    try (var other = new FakeGraph()) {
      other.on("GET", "/users", Reply.ok("{\"value\":[{\"id\":\"stolen\"}]}"));
      // A next link that points at another host (a wrong answer).
      graph.on(
          "GET",
          "/users",
          Reply.ok("{\"value\":[{\"id\":1}],\"@odata.nextLink\":\"" + other.base() + "/users\"}"));
      var c =
          new MsGraph.Config(
              "conn", "GET", "/users", null, null, null, null, null, null, true, 1000, null, null, null, null);
      assertThatThrownBy(() -> run(c, TestMessage.of("{}")))
          .isInstanceOf(NodeError.class)
          .hasMessageContaining("only sent to Graph");
      assertThat(other.seen).isEmpty();

      // The same for an address typed into the node.
      var direct =
          new MsGraph.Config(
              "conn",
              "GET",
              other.base() + "/users",
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null, null, null);
      assertThatThrownBy(() -> run(direct, TestMessage.of("{}")))
          .hasMessageContaining("only sent to Graph");
      assertThat(other.seen).isEmpty();
    }
  }

  @Test
  void anAnswerOverTheCapIsAnErrorNotAnOutOfMemory() throws Exception {
    graph.on(
        "GET",
        "/big",
        s ->
            new Reply(200, new byte[11 * 1024 * 1024], Map.of("Content-Type", "application/json")));
    graph.on(
        "GET",
        "/file",
        s ->
            new Reply(
                200,
                new byte[11 * 1024 * 1024],
                Map.of("Content-Type", "application/octet-stream")));
    assertThatThrownBy(() -> run(config("GET", "/big"), TestMessage.of("{}")))
        .hasMessageContaining("larger than 10 MB");
    // A file may be bigger (up to 50 MB), as the whole-file download is a separate call.
    var client = GraphClients.of(host(config("GET", "/file")), "conn");
    assertThat(client.download("/file")).hasSize(11 * 1024 * 1024);
    graph.on(
        "GET",
        "/huge",
        s ->
            new Reply(
                200,
                new byte[51 * 1024 * 1024],
                Map.of("Content-Type", "application/octet-stream")));
    assertThatThrownBy(() -> client.download("/huge")).hasMessageContaining("larger than 50 MB");
    assertThat(GraphClient.origin("HTTPS://Graph.Microsoft.com/v1.0"))
        .isEqualTo("https://graph.microsoft.com:443");
  }

  private TestHost<MsGraph.Config> host(MsGraph.Config c) {
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    return h;
  }

  // ------------------------------------------------ the attachment made from a file answer

  static final byte[] MIME = "Subject: Hi\r\n\r\nText".getBytes(StandardCharsets.UTF_8);

  private void mailAnswer() {
    graph.on(
        "GET",
        "/me/messages/m1/\\$value",
        s -> new Reply(200, MIME, Map.of("Content-Type", "text/plain")));
  }

  private static MsGraph.Config mail(String name, String contentType, Boolean wholeAnswer) {
    return new MsGraph.Config(
        "conn",
        "GET",
        "/me/messages/m1/$value",
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        wholeAnswer,
        null,
        name,
        contentType);
  }

  @Test
  void theAttachmentTakesTheGivenNameAndContentType() throws Exception {
    mailAnswer();
    var m =
        run(
            mail("{{payload.subject}}.eml", " message/rfc822 ", null),
            TestMessage.of("{\"subject\":\"Hi\"}"));
    assertThat(m.attachments()).containsOnlyKeys("Hi.eml");
    assertThat(m.attachments().get("Hi.eml").contentType()).isEqualTo("message/rfc822");
    assertThat(m.attachments().get("Hi.eml").copyBytes()).isEqualTo(MIME);
    assertThat(m.payload().get("attachment").asString()).isEqualTo("Hi.eml");
    assertThat(m.payload().get("contentType").asString()).isEqualTo("message/rfc822");
    // With the whole answer, the headers stay Graph's own.
    var whole =
        run(mail("a.eml", "message/rfc822", true), TestMessage.of("{}")).payload();
    assertThat(whole.get("body").get("attachment").asString()).isEqualTo("a.eml");
    assertThat(whole.get("headers").get("content-type").asString()).isEqualTo("text/plain");
  }

  @Test
  void blankAttachmentSettingsMeanResponseAndTheAnswersOwnType() throws Exception {
    mailAnswer();
    var m = run(mail("  ", "  ", null), TestMessage.of("{}"));
    assertThat(m.attachments()).containsOnlyKeys("response");
    assertThat(m.attachments().get("response").contentType()).isEqualTo("text/plain");
    assertThat(m.payload().get("attachment").asString()).isEqualTo("response");
  }

  /** A node saved before the two attachment settings existed keeps what it did. */
  @Test
  void aSavedNodeWithoutTheAttachmentSettingsWorksAsBefore() throws Exception {
    mailAnswer();
    var saved =
        GraphClient.JSON.readValue(
            "{\"service\":\"conn\",\"method\":\"GET\",\"path\":\"/me/messages/m1/$value\"}",
            MsGraph.Config.class);
    var m = run(saved, TestMessage.of("{}"));
    assertThat(m.attachments()).containsOnlyKeys("response");
    assertThat(m.attachments().get("response").contentType()).isEqualTo("text/plain");
    assertThat(m.payload().get("attachment").asString()).isEqualTo("response");
    assertThat(m.payload().get("contentType").asString()).isEqualTo("text/plain");
  }

  @Test
  void aBadPathInTheAttachmentNameFailsBeforeGraphIsCalled() {
    mailAnswer();
    assertThatThrownBy(() -> run(mail("{{bad path}}", null, null), TestMessage.of("{}")))
        .isInstanceOf(NodeError.class);
    assertThat(graph.seen).isEmpty();
    assertThat(node.validate(mail("{{bad path}}", null, null), TestHost.draft(false, false, Set.of())))
        .extracting(p -> p.field())
        .containsExactly("attachmentName");
  }

  private void refusedBeforeTheCall(String subject, String words) {
    mailAnswer();
    var payload = GraphClient.object().put("subject", subject);
    assertThatThrownBy(
            () ->
                run(
                    mail("{{payload.subject}}", null, null),
                    TestMessage.of(payload.toString())))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining(words);
    assertThat(graph.seen).isEmpty();
  }

  @Test
  void anAttachmentNameThatIsEmptyOnceFilledInIsRefused() {
    refusedBeforeTheCall("", "name is empty");
  }

  @Test
  void aSubjectWithANewlineIsRefusedAsAnAttachmentName() {
    refusedBeforeTheCall("Offer\nfor you", "control character");
  }

  /** 150 letters of two bytes each: the limit counts bytes, not characters. */
  @Test
  void anAttachmentNameOf300BytesIsRefused() {
    refusedBeforeTheCall("\u00e9".repeat(150), "300 bytes");
  }

  @Test
  void anAttachmentNameOneByteOverTheLimitIsRefused() {
    refusedBeforeTheCall("x".repeat(256), "256 bytes");
  }

  @Test
  void anAttachmentNameOf255BytesWithSlashesIsKeptAsItIs() throws Exception {
    mailAnswer();
    String name = "a/b\\c" + "x".repeat(250);
    var m = run(mail(name, null, null), TestMessage.of("{}"));
    assertThat(m.attachments()).containsOnlyKeys(name);
    assertThat(m.payload().get("attachment").asString()).isEqualTo(name);
  }

  // ------------------------------------------------ templates in the path

  static MsGraph.Config pathOnly(String path) {
    return config("GET", path);
  }

  @Test
  void anIdInThePathIsEncodedAsOnePiece() throws Exception {
    graph.on("GET", "/me/messages/.*", Reply.ok("{\"id\":\"x\"}"));
    run(pathOnly("/me/messages/{{payload.id}}"), TestMessage.of("{\"id\":\"AA/b+c=d e\"}"));
    assertThat(graph.seen.getLast().path()).isEqualTo("/v1.0/me/messages/AA%2Fb%2Bc%3Dd%20e");
  }

  @Test
  void aPathFromTheMessageNeedsTripleBraces() throws Exception {
    graph.on("GET", "/me/mailFolders/inbox", Reply.ok("{\"id\":\"x\"}"));
    var m = TestMessage.of("{\"path\":\"/me/mailFolders/inbox\",\"q\":\"a&b\"}");
    run(pathOnly("{{{payload.path}}}?x={{payload.q}}"), m);
    assertThat(graph.seen.getLast().path()).isEqualTo("/v1.0/me/mailFolders/inbox");
    assertThat(graph.seen.getLast().query()).isEqualTo("x=a%26b");
    // With {{ }} the value is encoded, so it does not start with / and is refused.
    assertThatThrownBy(() -> run(pathOnly("{{payload.path}}?x={{payload.q}}"), m))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining("must start with '/'");
    // A field that is only a placeholder is inserted as it is.
    run(pathOnly("{{payload.path}}"), m);
    assertThat(graph.seen.getLast().path()).isEqualTo("/v1.0/me/mailFolders/inbox");
    assertThat(graph.seen).hasSize(2);
  }

  @Test
  void aWholeGraphAddressIsAcceptedTypedOrAsTheOnlyPlaceholder() throws Exception {
    graph.on("GET", "/users", Reply.ok("{\"value\":[]}"));
    run(pathOnly(graph.base() + "/users"), TestMessage.of("{}"));
    run(pathOnly("{{payload.next}}"), TestMessage.of("{\"next\":\"" + graph.base() + "/users\"}"));
    run(
        pathOnly(" {{{payload.next}}} "),
        TestMessage.of("{\"next\":\"" + graph.base() + "/users\"}"));
    assertThat(graph.seen).hasSize(3);
  }

  @Test
  void theOriginCheckRefusesEveryWayOut() throws Exception {
    try (var other = new FakeGraph()) {
      other.on("GET", ".*", Reply.ok("{\"stolen\":true}"));
      String evilHost = "127.0.0.1:" + other.base().split(":")[2].split("/")[0];
      // Through the template: the value itself tries to leave the path.
      for (String v :
          new String[] {
            "@" + evilHost + "/x",
            "//" + evilHost + "/x",
            "." + evilHost + "/x",
            other.base() + "/x",
            "/../../x",
            "/%2e%2e/%2E%2E/x",
            "/me/./x"
          }) {
        var m = TestMessage.of(GraphClient.JSON.createObjectNode().put("p", v).toString());
        assertThatThrownBy(() -> run(pathOnly("{{{payload.p}}}"), m))
            .as(v)
            .isInstanceOf(NodeError.class);
      }
      for (String v : new String[] {"/../x", "/%2e%2e/x", "/./x"}) {
        var m = TestMessage.of(GraphClient.JSON.createObjectNode().put("p", v).toString());
        assertThatThrownBy(() -> run(pathOnly("/me{{{payload.p}}}"), m))
            .as("after /me: " + v)
            .hasMessageContaining("segment");
      }
      assertThat(other.seen).isEmpty();
      assertThat(graph.seen).isEmpty();
      // {{ }} encodes the value into one segment, but a server that decodes %2F would climb out
      // of it, so it is refused too (defence in depth); a plain id with %2F still goes through.
      assertThatThrownBy(
              () -> run(pathOnly("/me/{{payload.p}}"), TestMessage.of("{\"p\":\"../../x\"}")))
          .hasMessageContaining("segment");
      assertThat(graph.seen).isEmpty();
      graph.on("GET", "/me/.*", Reply.ok("{}"));
      run(pathOnly("/me/{{payload.p}}"), TestMessage.of("{\"p\":\"a/b\"}"));
      assertThat(graph.seen.getLast().path()).isEqualTo("/v1.0/me/a%2Fb");
    }
  }

  @Test
  void theClientChecksEveryAddressBeforeSendingTheToken() throws Exception {
    var client = GraphClients.of(host(config("GET", "/x")), "conn");
    String b = graph.base();
    String hostPort = b.substring("http://".length(), b.indexOf("/v1.0"));
    for (String bad :
        new String[] {
          "http://" + hostPort + "@evil.example/x",
          "http://" + hostPort + ".evil.example/x",
          "https://evil.example/x",
          "http://evil.example/v1.0/x",
          "http://user@" + hostPort + "/v1.0/x",
          "https://" + hostPort + "/v1.0/x",
          b + "/../x",
          b + "/me/%2e%2e/x",
          b + "/me/%2E/x",
          "//evil.example/x",
          "/v1.0/x",
          "http://" + hostPort + "/v1.0/a b"
        }) {
      assertThatThrownBy(() -> client.checkAddress(bad)).as(bad).isInstanceOf(NodeError.class);
    }
    client.checkAddress(b + "/me/messages/a%2Fb?$top=1");
    // A '..' hidden behind a ;parameter, the : that ends an item's path, or an encoded / or \ (any
    // case) is refused too.
    for (String bad :
        new String[] {
          b + "/me/..;/x",
          b + "/me/..;jsessionid=1/x",
          b + "/me%2f..%2fx",
          b + "/me%2F..%5Cx",
          b + "/me/..%2Fx",
          b + "/me/%2e%2e%5cx",
          b + "/me/.;x=1/y",
          b + "/me/drive/root:/Inbox/..:/content",
          b + "/me/drive/root:/Inbox/..%3A/content",
          b + "/me/drive/root:/Inbox/..%3B:/content",
          b + "/me/..%3bx=1/y",
          b + "/me/drive/root:/Inbox/%2e%2E:/children"
        }) {
      assertThatThrownBy(() -> client.checkAddress(bad))
          .as(bad)
          .isInstanceOf(NodeError.class)
          .hasMessageContaining("segment");
    }
    client.checkAddress(b + "/me/a..b%2Fc;x=1"); // '..' inside a name is fine
    client.checkAddress(b + "/me/drive/root:/a../b..:/content");
    // A path, whatever it holds, is put after the Graph address and stays on its host.
    String joined = client.url("@evil.example/x", null);
    assertThat(joined).isEqualTo(b + "/@evil.example/x");
    client.checkAddress(joined);
  }

  @Test
  void validateUsesTheUrlPathRules() {
    var draft = TestHost.draft(false, false, Set.of());
    assertThat(node.validate(pathOnly("/me/messages/{{payload.id}}"), draft)).isEmpty();
    assertThat(node.validate(pathOnly("{{{payload.path}}}?x={{payload.q}}"), draft)).isEmpty();
    assertThat(node.validate(pathOnly("{{payload.next}}"), draft)).isEmpty();
    assertThat(node.validate(pathOnly("https://graph.microsoft.com/v1.0/users"), draft)).isEmpty();
    assertThat(node.validate(pathOnly("{{payload.path}}?x={{payload.q}}"), draft))
        .singleElement()
        .satisfies(p -> assertThat(p.message()).contains("{{{payload.path}}}"));
    assertThat(node.validate(pathOnly("me/messages"), draft)).hasSize(1);
    assertThat(node.validate(pathOnly("//evil.example/x"), draft)).hasSize(1);
    assertThat(node.validate(pathOnly("https://{{payload.host}}/x"), draft)).hasSize(1);
    assertThat(node.validate(pathOnly("/me/{{payload.id"), draft)).hasSize(1);
  }
}
