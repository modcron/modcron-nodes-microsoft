// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.DraftView;
import com.modcron.node.NodeError;
import com.modcron.node.Problem;
import com.modcron.node.Severity;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Microsoft Files keeps a value from the message under the place the flow's author wrote. */
class FilledInTest {
  FakeGraph graph;

  @BeforeEach
  void start() throws Exception {
    graph = new FakeGraph();
    GraphClients.base = graph.base();
    GraphClients.sleeper = millis -> {};
    for (String method : List.of("GET", "PUT", "POST", "PATCH", "DELETE")) {
      graph.on(method, ".*", s -> Reply.ok("{\"id\":\"ID9\"}"));
    }
  }

  @AfterEach
  void stop() {
    graph.close();
    GraphClients.base = GraphClient.DEFAULT_BASE;
    GraphClients.sleeper = null;
  }

  static MsFiles.Config files(String op, Consumer<MsFilesExcelTest.F> set) {
    return MsFilesExcelTest.files(
        op,
        f -> {
          f.itemId = "I1";
          set.accept(f);
        });
  }

  /** Runs the node on a message whose payload.v is {@code value}, with an attachment f. */
  void run(MsFiles.Config c, String value) throws Exception {
    graph.seen.clear();
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    var in = TestMessage.of(GraphClient.object().put("v", value).put("w", ".").toString());
    new MsFiles().onMessage(in.withAttachment("f", "text/plain", new byte[] {1}), h);
  }

  void refused(MsFiles.Config c, String value, String... words) {
    assertThatThrownBy(() -> run(c, value))
        .as(value)
        .isInstanceOf(NodeError.class)
        .hasMessageContainingAll(words);
    assertThat(graph.seen).as("calls to Graph for " + value).isEmpty();
  }

  @Test
  void aDotDotFromTheMessageIsRefusedInEveryFieldThatSaysWhere() {
    for (String v : List.of("..", "../x", "a/../../x", "..\\x", " .. /x")) {
      String climbs = "'..' segment";
      refused(
          files("delete", f -> f.itemPath = "/Inbox/{{payload.v}}"),
          v, "'Item path' from payload.v", climbs);
      refused(
          files("upload", f -> { f.attachment = "f"; f.name = "{{payload.v}}"; }),
          v, "'Name' from payload.v", climbs);
      // these names and this folder go into the body, where the address check does not look
      refused(
          files("create-folder", f -> f.name = "{{payload.v}}"),
          v, "'Name' from payload.v", climbs);
      refused(
          files("move", f -> { f.destination = "D1"; f.name = "{{{payload.v}}}"; }),
          v, "'Name' from payload.v", climbs);
      refused(
          files("move", f -> f.destination = "{{payload.v}}"),
          v, "'Destination folder' from payload.v", climbs);
      refused(
          files("copy", f -> f.destination = "/A/{{payload.v}}"),
          v, "'Destination folder' from payload.v", climbs);
    }
  }

  /** A server may drop what follows a ';' or ':' in a segment and be left with the '..'. */
  @ParameterizedTest
  @ValueSource(strings = {"..;", "..;a=b", "..:x", "..%3Bx", "..%3ax", " .. ;x", "a/..;x", "..;\nx"})
  void aDotDotWithAParameterIsRefusedInTheNamesThatGoInTheBody(String v) {
    for (String op : List.of("create-folder", "move", "copy")) {
      refused(
          files(op, f -> {
            f.name = "{{payload.v}}";
            f.destination = "D1";
          }),
          v, "'Name' from payload.v", "'..' segment");
    }
    refused(
        files("move", f -> f.destination = "{{payload.v}}"),
        v, "'Destination folder' from payload.v", "'..' segment");
  }

  @Test
  void anUploadNamedAfterItsAttachmentIsRefusedToo() {
    refused(
        files("upload", f -> f.attachment = "{{payload.v}}"),
        "..", "'Attachment' from payload.v", "'..' segment");
  }

  @Test
  void aDotDotMadeTogetherWithTheTextAroundTheValueIsRefused() {
    refused(files("delete", f -> f.itemPath = "/Inbox/.{{payload.v}}/x"), ".", "'..' segment");
    refused(
        files("delete", f -> f.itemPath = "/Inbox/{{payload.v}}{{payload.w}}/x"),
        ".", "from payload.v, payload.w", "'..' segment");
  }

  /** An empty value joins the two dots around it. The name goes into the body, not the address. */
  @Test
  void anEmptyValueBetweenTwoDotsIsRefused() {
    refused(
        files("create-folder", f -> f.name = ".{{payload.v}}."),
        "", "'Name' from payload.v", "'..' segment");
  }

  /** A backslash before the braces writes them out: the author's text, not a value. */
  @Test
  void anEscapedPlaceholderIsTheAuthorsText() throws Exception {
    run(files("create-folder", f -> f.name = "\\{{payload.v}}/{{payload.w}}"), "..");
    assertThat(graph.seen.getFirst().body().get("name").asString()).isEqualTo("{{payload.v}}/.");
  }

