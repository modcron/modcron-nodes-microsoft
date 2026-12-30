// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Context;
import com.modcron.node.Message;
import com.modcron.node.ScheduledRun;
import com.modcron.nodes.microsoft.FakeGraph.Reply;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The saved place belongs to the account it was saved under: a service now
 * signed in as another account starts afresh, and never calls Graph with the old account's place.
 * Through Mail In and Files In, both on the shared {@link DeltaPoller}.
 */
class AccountChangeTest {
  static final String DELTA = "/me/mailFolders/inbox/messages/delta";
  static final String SWITCHED =
      "The service 'conn' is now signed in as a different account (account-a \u2192 account-b):"
          + " starting afresh";

  FakeGraph graph;

  /** If set, answers the delta calls instead of the default above. */
  volatile java.util.function.Function<FakeGraph.Seen, Reply> paging;

  @BeforeEach
  void start() throws Exception {
    graph = new FakeGraph();
    GraphClients.base = graph.base();
    GraphClients.sleeper = millis -> {};
    DeltaPoller.immediate = false;
    // Each account has its own places: a first run gives "<account>-0"; a saved place answers
    // with the items waiting there (one new mail per round for an emit-existing first run).
    graph.on(
        "GET",
        DELTA,
        s -> {
          var custom = paging;
          if (custom != null) {
            return custom.apply(s);
          }
          String token = s.params().get("$deltatoken");
          String account = graph.account;
          if (token == null) {
            return Reply.ok(
                "{\"value\":[{\"id\":\""
                    + account
                    + "-old\"}],\"@odata.deltaLink\":\""
                    + link(account + "-0")
                    + "\"}");
          }
          return Reply.ok("{\"value\":[],\"@odata.deltaLink\":\"" + link(token) + "\"}");
        });
  }

  @AfterEach
  void stop() {
    graph.close();
    GraphClients.base = GraphClient.DEFAULT_BASE;
    GraphClients.sleeper = null;
    DeltaPoller.immediate = true;
  }

  String link(String token) {
    return graph.base() + DELTA + "?$deltatoken=" + token;
  }

  static MsMailIn.Config config(String firstRun) {
    return new MsMailIn.Config("conn", "me", "inbox", 60, firstRun, false, null);
  }

  static <C extends Record> TestHost<C> started(com.modcron.node.TriggerNode<C> node, C c)
      throws Exception {
    var h = new TestHost<>(c);
    h.secrets.put("conn", "token-a-1");
    h.recordFailures = true;
    node.start(h);
    return h;
  }

  static void tick(TestHost<?> h) {
    h.tick.accept(new ScheduledRun(Instant.now(), Instant.now()));
  }

  static JsonNode saved(TestHost<?> h) {
    return h.context(Context.Level.NODE).get(DeltaPoller.STATE_KEY);
  }

  /** The delta calls made from a saved place of {@code account}. */
  List<FakeGraph.Seen> fromPlaceOf(String account, int after) {
    var calls = graph.requests("GET", DELTA);
    return calls.subList(after, calls.size()).stream()
        .filter(s -> s.params().getOrDefault("$deltatoken", "").startsWith(account + "-"))
        .toList();
  }

  List<String> ids(TestHost<?> h) {
    return h.emitted.stream().map(e -> ((Message) e[1]).payload().path("id").asString()).toList();
  }

