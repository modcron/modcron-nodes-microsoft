// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import com.modcron.node.ScheduledRun;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class MsFilesExcelTest {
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

  static final class F {
    String operation, driveType = "me", driveOwner, itemId = "{{payload.id}}", itemPath, name;
    String destination, attachment, conflict, search, linkType, linkScope, resultPath;
    Integer top = 100;
  }

  static MsFiles.Config files(String op, java.util.function.Consumer<F> set) {
    F f = new F();
    f.operation = op;
    set.accept(f);
    return new MsFiles.Config(
        "conn",
        f.operation,
        f.driveType,
        f.driveOwner,
        f.itemId,
        f.itemPath,
        f.name,
        f.destination,
        f.attachment,
        f.conflict,
        f.search,
        f.linkType,
        f.linkScope,
        f.top,
        f.resultPath);
  }

  Message runFiles(MsFiles.Config c, Message m) throws Exception {
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    return new MsFiles().onMessage(m, h).emissions().getFirst().message();
  }

  JsonNode files(MsFiles.Config c, String payload) throws Exception {
    return runFiles(c, TestMessage.of(payload)).payload();
  }

  @Test
  void listsFolderChildrenByIdByPathAndTheRoot() throws Exception {
    graph.on("GET", "/me/drive/root/children", Reply.ok("{\"value\":[{\"id\":\"a\"}]}"));
    graph.on(
        "GET",
        "/me/drive/root:/My%20Docs/Sub:/children",
        Reply.ok("{\"value\":[{\"id\":\"b\"},{\"id\":\"c\"}]}"));
    graph.on("GET", "/me/drive/items/f1/children", Reply.ok("{\"value\":[]}"));
    assertThat(files(files("list-children", f -> f.itemId = ""), "{}").get("count").asInt())
        .isEqualTo(1);
    assertThat(
            files(
                    files("list-children", f -> f.itemPath = "/My Docs/{{payload.sub}}"),
                    "{\"sub\":\"Sub\"}")
                .get("count")
                .asInt())
        .isEqualTo(2);
    assertThat(files(files("list-children", f -> {}), "{\"id\":\"f1\"}").get("count").asInt())
        .isZero();
  }

  @Test
  void getsSharePointAndUserDrives() throws Exception {
    graph.on("GET", "/sites/s1/drive/items/i1", Reply.ok("{\"id\":\"i1\"}"));
    graph.on("GET", "/drives/d9/items/i1", Reply.ok("{\"id\":\"i1d\"}"));
    graph.on("GET", "/users/u%401/drive/root:/a\\.txt", Reply.ok("{\"id\":\"ua\"}"));
    assertThat(
            files(
                    files(
                        "get-item",
                        f -> {
                          f.driveType = "site";
                          f.driveOwner = "s1";
                        }),
                    "{\"id\":\"i1\"}")
                .get("id")
                .asString())
        .isEqualTo("i1");
    assertThat(
            files(
                    files(
                        "get-item",
                        f -> {
                          f.driveType = "drive";
                          f.driveOwner = "d9";
                        }),
                    "{\"id\":\"i1\"}")
                .get("id")
                .asString())
        .isEqualTo("i1d");
    assertThat(
            files(
                    files(
                        "get-item",
                        f -> {
                          f.driveType = "user";
                          f.driveOwner = "u@1";
                          f.itemPath = "/a.txt";
                        }),
                    "{}")
                .get("id")
                .asString())
        .isEqualTo("ua");
    assertThatThrownBy(() -> files(files("get-item", f -> f.driveType = "site"), "{}"))
        .hasMessageContaining("no drive owner");
  }

  @Test
  void downloadsAFileIntoAnAttachment() throws Exception {
    graph.on(
        "GET",
        "/me/drive/items/f1",
        Reply.ok("{\"id\":\"f1\",\"name\":\"a.txt\",\"file\":{\"mimeType\":\"text/plain\"}}"));
    graph.on(
        "GET",
        "/me/drive/items/f1/content",
        s ->
            new Reply(
                302,
                new byte[0],
                Map.of("Location", graph.base().replace("/v1.0", "") + "/storage/blob")));
    graph.onAbsolute(
        "GET",
        "/storage/blob",
        s ->
            new Reply(200, "hello".getBytes(), Map.of("Content-Type", "application/octet-stream")));
    graph.on(
        "GET", "/me/drive/items/dir", Reply.ok("{\"id\":\"dir\",\"name\":\"d\",\"folder\":{}}"));
    var m = runFiles(files("download", f -> {}), TestMessage.of("{\"id\":\"f1\"}"));
    assertThat(new String(m.attachments().get("a.txt").copyBytes())).isEqualTo("hello");
    assertThat(m.attachments().get("a.txt").contentType()).isEqualTo("text/plain");
    assertThat(m.payload().get("size").asInt()).isEqualTo(5);
    // The storage address is called without the token.
    assertThat(graph.seen.getLast().headers()).doesNotContainKey("authorization");
    var named =
        runFiles(files("download", f -> f.attachment = "mine"), TestMessage.of("{\"id\":\"f1\"}"));
    assertThat(named.attachments()).containsKey("mine");
    assertThatThrownBy(() -> files(files("download", f -> {}), "{\"id\":\"dir\"}"))
        .hasMessageContaining("folder");
    assertThatThrownBy(() -> files(files("download", f -> f.itemId = ""), "{}"))
        .hasMessageContaining("no item id");
  }

  @Test
  void uploadsASmallFileInOneCall() throws Exception {
    graph.on(
        "PUT", "/me/drive/root:/Docs/report\\.txt:/content", Reply.json(201, "{\"id\":\"new\"}"));
    var c =
        files(
            "upload",
            f -> {
              f.itemId = "";
              f.itemPath = "/Docs";
              f.attachment = "file";
              f.name = "report.txt";
              f.conflict = "rename";
            });
    var m = TestMessage.of("{}").withAttachment("file", "text/plain", "data".getBytes());
    assertThat(runFiles(c, m).payload().get("id").asString()).isEqualTo("new");
    var s = graph.seen.getFirst();
    assertThat(new String(s.bodyBytes())).isEqualTo("data");
    assertThat(s.params()).containsEntry("@microsoft.graph.conflictBehavior", "rename");
    assertThat(s.headers().get("content-type")).isEqualTo("text/plain");
    assertThatThrownBy(
            () -> runFiles(files("upload", f -> f.attachment = "nope"), TestMessage.of("{}")))
        .hasMessageContaining("no attachment named nope");
  }

  @Test
  void uploadsABigFileThroughAnUploadSessionInPieces() throws Exception {
    graph.on(
        "POST",
        "/me/drive/items/folder1:/big\\.bin:/createUploadSession",
        Reply.ok("{\"uploadUrl\":\"" + graph.base().replace("/v1.0", "") + "/upload/1\"}"));
    graph.onAbsolute(
        "PUT",
        "/upload/1",
        s ->
            s.headers().get("content-range").endsWith("/9000000")
                    && s.headers().get("content-range").startsWith("bytes 7864320-")
                ? Reply.json(201, "{\"id\":\"big1\"}")
                : Reply.json(202, "{\"nextExpectedRanges\":[]}"));
    var c =
        files(
            "upload",
            f -> {
              f.itemId = "folder1";
              f.attachment = "blob";
              f.name = "big.bin";
            });
    var m =
        TestMessage.of("{}")
            .withAttachment("blob", "application/octet-stream", new byte[9_000_000]);
    assertThat(runFiles(c, m).payload().get("id").asString()).isEqualTo("big1");
    var pieces = graph.requests("PUT", "/upload/1".replace("/upload", "/upload"));
    var all = graph.seen.stream().filter(s -> s.path().equals("/upload/1")).toList();
    assertThat(all).hasSize(3);
    assertThat(all.get(0).headers().get("content-range")).isEqualTo("bytes 0-3932159/9000000");
    assertThat(all.get(1).headers().get("content-range"))
        .isEqualTo("bytes 3932160-7864319/9000000");
    assertThat(all.get(2).bodyBytes()).hasSize(9_000_000 - 7_864_320);
    assertThat(all).allSatisfy(s -> assertThat(s.headers()).doesNotContainKey("authorization"));
    assertThat(pieces).isEmpty();
  }

  @Test
  void createsFoldersMovesCopiesDeletesAndLinks() throws Exception {
    graph.on("POST", "/me/drive/root/children", Reply.json(201, "{\"id\":\"nf\"}"));
    graph.on(
        "GET",
        "/me/drive/root:/Archive",
        Reply.ok("{\"id\":\"arch\",\"parentReference\":{\"driveId\":\"drv\"}}"));
    graph.on("PATCH", "/me/drive/items/f1", Reply.ok("{\"id\":\"f1\",\"name\":\"x\"}"));
    graph.on(
        "POST",
        "/me/drive/items/f1/copy",
        s -> new Reply(202, new byte[0], Map.of("Location", "https://monitor/1")));
    graph.on("DELETE", "/me/drive/items/f1", Reply.empty(204));
    graph.on(
        "POST",
        "/me/drive/items/f1/createLink",
        Reply.json(201, "{\"link\":{\"webUrl\":\"https://share/1\"}}"));

    assertThat(
            files(
                    files(
                        "create-folder",
                        f -> {
                          f.itemId = "";
                          f.name = "New";
                        }),
                    "{}")
                .get("id")
                .asString())
        .isEqualTo("nf");
    var body = graph.requests("POST", "/me/drive/root/children").getFirst().body();
    assertThat(body.get("name").asString()).isEqualTo("New");
    assertThat(body.has("folder")).isTrue();
    assertThat(body.get("@microsoft.graph.conflictBehavior").asString()).isEqualTo("fail");

    files(
        files(
            "move",
            f -> {
              f.destination = "/Archive";
              f.name = "x";
            }),
        "{\"id\":\"f1\"}");
    var mv = graph.requests("PATCH", "/me/drive/items/f1").getFirst().body();
    assertThat(mv.get("parentReference").get("id").asString()).isEqualTo("arch");
    assertThat(mv.get("name").asString()).isEqualTo("x");

    var copy = files(files("copy", f -> f.destination = "/Archive"), "{\"id\":\"f1\"}");
    assertThat(copy.get("monitorUrl").asString()).isEqualTo("https://monitor/1");
    var cp = graph.requests("POST", "/me/drive/items/f1/copy").getFirst().body();
    assertThat(cp.get("parentReference").get("driveId").asString()).isEqualTo("drv");

    assertThat(files(files("delete", f -> {}), "{\"id\":\"f1\"}").get("ok").asBoolean()).isTrue();
    var link =
        files(
            files(
                "create-link",
                f -> {
                  f.linkType = "edit";
                  f.linkScope = "anonymous";
                }),
            "{\"id\":\"f1\"}");
    assertThat(link.get("link").get("webUrl").asString()).isEqualTo("https://share/1");
    var lb = graph.requests("POST", "/me/drive/items/f1/createLink").getFirst().body();
    assertThat(lb.get("type").asString()).isEqualTo("edit");
    assertThat(lb.get("scope").asString()).isEqualTo("anonymous");
    assertThatThrownBy(() -> files(files("delete", f -> f.itemId = ""), "{}"))
        .hasMessageContaining("no item id");
  }

  @Test
  void searchesAndListsSitesAndDrives() throws Exception {
    graph.on(
        "GET",
        "/me/drive/root/search\\(q='it%27%27s'\\)",
        Reply.ok("{\"value\":[{\"id\":\"r\"}]}"));
    graph.on("GET", "/sites", Reply.ok("{\"value\":[{\"id\":\"s1\"}]}"));
    graph.on("GET", "/sites/s1/drives", Reply.ok("{\"value\":[{\"id\":\"lib\"}]}"));
    graph.on("GET", "/me/drives", Reply.ok("{\"value\":[]}"));
    assertThat(files(files("search", f -> f.search = "it's"), "{}").get("count").asInt())
        .isEqualTo(1);
    assertThat(files(files("list-sites", f -> f.search = "team"), "{}").get("count").asInt())
        .isEqualTo(1);
    assertThat(graph.requests("GET", "/sites").getFirst().params()).containsEntry("search", "team");
    assertThat(
            files(
                    files(
                        "list-drives",
                        f -> {
                          f.driveType = "site";
                          f.driveOwner = "s1";
                        }),
                    "{}")
                .get("items")
                .get(0)
                .get("id")
                .asString())
        .isEqualTo("lib");
    assertThat(files(files("list-drives", f -> {}), "{}").get("count").asInt()).isZero();
  }

  /**
   * A drive as Graph's delta shows it: items carry {@code parentReference.id}, never {@code
   * parentReference.path} (driveItem delta documentation). root / Docs / Inbox / 2026, root / Docs
   * / Other, root / Docs / Inbox2.
   */
  void aDrive() {
    var parents =
        java.util.Map.of(
            "root", "", "docs", "root", "inbox", "docs", "y2026", "inbox", "other", "docs",
            "inbox2", "docs");
    graph.on("GET", "/me/drive/root:/Docs/Inbox", Reply.ok("{\"id\":\"inbox\"}"));
    graph.on("GET", "/me/drive/root:/Nope", Reply.error(404, "itemNotFound", "no such item"));
    graph.on(
        "GET",
        "/me/drive/items/[^/]+",
        s -> {
          String id = s.path().substring(s.path().lastIndexOf('/') + 1);
          String parent = parents.get(id);
          if (parent == null) {
            return Reply.error(404, "itemNotFound", "gone");
          }
          return Reply.ok(
              "{\"id\":\""
                  + id
                  + "\""
                  + (parent.isEmpty() ? "" : ",\"parentReference\":{\"id\":\"" + parent + "\"}")
                  + "}");
        });
  }

  static String item(String id, String parent, String facet) {
    return "{\"id\":\""
        + id
        + "\",\"parentReference\":{\"driveId\":\"d\",\"id\":\""
        + parent
        + "\"},\""
        + facet
        + "\":{}}";
  }

  @Test
  void filesInFiltersByFolderAndStartsFromNowQuickly() throws Exception {
    aDrive();
    graph.on(
        "GET",
        "/me/drive/root/delta",
        s ->
            s.params().containsKey("$deltatoken")
                ? Reply.ok(
                    "{\"value\":["
                        + String.join(
                            ",",
                            item("in", "inbox", "file"),
                            item("deeper", "y2026", "file"),
                            item("out", "other", "file"),
                            item("similar", "inbox2", "file"),
                            item("dir", "inbox", "folder"),
                            item("in-new-dir", "dir", "file"),
                            // A folder moved out of Inbox comes with its new parent; its files
                            // do not come at all, and a later change in it is outside.
                            item("moved", "other", "folder"),
                            item("in-moved", "moved", "file"),
                            item("orphan", "deleted-folder", "file"))
                        + "],\"@odata.deltaLink\":\""
                        + graph.base()
                        + "/me/drive/root/delta?$deltatoken=2\"}")
                : Reply.ok(
                    "{\"value\":[],\"@odata.deltaLink\":\""
                        + graph.base()
                        + "/me/drive/root/delta?$deltatoken=1\"}"));
    var c = new MsFilesIn.Config("conn", "me", null, "/Docs/Inbox", false, 60, "from-now", false);
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    new MsFilesIn().start(h);
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    assertThat(graph.seen.getFirst().params()).containsEntry("token", "latest");
    assertThat(h.emitted).isEmpty();
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    var ids = h.emitted.stream().map(e -> ((Message) e[1]).payload().get("id").asString()).toList();
    assertThat(ids).containsExactly("in", "deeper", "in-new-dir");
    assertThat(h.failures).isEmpty();
    // Each folder not seen in the delta is asked for once, and the folder's path once.
    var lookedUp =
        graph.requests("GET", "/me/drive/items/[^/]+").stream().map(r -> r.path()).toList();
    assertThat(lookedUp).doesNotHaveDuplicates();
    assertThat(graph.requests("GET", "/me/drive/root:/Docs/Inbox")).hasSize(1);
    assertThat(
            new MsFilesIn()
                .validate(
                    new MsFilesIn.Config("conn", "site", null, null, null, 1, null, null),
                    TestHost.draft(false, false, Set.of())))
        .hasSize(2);
  }

  // ------------------------------------------- the watched folder is looked up again

  /** Files In on /Docs/Inbox, whose id the fake gives from {@code folderId}; ticks by hand. */
  TestHost<MsFilesIn.Config> watching(
      java.util.concurrent.atomic.AtomicReference<String> folderId,
      java.util.function.IntFunction<String> page)
      throws Exception {
    var n = new java.util.concurrent.atomic.AtomicInteger();
    graph.on(
        "GET", "/me/drive/root:/Docs/Inbox", s -> Reply.ok("{\"id\":\"" + folderId.get() + "\"}"));
    graph.on(
        "GET",
        "/me/drive/items/[^/]+",
        s -> Reply.error(404, "itemNotFound", "gone")); // every other folder is gone
    graph.on(
        "GET",
        "/me/drive/root/delta",
        s ->
            Reply.ok(
                "{\"value\":["
                    + (s.params().containsKey("$deltatoken") ? page.apply(n.incrementAndGet()) : "")
                    + "],\"@odata.deltaLink\":\""
                    + graph.base()
                    + "/me/drive/root/delta?$deltatoken=1\"}"));
    var c = new MsFilesIn.Config("conn", "me", null, "/Docs/Inbox", false, 60, "from-now", false);
    var h = new TestHost<>(c);
    h.clock =
        java.time.Clock.fixed(Instant.parse("2026-12-03T01:00:00Z"), java.time.ZoneOffset.UTC);
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    new MsFilesIn().start(h);
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now())); // first run, from now
    return h;
  }

  static List<String> sent(TestHost<?> h) {
    return h.emitted.stream().map(e -> ((Message) e[1]).payload().get("id").asString()).toList();
  }

  /**
   * An item too large to read goes through the folder judge too (its parent
   * is kept by the skim): one outside the watched folder raises no alarm, one inside is skipped
   * visibly.
   */
  @Test
  void aFileTooLargeToReadIsJudgedByFolderBeforeItIsSkipped() throws Exception {
    aDrive();
    String pad = "x".repeat(11 * 1024 * 1024);
    String[] parent = {"other"};
    graph.on(
        "GET",
        "/me/drive/root/delta",
        s ->
            s.params().containsKey("$deltatoken")
                ? Reply.ok(
                    "{\"value\":[{\"id\":\"big\",\"parentReference\":{\"id\":\""
                        + parent[0]
                        + "\"},\"file\":{},\"description\":\""
                        + pad
                        + "\"}],\"@odata.deltaLink\":\""
                        + graph.base()
                        + "/me/drive/root/delta?$deltatoken=1\"}")
                : Reply.ok(
                    "{\"value\":[],\"@odata.deltaLink\":\""
                        + graph.base()
                        + "/me/drive/root/delta?$deltatoken=1\"}"));
    var c = new MsFilesIn.Config("conn", "me", null, "/Docs/Inbox", false, 60, "from-now", false);
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    new MsFilesIn().start(h);
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now())); // first run
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    assertThat(h.emitted).isEmpty();
    assertThat(h.alarms).isEmpty(); // outside the watched folder: not ours, no alarm
    assertThat(h.logLines).noneMatch(l -> l.contains("Skipped the item"));
    parent[0] = "inbox";
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    assertThat(h.emitted).isEmpty();
    assertThat(h.alarm).contains("skipped an item, big: larger than 10 MB");
    assertThat(h.failures).isEmpty();
  }

  @Test
  void filesInFollowsAWatchedFolderThatWasRemovedAndMadeAgain() throws Exception {
    var folderId = new java.util.concurrent.atomic.AtomicReference<>("inbox");
    var h =
        watching(
            folderId,
            n ->
                switch (n) {
                  case 1 -> item("a", "inbox", "file");
                  // The folder is deleted and made again at the same path, with a new id.
                  case 2 -> "{\"id\":\"inbox\",\"@removed\":{\"reason\":\"deleted\"}}";
                  default -> item("b", "inbox-new", "file");
                });
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    folderId.set("inbox-new");
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    assertThat(sent(h)).containsExactly("a", "b");
    assertThat(graph.requests("GET", "/me/drive/root:/Docs/Inbox")).hasSize(2);
  }

  @Test
  void filesInLooksTheFolderUpAgainAfterADay() throws Exception {
    var folderId = new java.util.concurrent.atomic.AtomicReference<>("inbox");
    var h =
        watching(folderId, n -> item(n == 1 ? "a" : "b", n == 1 ? "inbox" : "inbox-new", "file"));
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    // Made again without the delta saying so (or while the trigger was stopped).
    folderId.set("inbox-new");
    h.advance(java.time.Duration.ofHours(25));
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    assertThat(sent(h)).containsExactly("a", "b");
    assertThat(graph.requests("GET", "/me/drive/root:/Docs/Inbox")).hasSize(2);
  }

  @Test
  void filesInSkipsAnItemWhoseFolderIsGoneSaysSoAndLooksTheFolderUpAgain() throws Exception {
    var folderId = new java.util.concurrent.atomic.AtomicReference<>("inbox");
    var h =
        watching(
            folderId,
            n ->
                n == 1 ? item("orphan", "deleted-folder", "file") : item("b", "inbox-new", "file"));
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    assertThat(sent(h)).isEmpty();
    assertThat(h.logLines)
        .anyMatch(l -> l.startsWith("warn: Skipped the item orphan") && l.contains("404"));
    assertThat(h.alarm).contains("skipped an item", "orphan");
    assertThat(h.failures).isEmpty();
    // A 404 on the way up: the folder may have been remade, so it is looked up again.
    folderId.set("inbox-new");
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    assertThat(sent(h)).containsExactly("b");
    assertThat(h.alarm).as("cleared by the next good poll").isNull();
  }

  @Test
  void filesInWithAFolderThatDoesNotExistRaisesTheAlarmInsteadOfDroppingEverything() throws Exception {
    aDrive();
    graph.on(
        "GET",
        "/me/drive/root/delta",
        s ->
            Reply.ok(
                "{\"value\":["
                    + item("in", "inbox", "file")
                    + "],\"@odata.deltaLink\":\""
                    + graph.base()
                    + "/me/drive/root/delta?$deltatoken=1\"}"));
    var c = new MsFilesIn.Config("conn", "me", null, "Nope", false, 60, "emit-existing", false);
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    new MsFilesIn().start(h);
    // A folder that is not there is for the operator: the alarm, and the trigger goes on trying.
    for (int i = 0; i < 8; i++) {
      h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
      h.advance(java.time.Duration.ofMinutes(5));
    }
    assertThat(h.emitted).isEmpty();
    assertThat(h.failures).isEmpty();
    assertThat(h.alarm).startsWith("Check that what").contains("404");
    // The page was not consumed: nothing was saved past it.
    assertThat(h.contexts.getOrDefault(com.modcron.node.Context.Level.NODE, java.util.Map.of()))
        .doesNotContainKey("delta");
  }

  @Test
  void filesInWithASettingItCannotUseRaisesTheAlarmAndDoesNotFailItsStart() throws Exception {
    var c = new MsFilesIn.Config("conn", "site", null, null, false, 60, "from-now", false);
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    h.recordFailures = true;
    int before = graph.seen.size();
    new MsFilesIn().start(h);
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
    assertThat(h.alarm)
        .startsWith("Change the settings of 'Test node' and deploy: There is no drive owner");
    assertThat(h.failures).isEmpty();
    assertThat(graph.seen).hasSize(before);
  }

  // ---- Excel

  static MsExcel.Config excel(
      String op, String sheet, String range, String table, String valuesPath, String values) {
    return new MsExcel.Config(
        "conn",
        op,
        "me",
        null,
        "{{payload.id}}",
        null,
        sheet,
        range,
        table,
        valuesPath,
        values,
        null);
  }

  JsonNode runExcel(MsExcel.Config c, String payload) throws Exception {
    var h = new TestHost<>(c);
    h.secrets.put("conn", "tok");
    return new MsExcel()
        .onMessage(TestMessage.of(payload), h)
        .emissions()
        .getFirst()
        .message()
        .payload();
  }

  @Test
  void excelReadsAndWritesRangesAndTableRows() throws Exception {
    graph.on(
        "GET",
        "/me/drive/items/wb/workbook/worksheets/Sheet1/range\\(address='A1:B2'\\)",
        Reply.ok("{\"address\":\"Sheet1!A1:B2\",\"values\":[[1,2],[3,4]]}"));
    graph.on(
        "GET",
        "/me/drive/items/wb/workbook/worksheets/Sheet1/usedRange",
        Reply.ok("{\"address\":\"Sheet1!A1:C3\"}"));
    graph.on(
        "PATCH",
        "/me/drive/items/wb/workbook/worksheets/Sheet1/range\\(address='A1:B2'\\)",
        Reply.ok("{\"address\":\"Sheet1!A1:B2\"}"));
    graph.on(
        "POST", "/me/drive/items/wb/workbook/tables/Sales/rows/add", Reply.ok("{\"index\":5}"));
    graph.on(
        "GET",
        "/me/drive/items/wb/workbook/worksheets",
        Reply.ok("{\"value\":[{\"name\":\"Sheet1\"}]}"));
    graph.on(
        "GET",
        "/me/drive/items/wb/workbook/tables",
        Reply.ok("{\"value\":[{\"name\":\"Sales\"}]}"));

    var read =
        runExcel(excel("read-range", "Sheet1", "A1:B2", null, null, null), "{\"id\":\"wb\"}");
    assertThat(read.get("values").get(1).get(0).asInt()).isEqualTo(3);
    assertThat(
            runExcel(excel("read-range", "Sheet1", "", null, null, null), "{\"id\":\"wb\"}")
                .get("address")
                .asString())
        .isEqualTo("Sheet1!A1:C3");

    runExcel(
        excel("write-range", "Sheet1", "A1:B2", null, "payload.rows", null),
        "{\"id\":\"wb\",\"rows\":[[\"a\",1],[\"b\",2]]}");
    assertThat(
            graph
                .requests(
                    "PATCH",
                    "/me/drive/items/wb/workbook/worksheets/Sheet1/range\\(address='A1:B2'\\)")
                .getFirst()
                .body()
                .get("values")
                .toString())
        .isEqualTo("[[\"a\",1],[\"b\",2]]");
    runExcel(
        excel("write-range", "Sheet1", "A1:B2", null, null, "[[\"{{payload.n}}\",1],[2,3]]"),
        "{\"id\":\"wb\",\"n\":\"x\"}");

    runExcel(excel("add-table-row", null, null, "Sales", null, "[\"Ada\", 42]"), "{\"id\":\"wb\"}");
    assertThat(
            graph
                .requests("POST", "/me/drive/items/wb/workbook/tables/Sales/rows/add")
                .getFirst()
                .body()
                .get("values")
                .toString())
        .isEqualTo("[[\"Ada\",42]]");
    assertThat(
            runExcel(excel("list-worksheets", null, null, null, null, null), "{\"id\":\"wb\"}")
                .get("count")
                .asInt())
        .isEqualTo(1);
    assertThat(
            runExcel(excel("list-tables", null, null, null, null, null), "{\"id\":\"wb\"}")
                .get("items")
                .get(0)
                .get("name")
                .asString())
        .isEqualTo("Sales");
  }

  @Test
  void excelErrorsAndValidation() {
    assertThatThrownBy(() -> runExcel(excel("read-range", "S", "A1", null, null, null), "{}"))
        .hasMessageContaining("no workbook");
    assertThatThrownBy(
            () -> runExcel(excel("write-range", "S", "A1", null, null, "[1,2]"), "{\"id\":\"wb\"}"))
        .hasMessageContaining("list of rows");
    assertThatThrownBy(
            () -> runExcel(excel("write-range", "S", "A1", null, null, null), "{\"id\":\"wb\"}"))
        .hasMessageContaining("no values");
    assertThatThrownBy(
            () -> runExcel(excel("write-range", "S", "A1", null, null, "{bad"), "{\"id\":\"wb\"}"))
        .hasMessageContaining("not valid JSON");
    graph.on(
        "GET",
        "/me/drive/items/wb/workbook/worksheets/Nope/usedRange",
        Reply.error(404, "ItemNotFound", "The requested resource doesn't exist."));
    assertThatThrownBy(
            () -> runExcel(excel("read-range", "Nope", "", null, null, null), "{\"id\":\"wb\"}"))
        .hasMessageContaining("404 ItemNotFound");
    var draft = TestHost.draft(false, false, Set.of());
    assertThat(new MsExcel().validate(excel("read-range", "S", null, null, null, null), draft))
        .isEmpty();
    assertThat(new MsExcel().validate(excel("write-range", null, null, null, null, null), draft))
        .hasSize(3);
    assertThat(new MsExcel().validate(excel("add-table-row", null, null, null, null, null), draft))
        .hasSize(2);
  }

  @Test
  void filesValidationAndHelp() {
    var draft = TestHost.draft(false, false, Set.of());
    assertThat(new MsFiles().validate(files("list-children", f -> {}), draft)).isEmpty();
    assertThat(new MsFiles().validate(files("upload", f -> {}), draft)).hasSize(1);
    assertThat(new MsFiles().validate(files("move", f -> f.driveType = "site"), draft)).hasSize(2);
    assertThat(new MsFiles().validate(files("search", f -> {}), draft)).hasSize(1);
    for (Class<? extends Record> k :
        List.of(MsFiles.Config.class, MsFilesIn.Config.class, MsExcel.Config.class)) {
      for (var rc : k.getRecordComponents()) {
        assertThat(rc.getAnnotation(com.modcron.node.Field.class).help())
            .as(k.getSimpleName() + "." + rc.getName())
            .isNotBlank();
      }
    }
  }

  @Test
  void aRangeIsEncodedButKeepsA1Notation() {
    assertThat(MsExcel.rangeText("A1:B2")).isEqualTo("A1:B2");
    assertThat(MsExcel.rangeText("$A$1:$B$2")).isEqualTo("$A$1:$B$2");
    assertThat(MsExcel.rangeText("'My Sheet'!A1")).isEqualTo("%27%27My%20Sheet%27%27!A1");
    assertThat(MsExcel.rangeText("A1/../x?y#z")).isEqualTo("A1%2F..%2Fx%3Fy%23z");
  }
}