  @Test
  void onlyTheValueThatBringsTheDotDotIsNamed() {
    refused(
        files("delete", f -> f.itemPath = "/Inbox/{{payload.w}}a/{{payload.v}}"),
        "../x", "'Item path' from payload.v holds");
  }

  @Test
  void aValueAfterOtherTextCannotStartANewRoot() {
    for (String v : List.of("C:\\x", "c:x", "\\\\host\\x", "//host/x", " //host/x")) {
      refused(
          files("delete", f -> f.itemPath = "/Inbox/{{payload.v}}"),
          v, "'Item path' from payload.v", "drive letter or a host");
      refused(
          files("copy", f -> f.destination = "/A/{{payload.v}}"),
          v, "'Destination folder' from payload.v", "drive letter or a host");
    }
  }

  @Test
  void aLeadingSlashStaysUnderTheTextBeforeIt() throws Exception {
    run(files("delete", f -> f.itemPath = "/Inbox/{{payload.v}}"), "/etc/x");
    assertThat(graph.seen.getFirst().path()).endsWith("/me/drive/root:/Inbox/etc/x");
  }

  @Test
  void aFieldThatBeginsWithTheValueMayNameAnyPlace() throws Exception {
    run(files("delete", f -> f.itemPath = "{{payload.v}}"), "/Documents/a..b.docx");
    assertThat(graph.seen.getFirst().path()).endsWith("/me/drive/root:/Documents/a..b.docx");
    run(files("move", f -> f.destination = "{{payload.v}}"), "/Done");
    assertThat(graph.seen.getFirst().path()).endsWith("/me/drive/root:/Done");
  }

  @Test
  void aFieldThatBeginsWithTheValueMayStartWithADriveOrAHost() throws Exception {
    for (String v : List.of("C:x", "//host/x")) {
      run(files("create-folder", f -> f.name = "{{payload.v}}"), v);
      assertThat(graph.seen.getFirst().body().get("name").asString()).isEqualTo(v);
    }
  }

  /** Fields the operation does not use, such as one left from another operation, are not looked at. */
  @Test
  void aFieldTheOperationDoesNotUseIsNotChecked() throws Exception {
    run(files("get-item", f -> { f.name = "{{payload.v}}"; f.destination = "{{payload.v}}"; }), "..");
    assertThat(graph.seen).hasSize(1);
  }

  @Test
  void aDotDotWrittenInTheSettingOrFromAVariableOrSecretIsTheAuthorsOwn() throws Exception {
    // the name goes into the body, so the address check does not refuse it first
    for (String own : List.of("..", "{{vars.up}}", "{{secrets.up}}")) {
      graph.seen.clear();
      var config = Map.of("service", "conn", "operation", "create-folder", "itemId", "I1");
      var with = new java.util.HashMap<String, Object>(config);
      with.put("name", own);
      try (var h =
          NodeHarness.of(MsFiles.class)
              .config(with)
              .service("conn", new Microsoft365("common", "cid", null, null))
              .accessToken("conn", "tok")
              .variable("up", "..")
              .secret("up", "..")
              .start()) {
        h.send("{}");
        h.next("out", Duration.ofSeconds(10));
      }
      assertThat(graph.seen.getFirst().body().get("name").asString()).as(own).isEqualTo("..");
    }
  }

  // ------------------------------------------------ the draft check

  static List<Problem> validate(MsFiles.Config c, String... outsideTriggers) {
    var plain = TestHost.draft(false, false, java.util.Set.of("conn"));
    DraftView draft =
        (DraftView)
            java.lang.reflect.Proxy.newProxyInstance(
                DraftView.class.getClassLoader(),
                new Class<?>[] {DraftView.class},
                (self, method, args) ->
                    method.getName().equals("outsideInputTriggersUpstream")
                        ? List.of(outsideTriggers)
                        : method.invoke(plain, args));
    return new MsFiles().validate(c, draft);
  }

  @Test
  void theDraftCheckWarnsWhenAnOutsiderCanChooseThePlace() {
    var path = validate(files("delete", f -> f.itemPath = " {{payload.v}}/x"), "Webhook");
    assertThat(path).hasSize(1);
    assertThat(path.getFirst().severity()).isEqualTo(Severity.WARNING);
    assertThat(path.getFirst().field()).isEqualTo("itemPath");
    assertThat(path.getFirst().message()).contains("Item path begins with a value", "Webhook");
    assertThat(validate(files("move", f -> f.destination = "{{payload.v}}"), "Webhook"))
        .extracting(Problem::field)
        .containsExactly("destination");
  }

  @Test
  void theDraftCheckDoesNotWarnWithoutAnOutsiderOrWithAFixedStart() {
    assertThat(validate(files("delete", f -> f.itemPath = "{{payload.v}}"))).isEmpty();
    for (String fixed : List.of("/Inbox/{{payload.v}}", "{{vars.home}}/{{payload.v}}", "/Inbox")) {
      assertThat(validate(files("delete", f -> f.itemPath = fixed), "Webhook")).as(fixed).isEmpty();
    }
    assertThat(validate(files("search", f -> { f.search = "x"; f.itemPath = "{{payload.v}}"; }), "Webhook"))
        .isEmpty();
  }
}