  @Test
  void aDifferentAccountStartsAfreshAndNeverUsesTheOldPlace() throws Exception {
    var h = started(new MsMailIn(), config("from-now"));
    tick(h); // account A: first run, the place is saved with A's id
    tick(h); // and used
    assertThat(saved(h).path("account").asString()).isEqualTo("account-a");
    assertThat(saved(h).path("link").asString()).endsWith("account-a-0");
    assertThat(fromPlaceOf("account-a", 0)).hasSize(1);
    assertThat(graph.accountLookups).hasSize(1); // once per token, not per poll

    // The service is signed in again, as account B (a new token).
    graph.signInAs("account-b");
    h.secrets.put("conn", "token-b-1");
    int before = graph.requests("GET", DELTA).size();
    tick(h);

    assertThat(fromPlaceOf("account-a", before)).isEmpty(); // never A's place with B's token
    var after = graph.requests("GET", DELTA).subList(before, graph.requests("GET", DELTA).size());
    assertThat(after).hasSize(1);
    assertThat(after.getFirst().params()).doesNotContainKey("$deltatoken"); // a first run
    assertThat(after.getFirst().params().get("$filter")).startsWith("receivedDateTime ge ");
    assertThat(h.emitted).isEmpty(); // from-now: quiet
    assertThat(saved(h).path("account").asString()).isEqualTo("account-b");
    assertThat(saved(h).path("link").asString()).endsWith("account-b-0");
    assertThat(graph.accountLookups).hasSize(2);
    assertThat(graph.accountLookups.get(1).headers().get("authorization"))
        .isEqualTo("Bearer token-b-1");
    assertThat(h.logLines.stream().filter(l -> l.contains("different account")))
        .containsExactly("info: " + SWITCHED);
    assertThat(h.alarm).isEqualTo(SWITCHED); // until the next poll that works
    assertThat(h.failures).isEmpty();

    tick(h); // same account B: its place is used, no more look-ups, said only once
    assertThat(h.alarm).isNull();
    assertThat(fromPlaceOf("account-b", before)).hasSize(1);
    assertThat(graph.accountLookups).hasSize(2);
    assertThat(h.logLines.stream().filter(l -> l.contains("different account"))).hasSize(1);
    assertThat(h.alarms.stream().filter(a -> a.contains("different account"))).hasSize(1);
  }

  @Test
  void emitExistingSendsTheNewAccountsItemsAgain() throws Exception {
    var h = started(new MsMailIn(), config("emit-existing"));
    tick(h);
    assertThat(ids(h)).containsExactly("account-a-old");
    graph.signInAs("account-b");
    h.secrets.put("conn", "token-b-1");
    tick(h);
    assertThat(ids(h)).containsExactly("account-a-old", "account-b-old");
    assertThat(fromPlaceOf("account-a", 0)).isEmpty();
  }

  @Test
  void aRenewedTokenOfTheSameAccountKeepsThePlace() throws Exception {
    var h = started(new MsMailIn(), config("from-now"));
    tick(h);
    h.secrets.put("conn", "token-a-2"); // the server refreshed the token: same account
    tick(h);
    assertThat(graph.accountLookups).hasSize(2); // one look-up per token
    assertThat(fromPlaceOf("account-a", 0)).hasSize(1); // the place was used
    assertThat(h.logLines).noneMatch(l -> l.contains("different account"));
    assertThat(h.alarms).isEmpty();
  }

  @Test
  void aPlaceSavedBeforeTheCheckAdoptsTheAccountQuietlyThenTheFenceHolds() throws Exception {
    // Upgrade: the node context exactly as the code before the account check saved it (no account).
    var h = started(new MsMailIn(), config("from-now"));
    var old = Support.F.objectNode();
    old.put("source", "mail:/me/mailFolders/inbox/messages/delta?{}");
    old.put("link", link("account-a-7"));
    old.put("silent", false);
    old.put("firstRun", false);
    old.put("caughtUpAt", "2026-12-04T20:00:00Z");
    old.put("startedAt", "2026-12-01T00:00:00Z");
    h.context(Context.Level.NODE).set(DeltaPoller.STATE_KEY, old);
    paging =
        s ->
            "account-a-7".equals(s.params().get("$deltatoken"))
                ? Reply.ok(
                    "{\"value\":[{\"id\":\"waiting\"}],\"@odata.deltaLink\":\""
                        + link("account-a-8")
                        + "\"}")
                : Reply.ok("{\"value\":[],\"@odata.deltaLink\":\"" + link("account-a-8") + "\"}");
    tick(h);
    tick(h);
    // The same place, read on: what was waiting there is sent once, nothing skipped or repeated.
    assertThat(graph.requests("GET", DELTA))
        .extracting(s -> s.params().get("$deltatoken"))
        .containsExactly("account-a-7", "account-a-8");
    assertThat(ids(h)).containsExactly("waiting");
    assertThat(saved(h).path("account").asString()).isEqualTo("account-a");
    assertThat(saved(h).path("caughtUpAt").asString()).isNotEqualTo("2026-12-04T20:00:00Z");
    assertThat(h.alarms).isEmpty();
    assertThat(h.logLines).noneMatch(l -> l.startsWith("info:") || l.startsWith("warn:"));

    // A real switch after that starts afresh and says so once.
    paging = null;
    graph.signInAs("account-b");
    h.secrets.put("conn", "token-b-1");
    int before = graph.requests("GET", DELTA).size();
    tick(h);
    tick(h);
    assertThat(fromPlaceOf("account-a", before)).isEmpty();
    assertThat(saved(h).path("account").asString()).isEqualTo("account-b");
    assertThat(h.logLines.stream().filter(l -> l.contains("different account")))
        .containsExactly("info: " + SWITCHED);
    assertThat(h.alarms).containsExactly(SWITCHED);
    assertThat(h.failures).isEmpty();
  }

  @Test
  void aFailedLookUpNeverFallsBackToTheSavedPlace() throws Exception {
    var h = started(new MsMailIn(), config("from-now"));
    tick(h);
    int before = graph.requests("GET", DELTA).size();
    h.secrets.put("conn", "token-x"); // a new token: the account is looked up again

    graph.on("GET", "/me", Reply.error(503, "serviceUnavailable", "Try later"));
    tick(h);
    assertThat(graph.requests("GET", DELTA)).hasSize(before); // no call with the place
    assertThat(h.alarm).contains("has had no usable answer from Microsoft Graph since");
    assertThat(saved(h).path("link").asString()).endsWith("account-a-0"); // kept, not used
    assertThat(h.failures).isEmpty();
  }

  @Test
  void aLookUpRefusedRaisesTheSignInAlarm() throws Exception {
    var h = started(new MsMailIn(), config("from-now"));
    tick(h);
    int before = graph.requests("GET", DELTA).size();
    h.secrets.put("conn", "token-x");
    graph.on("GET", "/me", Reply.error(401, "InvalidAuthenticationToken", "Expired"));
    tick(h);
    assertThat(graph.requests("GET", DELTA)).hasSize(before);
    assertThat(h.alarm).startsWith("Graph refused the sign-in of the service 'conn'");
  }

  @Test
  void filesInForgetsTheOldAccountsFolder() throws Exception {
    String drive = "/me/drive/root/delta";
    graph.on(
        "GET", "/me/drive/root:/Inbox", s -> Reply.ok("{\"id\":\"folder-" + graph.account + "\"}"));
    graph.on(
        "GET",
        drive,
        s -> {
          String a = graph.account;
          String next = graph.base() + drive + "?token=" + a;
          return s.params().containsKey("token") && !s.params().get("token").equals("latest")
              ? Reply.ok(
                  "{\"value\":[{\"id\":\"f-"
                      + a
                      + "\",\"file\":{},\"parentReference\":{\"id\":\"folder-"
                      + a
                      + "\"}}],\"@odata.deltaLink\":\""
                      + next
                      + "\"}")
              : Reply.ok("{\"value\":[],\"@odata.deltaLink\":\"" + next + "\"}");
        });
    var c = new MsFilesIn.Config("conn", "me", null, "/Inbox", false, 60, "from-now", false);
    var h = started(new MsFilesIn(), c);
    tick(h); // first run
    tick(h); // f-account-a in folder-account-a
    assertThat(ids(h)).containsExactly("f-account-a");
    graph.signInAs("account-b");
    h.secrets.put("conn", "token-b-1");
    tick(h); // first run as B
    tick(h); // f-account-b in folder-account-b: found only if A's folder id was forgotten
    assertThat(ids(h)).containsExactly("f-account-a", "f-account-b");
    assertThat(graph.requests("GET", "/me/drive/root:/Inbox")).hasSize(2);
  }

  static String bearer(FakeGraph.Seen s) {
    return s.headers().get("authorization");
  }

  @Test
  void everyCallOfARoundCarriesTheTokenTheAccountWasCheckedWith() throws Exception {
    var h = started(new MsMailIn(), config("from-now"));
    // Signed in again as B between the two pages of A's round.
    paging =
        s -> {
          if (!s.params().containsKey("$skiptoken")) {
            graph.signInAs("account-b");
            h.secrets.put("conn", "token-b-1");
            return Reply.ok(
                "{\"value\":[],\"@odata.nextLink\":\"" + link("x") + "&$skiptoken=p2\"}");
          }
          return Reply.ok("{\"value\":[],\"@odata.deltaLink\":\"" + link("account-a-0") + "\"}");
        };
    tick(h);
    assertThat(graph.requests("GET", DELTA))
        .extracting(AccountChangeTest::bearer)
        .containsExactly("Bearer token-a-1", "Bearer token-a-1");
    assertThat(saved(h).path("account").asString()).isEqualTo("account-a");

    paging = null;
    int before = graph.requests("GET", DELTA).size();
    tick(h); // the next round checks B's token: afresh
    assertThat(fromPlaceOf("account-a", before)).isEmpty();
    assertThat(h.alarm).isEqualTo(SWITCHED);
  }

  @Test
  void aRefusedTokenPartWayIsReplacedOnlyByOneOfTheSameAccount() throws Exception {
    var h = started(new MsMailIn(), config("from-now"));
    twoPagesThen(h, "token-a-2", "account-a"); // the token expired part-way; the new one is A's
    tick(h);
    var calls = graph.requests("GET", DELTA);
    assertThat(calls)
        .extracting(AccountChangeTest::bearer)
        .containsExactly("Bearer token-a-1", "Bearer token-a-1", "Bearer token-a-2");
    assertThat(calls.get(2).params()).containsKey("$skiptoken"); // the same place, carried on
    assertThat(graph.accountLookups)
        .extracting(AccountChangeTest::bearer)
        .containsExactly("Bearer token-a-1", "Bearer token-a-2");
    assertThat(saved(h).path("account").asString()).isEqualTo("account-a");
    assertThat(h.alarm).isNull();
    assertThat(h.failures).isEmpty();
  }

  @Test
  void aRefusedTokenPartWayReplacedByAnotherAccountsEndsTheRoundAndStartsAfresh() throws Exception {
    var h = started(new MsMailIn(), config("from-now"));
    twoPagesThen(h, "token-b-1", "account-b");
    tick(h);
    var calls = graph.requests("GET", DELTA);
    // A's two calls with A's token; after the 401 nothing more from A's place: a first run as B.
    assertThat(calls)
        .extracting(AccountChangeTest::bearer)
        .containsExactly("Bearer token-a-1", "Bearer token-a-1", "Bearer token-b-1");
    assertThat(calls.get(2).params()).doesNotContainKey("$skiptoken");
    assertThat(saved(h).path("account").asString()).isEqualTo("account-b");
    assertThat(h.alarm).isEqualTo(SWITCHED);
    assertThat(h.failures).isEmpty();
  }

  /**
   * A first run whose second page refuses token-a-1 (401), by when the server's current token is
   * {@code next}, of {@code nextAccount}. A call signed with another token is answered with a delta
   * link at once (for the second page: on its saved place; for a first run: the account's own).
   */
  void twoPagesThen(TestHost<?> h, String next, String nextAccount) {
    paging =
        s -> {
          boolean page2 = s.params().containsKey("$skiptoken");
          if (!bearer(s).equals("Bearer token-a-1")) {
            return Reply.ok(
                "{\"value\":[],\"@odata.deltaLink\":\""
                    + link(page2 ? "account-a-0" : graph.account + "-0")
                    + "\"}");
          }
          if (!page2) {
            return Reply.ok(
                "{\"value\":[],\"@odata.nextLink\":\"" + link("x") + "&$skiptoken=p2\"}");
          }
          h.secrets.put("conn", next);
          graph.signInAs(nextAccount);
          return Reply.error(401, "InvalidAuthenticationToken", "Expired");
        };
  }

  @Test
  void aServiceNobodyHasSignedInIsSaidAsANextStepWithNoIdsOfTheServer() {
    var h = new TestHost<>(config("from-now"));
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> GraphClients.tokens(h, "conn").accessToken())
        .isInstanceOf(com.modcron.node.NeedsSigningIn.class)
        .hasMessage("Microsoft 365 is not signed in yet: open the service 'conn' in Settings › Services and press Sign in.");
  }
}
