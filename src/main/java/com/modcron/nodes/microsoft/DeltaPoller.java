// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.AlreadyBeingTriggered;
import com.modcron.node.Context;
import com.modcron.node.ContextFull;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.Overloaded;
import com.modcron.node.Registration;
import com.modcron.node.TriggerDisabled;
import com.modcron.node.TriggerHost;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Polls a Graph delta query on an interval and emits one message per created or changed item. The
 * place in the delta (the next link while a poll is under way, the delta link between polls) is
 * kept in the node context, after every page, so nothing is missed or repeated across restarts,
 * apart from the page that was being handled when the server stopped.
 *
 * <p>Rules: the first run emits the existing items or starts from now, as the setting says; a
 * {@code 410 Gone} (the saved place has expired) starts again as a first run; throttling is handled
 * by the {@link GraphClient}; a page larger than the client reads is asked for again with half as
 * many items, down to one; errors that will not go away by themselves (400, 403, 404, one item too
 * large to read) report the trigger as failed and stop polling, other errors are logged and tried
 * again at the next tick, until the same error has come 5 times in a row at the same place.
 *
 * <p>The saved place belongs to one account: it is saved with the id of the account the service was
 * signed in as (Graph's {@code /me} id, which does not change when the address does). Before any
 * call that uses the saved place, a poll checks that the service is still signed in as that
 * account; if it is not, the place is dropped and the poll starts afresh as a first run. A place saved before that (with no account id) adopts the account seen at
 * its first check, quietly, and is kept. Every call of a poll is signed with the token the account
 * was checked with ({@code RoundToken}).
 */
final class DeltaPoller {
  /**
   * Whether an item is to be sent; may ask Graph (Files In's folder). It is also shown removed
   * items, whose answer is ignored (they follow 'Emit deletions'), so it can learn from them.
   */
  @FunctionalInterface
  interface Accept {
    boolean test(JsonNode item) throws GraphException, NodeError;
  }

  /**
   * What to poll.
   *
   * @param source identifies what is polled; a different source discards the saved place
   * @param accept items that fail this are skipped (but still count as seen)
   * @param maxAge if set, the saved place is dropped after this long and a quiet new first run is
   *     made
   * @param firstRunKind how a first run is named in the log: "from now", "looking back 72 h" ...
   *     (or null)
   * @param catchUpQuery if set: after a 410 the poller starts again with this query for the time it
   *     was last up to date, and emits what it finds (the changes of the gap), instead of making a
   *     first run
   */
  record Spec(
      String service,
      int intervalSeconds,
      boolean emitExisting,
      boolean emitDeletions,
      String source,
      String startPath,
      java.util.function.Supplier<Map<String, String>> startQuery,
      Map<String, String> headers,
      Accept accept,
      Duration maxAge,
      String firstRunKind,
      java.util.function.Function<java.time.Instant, Map<String, String>> catchUpQuery) {
    /** A spec whose first run is named after {@code emitExisting}. */
    Spec(
        String service,
        int intervalSeconds,
        boolean emitExisting,
        boolean emitDeletions,
        String source,
        String startPath,
        java.util.function.Supplier<Map<String, String>> startQuery,
        Map<String, String> headers,
        Accept accept,
        Duration maxAge) {
      this(
          service,
          intervalSeconds,
          emitExisting,
          emitDeletions,
          source,
          startPath,
          startQuery,
          headers,
          accept,
          maxAge,
          null,
          null);
    }

    String kind(boolean quiet) {
      if (quiet) {
        return "from now";
      }
      if (firstRunKind != null) {
        return firstRunKind;
      }
      return emitExisting ? "emitting existing" : "from now";
    }
  }

  /** How far before the last time it was up to date a catch-up after a 410 starts. */
  static final Duration CLOCK_SKEW = Duration.ofSeconds(60);

  /** How many pages of a first run pass between two lines in the log. */
  static final int LOG_EVERY_PAGES = 10;

  /** The shortest interval a trigger may poll at. */
  static final int MIN_INTERVAL_SECONDS = 5;

  /** False in tests, which call the tick themselves: the first tick is then an interval on. */
  static volatile boolean immediate = true;

  static final String STATE_KEY = "delta";

  /**
   * Node context key: the items of a page already sent when the trigger was disabled part-way
   * through it ({@code page}: the address read, {@code sent}: the items' keys). The place stays
   * before the page, so it is read again after the enable; these items are not sent twice. Removed
   * once the place moves past the page.
   */
  static final String PARTIAL_KEY = "delta.partial";

  /**
   * Node context key: the changes a window renewal sent from the old window (event id and {@code
   * lastModifiedDateTime}), so the new window's first polls do not send the same change again.
   * Removed once a poll of the new window after its first run has reached its delta link.
   */
  static final String DRAINED_KEY = "delta.drained";

  /** The most changes {@link #DRAINED_KEY} keeps. */
  static final int MAX_DRAINED = 10_000;

  /** While draining the old window: the keys of the changes sent, else null. */
  private Set<String> draining;

  private static final java.util.regex.Pattern MAX_PAGE_SIZE =
      java.util.regex.Pattern.compile("odata\\.maxpagesize=(\\d+)");

  private final TriggerHost<?> host;
  private final Spec spec;
  private final ReentrantLock lock = new ReentrantLock();
  private final java.util.concurrent.atomic.AtomicReference<Registration> registration =
      new java.util.concurrent.atomic.AtomicReference<>();
  private volatile boolean stopped;

  /** Counted down by {@link #stop}: ends a wait between tries of a Graph call at once. */
  private final java.util.concurrent.CountDownLatch stopping =
      new java.util.concurrent.CountDownLatch(1);

  /** How many polls in a row may fail at the same place with the same error. */
  static final int MAX_FAILURES_IN_A_ROW = 5;

  /** How a delta trigger handles failed polls, for the node descriptions. */
  static final String FAILURES_HELP =
      " A poller polls at once when the server starts or the flow is deployed. Enabled again, it"
          + " polls one interval after the enable and catches up from where it stopped. A trigger"
          + " has no"
          + " error output: a failed poll is written to the node log and tried again. While Graph"
          + " cannot be reached (no connection, a timeout, throttling, any 5xx, an answer that is"
          + " not JSON, as from a captive portal or a proxy) it keeps trying, waiting longer each"
          + " time but at most 15 minutes; meanwhile the node's alarm is raised, and the node log"
          + " says when the outage began and when it ended. If Graph answers 401 (the service needs"
          + " signing in again) or 403 (it needs signing in again, or the account has no rights),"
          + " each with a current token, or the service is not signed in, the node's alarm is"
          + " raised at once, saying so, and the trigger is reported as failed after 5 such polls"
          + " in a row; a poll that works clears the alarm. Other errors (no such folder, a bad"
          + " request, an answer without the links) raise the alarm and are tried again at the next"
          + " poll; the same error 5 polls in a row at the same place in the changes reports the"
          + " trigger as failed, and it then stops polling until it is reset or deployed. One item"
          + " over 10 MB, which can never be read, is skipped: a warn line, and the node's alarm"
          + " names it until the next poll that works. If the node's context is full and the place"
          + " cannot be saved, the alarm says so, the place stays where it was, the poll does not"
          + " count towards the 5, and the next poll tries again; items already sent are not sent"
          + " again while the node runs."
          + " If the flow is backed up, the server makes the poll wait for room or refuses a"
          + " message; a refusal is told: the alarm says so, the place stays where it was, the poll"
          + " does not count towards the 5, and the next poll tries again. Either way nothing"
          + " is lost.";

  /** What a switch of account does, for the node descriptions. */
  static final String ACCOUNT_HELP =
      " The saved place belongs to the account the service is signed in as. If the service is"
          + " signed in as a different account, the saved place is dropped and the trigger starts"
          + " afresh, as its First run setting says; the node log has one info line and the node's"
          + " alarm names the old and new account ids until the next poll that works. A place saved"
          + " before this check adopts the account it first sees.";

  /** The longest wait between two polls while Graph cannot be reached. */
  static final Duration MAX_OUTAGE_WAIT = Duration.ofMinutes(15);

  /** What kind of failure a poll had. */
  enum Trouble {
    /** Graph could not be reached, or asked us to slow down: wait and try again, for ever. */
    UNREACHABLE,
    /**
     * The service may need signing in again (401, 403 with a current token, or not signed in): the
     * alarm at once, the trigger failed after {@link #MAX_FAILURES_IN_A_ROW} in a row.
     */
    SIGN_IN,
    /** Anything else: fail the trigger when it repeats at the same place. */
    STUCK
  }

  private static final java.time.format.DateTimeFormatter HOUR_MINUTE =
      java.time.format.DateTimeFormatter.ofPattern("HH:mm 'UTC'")
          .withZone(java.time.ZoneOffset.UTC);

  // The failures in a row of scheduled polls (under the lock), kept in memory only.
  private String failedAt;
  private String failedWith;
  private int failuresInARow;

  /** Polls in a row that failed because the service may need signing in again. */
  private int signInFailuresInARow;

  /** While Graph cannot be reached: since when, the tries since, and no poll before when. */
  private java.time.Instant outageSince;

  private int outageTries;
  private java.time.Instant notBefore;
  private volatile Duration every = Duration.ofSeconds(60);

  /**
   * The access token the account id was looked up with, and that id: one {@code /me} call per
   * token, not per poll. Kept in memory; only read and written under the lock.
   */
  private String accountToken;

  private String accountId;

  /** The id of the account of this poll, saved with the place. */
  private String roundAccount;

  /** Set when this poll found a different account; raised as the alarm after it works. */
  private String accountChange;

  /** Told when the account changes, to forget what it learnt of the old one; or null. */
  private volatile Runnable onAccountChange;

  DeltaPoller(TriggerHost<?> host, Spec spec) {
    this.host = host;
    this.spec = spec;
  }

  /** Runs {@code forget} when the service turns out to be signed in as a different account. */
  void onAccountChange(Runnable forget) {
    onAccountChange = forget;
  }

  /**
   * Polls on each tick of the engine's schedule, the first at once: the schedule counts from a last
   * run one interval ago, so the poll at start is a tick like the others, inside the engine's call
   * into the node, and what a tick throws the engine reports as the trigger failed. A restart after
   * a failure polls at once too; the engine's back-off between trigger restarts keeps that from
   * becoming a storm. After an enable the engine gives the next tick on the schedule's beat, so the
   * first poll comes one interval later.
   */
  void start() {
    int seconds = Math.max(MIN_INTERVAL_SECONDS, spec.intervalSeconds());
    every = Duration.ofSeconds(seconds);
    // A tick due at once from inside start() waits until start() has returned.
    registration.set(
        host.schedule().every(every, immediate ? host.now().minus(every) : null, run -> poll()));
  }

  /**
   * Stops polling: no tick polls any more, a wait between tries ends at once, and a poll under way
   * (a tick's or the one at start) is interrupted, which ends its Graph call; it then checks {@code
   * stopped} before its next page and saves and reports nothing more.
   */
  void stop() {
    stopped = true;
    stopping.countDown();
    // The poll first (it may wait for room in an emit), then the schedule. The engine has
    // closed the schedule before it stops a trigger, so this order is only a precaution.
    Thread t = polling;
    if (t != null && t != Thread.currentThread()) {
      t.interrupt();
    }
    Registration r = registration.getAndSet(null);
    if (r != null) {
      r.close();
    }
  }

  /** The thread of the poll under way (a tick's or the one at start), or null. */
  private volatile Thread polling;

  /**
   * One poll now, triggered by hand: the same poll, under the same lock, as a scheduled tick, so
   * the saved place moves (or stays, on a failure) exactly as it would for a tick. It runs at once,
   * also while waiting out an outage. Unlike a tick, a failure is thrown for the caller, never
   * reported as the trigger failing; the next tick deals with it as usual. A success ends an
   * outage.
   *
   * @throws AlreadyBeingTriggered if a poll is already running
   * @throws NodeError if the poll failed, or the payload is not null
   */
  void pollByHand(JsonNode payload) throws NodeError {
    if (payload != null) {
      throw new NodeError("This trigger takes no payload");
    }
    if (stopped) {
      throw new NodeError(
          "This trigger has stopped polling; it starts again by itself, or reset it");
    }
    if (!lock.tryLock()) {
      throw new AlreadyBeingTriggered();
    }
    try {
      skippedNow.clear();
      round();
      succeeded();
      reportAccountChange();
      reportSkips();
    } catch (GraphException e) {
      host.log().warn(e.describe() + " (triggered by hand)");
      throw new NodeError(e.describe(), e);
    } catch (ContextFull e) {
      String text = contextFullText(e);
      host.log().warn(text + " (triggered by hand)");
      raiseUnlessStale(text);
      throw new NodeError(text, e);
    } catch (Overloaded e) {
      busy(e);
      throw new NodeError("The server is busy: " + Why.of(e), e);
    } finally {
      lock.unlock();
    }
  }

  /**
   * One poll. Does nothing if the one before is still running, or while waiting out an outage.
   *
   * <p>A failure is one of three kinds ({@link #trouble}): Graph cannot be reached (never stops;
   * tries again with a back-off of up to {@link #MAX_OUTAGE_WAIT}, the outage's start and end in
   * the node log), the service needs signing in again (fails the trigger at once), or stuck at the
   * saved place (fails the trigger after {@link #MAX_FAILURES_IN_A_ROW} at the same place with the
   * same error). One item too large even for a page of one fails it at once: it can never pass.
   */
  void poll() {
    if (stopped) {
      return;
    }
    if (!lock.tryLock()) {
      host.log().debug("Poll skipped: the last poll is still running");
      return;
    }
    java.time.Instant began = host.now();
    polling = Thread.currentThread();
    try {
      if (stopped || notBefore != null && began.isBefore(notBefore)) {
        return;
      }
      skippedNow.clear();
      round();
      if (stopped) {
        return; // stopped part-way: the poll saved nothing after the stop
      }
      succeeded(); // clears the alarm
      reportAccountChange(); // and raises it again if this poll found a different account
      reportSkips(); // or skipped an item
    } catch (GraphException e) {
      if (!stopped) {
        failedUnlessStale(e.describe(), e, began);
      }
    } catch (NodeError e) {
      if (!stopped) { // a wait ended by stop ends the call too: not a failure of the trigger
        failedUnlessStale(Why.of(e), e, began);
      }
    } catch (ContextFull e) {
      contextFull(e);
    } catch (Overloaded e) {
      // Before TriggerDisabled: Overloaded is one. The flow or the memory is short, not stopped.
      if (!stopped) {
        busy(e);
      }
    } catch (TriggerDisabled e) {
      // A disabled trigger refuses; the place is kept and the poll goes on later.
    } finally {
      polling = null;
      lock.unlock();
    }
  }

  /**
   * The server refused a message: the flow is backed up or the memory short ({@link Overloaded}).
   * Like a full context: the alarm names it, the place stays where it was, nothing is counted
   * towards {@link #MAX_FAILURES_IN_A_ROW}, and the next poll tries again; the next poll that works
   * clears the alarm. Items the page already sent are remembered ({@link #sentPage}), so none is
   * sent twice.
   */
  private void busy(Overloaded e) {
    String text = busyText(e);
    host.log().warn(text);
    raiseUnlessStale(text);
  }

  static String busyText(Overloaded e) {
    return "The server is busy ("
        + Why.of(e)
        + "): the trigger's place stays where it was, and the next poll tries again";
  }

  /**
   * The place could not be saved: the node's context is full (ContextFull). Like unreachable storage:
   * the alarm names it, the poll ends with the place where it was, nothing is counted towards
   * {@link #MAX_FAILURES_IN_A_ROW}, and the next poll tries again; the next poll that works clears
   * the alarm. Items the page already sent are remembered in memory ({@link #sentPage}), so the
   * page read again sends none of them twice.
   */
  private void contextFull(ContextFull e) {
    String text = contextFullText(e);
    host.log().warn(text);
    raiseUnlessStale(text);
  }

  private String contextFullText(ContextFull e) {
    return "Context is full: the trigger's place could not be saved; it stays where it was, and"
        + " the next poll tries again (items already sent are not sent again while the node"
        + " runs). Free room in the context or raise modcron.context.memory. "
        + Why.of(e);
  }

  /** The alarm, unless the listener went stale meanwhile (its host then refuses). */
  private void raiseUnlessStale(String text) {
    try {
      host.alarm(text);
    } catch (TriggerDisabled stale) {
      // the new listener polls on
    }
  }

  /** What kind of failure this is; see {@link Trouble}. */
  static Trouble trouble(Exception e) {
    if (e instanceof com.modcron.node.NeedsSigningIn) {
      return Trouble.SIGN_IN; // typed by the engine: never signed in, signed out, refresh refused
    }
    if (e instanceof GraphException g) {
      if (g.status() == 429 || g.status() >= 500) {
        // Throttled, or any server error (500 included): a Graph incident, not this trigger's.
        return Trouble.UNREACHABLE;
      }
      return switch (g.status()) {
        // GraphClient has asked for a current token and tried once more before giving these.
        case 401, 403 -> Trouble.SIGN_IN;
        default -> Trouble.STUCK;
      };
    }
    if (e instanceof GraphClient.NotJson) {
      return Trouble.UNREACHABLE; // a captive portal or a proxy answered in Graph's place
    }
    if (e instanceof AnswerTooLarge) {
      return Trouble.STUCK;
    }
    String m = e.getMessage() == null ? "" : e.getMessage();
    if (m.startsWith("Graph could not be reached")
        || m.startsWith("Graph did not answer within")
        || m.startsWith("The call to Graph failed")) {
      return Trouble.UNREACHABLE;
    }
    // A token the server could not give for a reason that may pass (its refresh could not reach
    // the provider) is told by type, never by the engine's words.
    if (e instanceof TokenUnavailable) {
      return Trouble.UNREACHABLE;
    }
    return Trouble.STUCK;
  }

  /**
   * The service answered: the node's alarm is cleared (on every such poll: the engine decides what
   * is a change), and an outage, if there was one, is over.
   */
  private void reached() {
    host.clearAlarm();
    if (outageSince != null) {
      long minutes = Duration.between(outageSince, host.now()).toMinutes();
      host.log()
          .info(
              host.node().name()
                  + " reached Microsoft Graph again after "
                  + (minutes < 1
                      ? "less than a minute"
                      : minutes + " minute" + (minutes == 1 ? "" : "s")));
      notBefore = null; // the outage's back-off is over too
    }
    outageSince = null;
    outageTries = 0;
  }

  private void succeeded() {
    reached();
    notBefore = null;
    failedAt = null;
    failedWith = null;
    failuresInARow = 0;
    signInFailuresInARow = 0;
  }

  /**
   * As {@link #failed}; but if the listener went stale meanwhile (a reset or deploy, before its
   * stop), its host refuses the alarm or the failure with TriggerDisabled: nothing more to do.
   */
  private void failedUnlessStale(String error, Exception cause, java.time.Instant began) {
    try {
      failed(error, cause, began);
    } catch (TriggerDisabled stale) {
      // the new listener polls on
    }
  }

  private void failed(String error, Exception cause, java.time.Instant began) {
    Trouble trouble = trouble(cause);
    if (trouble != Trouble.UNREACHABLE) {
      reached(); // it answered, if with an error: the outage is over
    }
    if (trouble != Trouble.SIGN_IN) {
      signInFailuresInARow = 0;
    }
    switch (trouble) {
      case SIGN_IN -> signIn(error, cause);
      case UNREACHABLE -> unreachable(error, cause, began);
      case STUCK -> stuck(error, cause);
    }
  }

  /**
   * The service may need signing in again (a 401 or 403 with a current token, or the engine says it
   * is not signed in). The node's alarm is raised at once, saying so, with a warn line; a consent
   * still coming through or a sign-in made meanwhile heals it, and the next poll that works clears
   * the alarm. Only after {@link #MAX_FAILURES_IN_A_ROW} such polls in a row is the trigger
   * reported as failed. The count is kept in memory.
   */
  private void signIn(String error, Exception cause) {
    signInFailuresInARow++;
    // A 403 has two causes Graph does not tell apart; a 401 or a refused refresh has one.
    String why =
        cause instanceof GraphException g && g.status() == 403
            ? "Graph refused access ("
                + error
                + "): the service '"
                + spec.service()
                + "' may need signing in again, or the signed-in account has no rights to this"
                + " mailbox, calendar, folder or list"
            : cause instanceof com.modcron.node.NeedsSigningIn
                ? GraphClients.notSignedIn(spec.service())
                : "The service '" + spec.service() + "' may need signing in again: " + error;
    host.alarm(why);
    if (signInFailuresInARow < MAX_FAILURES_IN_A_ROW) {
      host.log()
          .warn(
              why
                  + " (poll "
                  + signInFailuresInARow
                  + " of "
                  + MAX_FAILURES_IN_A_ROW
                  + " in a row). Trying again at the next poll.");
      return;
    }
    String text =
        "Failed "
            + signInFailuresInARow
            + " polls in a row: "
            + why
            + (cause instanceof com.modcron.node.NeedsSigningIn ? "" : ".")
            + " Polling has stopped; sign in or fix the rights, then reset or deploy the node";
    host.log().error(text, cause);
    stop();
    host.fail(new IllegalStateException(text, cause));
  }

  /**
   * Graph cannot be reached: never stops. Tries again after 2, 4, 8 ... seconds, at most {@link
   * #MAX_OUTAGE_WAIT}, skipping the ticks in between; a warn line per try, one error line when the
   * outage begins. It does not count towards {@link #MAX_FAILURES_IN_A_ROW}.
   */
  private void unreachable(String error, Exception cause, java.time.Instant began) {
    outageTries++;
    boolean starting = outageSince == null;
    if (starting) {
      outageSince = began;
    }
    String text =
        host.node().name()
            + " has not reached Microsoft Graph since "
            + HOUR_MINUTE.format(outageSince)
            + " ("
            + error
            + "); still retrying";
    // Raised on every failed try, not only at the start: the engine ends the alarm when the node
    // is disabled while this poller (and its outage) carries on, so after an enable it comes back.
    host.alarm(text);
    if (starting) {
      host.log().error(text, cause);
    }
    long seconds = 1L << Math.min(outageTries, 20);
    Duration wait =
        seconds >= MAX_OUTAGE_WAIT.toSeconds() ? MAX_OUTAGE_WAIT : Duration.ofSeconds(seconds);
    // Ticks come every interval: a longer wait skips them until about its end.
    notBefore = wait.compareTo(every) > 0 ? began.plus(wait).minus(every.dividedBy(2)) : null;
    host.log()
        .warn(
            "Could not reach Microsoft Graph (try "
                + outageTries
                + ", next in about "
                + Math.max(wait.toSeconds(), every.toSeconds())
                + " s): "
                + error);
  }

  /**
   * Stuck at the saved place. Logged, and tried again at the next poll; but after {@link
   * #MAX_FAILURES_IN_A_ROW} failures in a row at the same saved place with the same error the
   * trigger is reported as failed and stops, so it never stays enabled and silent while trying for
   * ever. A success, another place or another error starts the count again. The count is kept in
   * memory: a reset or deploy starts from zero.
   */
  private void stuck(String error, Exception cause) {
    String place = place();
    String kind = sameness(cause, error);
    if (place.equals(failedAt) && kind.equals(failedWith)) {
      failuresInARow++;
    } else {
      failedAt = place;
      failedWith = kind;
      failuresInARow = 1;
    }
    if (failuresInARow < MAX_FAILURES_IN_A_ROW) {
      host.alarm(
          host.node().name()
              + " failed "
              + failuresInARow
              + (failuresInARow == 1 ? " poll" : " polls")
              + " in a row at the same place: "
              + error);
      host.log().warn(error + ". Trying again at the next poll.");
      return;
    }
    String text =
        error
            + ". The same error "
            + failuresInARow
            + " polls in a row at the same place in the changes ("
            + place
            + "), so the trigger stops; a reset or deploy starts it again";
    host.log().error(text, cause);
    stop();
    host.fail(new IllegalStateException(text, cause));
  }

  /**
   * What makes two failures "the same error": for a Graph answer its status and Graph's error code,
   * not the whole text, whose message may carry a per-request reference (an HTML gateway page, a
   * request id) and would never repeat exactly. Otherwise the text, which is the plugin's own.
   */
  static String sameness(Exception cause, String error) {
    if (cause instanceof GraphException g) {
      return g.status() + " " + (g.code() == null ? "" : g.code());
    }
    return cause.getClass().getName() + ": " + error;
  }

  /** The saved place, or the start path before there is one. */
  private String place() {
    try {
      JsonNode state = host.context(Context.Level.NODE).get(STATE_KEY);
      if (state != null && spec.source().equals(state.path("source").asString(""))) {
        String link = text(state.path("link"));
        if (link != null) {
          return link;
        }
      }
    } catch (RuntimeException e) {
      // The context could not be read: count it as the start.
    }
    return "first run at " + spec.startPath();
  }

  /** Items skipped in this poll (id: why), reported on the node's alarm after it. */
  private final Map<String, String> skippedNow = new java.util.LinkedHashMap<>();

  /**
   * An item is skipped for a permanent error about that item (it is gone, or names something that
   * is): a warn line now, and after the poll the node's alarm names it, so the skip can be found.
   */
  void skipped(String id, String why) {
    skippedNow.put(id, why);
    host.log().warn("Skipped the item " + id + ": " + why);
  }

  /** Raises the alarm naming the old and new account, if this poll found a different one. */
  private void reportAccountChange() {
    if (accountChange != null) {
      host.alarm(accountChange);
      accountChange = null;
    }
  }

  /**
   * The id of the account the service is signed in as now: Graph's {@code /me} id (the user's
   * object id, which stays when the address changes). Looked up once per access token, so a poll
   * costs no extra call until the token is renewed or the service is signed in again. A failure
   * here fails the poll like any other call (unreachable, signing in, stuck); the saved place is
   * then not used.
   */
  private String account(String token) throws GraphException, NodeError {
    if (!token.equals(accountToken)) {
      // Signed with exactly this token, never another (a 401 is tried once more with the same).
      JsonNode me =
          GraphClients.of(host, spec.service(), false, this::pause, () -> token)
              .get("/me", Map.of("$select", "id"));
      String id = text(me.path("id"));
      if (id == null || id.isBlank()) {
        throw new NodeError("Graph gave no id for the signed-in account (/me)");
      }
      accountId = id;
      accountToken = token;
    }
    return accountId;
  }

  /**
   * The saved place belongs to another account: it is dropped, with what goes with it, so this
   * poll starts afresh as a first run. One info line now; the alarm names both ids after the poll.
   */
  private void accountChanged(Context context, String before, String now) {
    context.delete(STATE_KEY);
    context.delete(PARTIAL_KEY);
    context.delete(DRAINED_KEY);
    sentPage = null;
    sentKeys = null;
    drainedUnsaved = null;
    Runnable forget = onAccountChange;
    if (forget != null) {
      forget.run();
    }
    String text =
        "The service '"
            + spec.service()
            + "' is now signed in as a different account ("
            + before
            + " \u2192 "
            + now
            + "): starting afresh";
    host.log().info(text);
    accountChange = text;
  }

  /** Raises the alarm naming the items skipped in this poll, if any. */
  private void reportSkips() {
    if (skippedNow.isEmpty()) {
      return;
    }
    String which =
        skippedNow.entrySet().stream()
            .map(e -> e.getKey() + ": " + e.getValue())
            .collect(java.util.stream.Collectors.joining("; "));
    host.alarm(
        host.node().name()
            + " skipped "
            + (skippedNow.size() == 1 ? "an item, " : skippedNow.size() + " items: ")
            + which
            + " (see the node log)");
    skippedNow.clear();
  }

  /**
   * The Graph client of this trigger. It waits between the tries of a throttled call with {@link
   * #pause}, which {@link #stop} ends, never with a sleep a stop cannot end.
   */
  GraphClient client() throws NodeError {
    RoundToken t = roundToken;
    if (t == null) {
      throw new NodeError("No poll is under way");
    }
    return GraphClients.of(host, spec.service(), false, this::pause, t);
  }

  /** The token of the poll under way, or null between polls. */
  private volatile RoundToken roundToken;

  /**
   * Thrown by {@link RoundToken} when the current token, asked for after a 401 or 403 part-way
   * through a poll, belongs to another account: the poll ends there, saving nothing more.
   */
  static final class AccountChangedInRound extends NodeError {
    private static final long serialVersionUID = 1L;

    AccountChangedInRound() {
      super("The service was signed in as a different account during the poll");
    }
  }

  /**
   * The one token every call of a poll is signed with: the token the account was checked with, so
   * a place is never read with another account's token. Only after Graph
   * refused it (401 or 403, {@link #invalidate}) is a current token asked for; if that is a
   * different token, its account is checked first, and a different account ends the poll ({@link
   * AccountChangedInRound}).
   */
  private final class RoundToken implements TokenSource {
    private final String service;
    private String token;
    private boolean renew;

    RoundToken(String service, String token) {
      this.service = service;
      this.token = token;
    }

    @Override
    public synchronized String accessToken() throws NodeError {
      if (renew) {
        renew = false;
        String current = GraphClients.tokens(host, service).accessToken();
        if (!current.equals(token)) {
          String id;
          try {
            id = account(current);
          } catch (GraphException e) {
            throw new NodeError(e.describe(), e);
          }
          if (!id.equals(roundAccount)) {
            throw new AccountChangedInRound();
          }
          token = current;
        }
      }
      return token;
    }

    @Override
    public synchronized void invalidate() {
      renew = true;
    }

    @Override
    public boolean mayRenewForAccessDenied() {
      return true;
    }
  }

  /**
   * Waits between the tries of a Graph call; a stop ends it at once.
   *
   * @throws InterruptedException if the trigger stops meanwhile (or already has)
   */
  private void pause(long millis) throws InterruptedException {
    if (stopping.await(millis, java.util.concurrent.TimeUnit.MILLISECONDS)) {
      throw new InterruptedException("The trigger is stopping");
    }
  }

  /**
   * One poll. If the service turns out to be signed in as a different account part-way through (a
   * new token after a 401 or 403), the poll ends there and one more is made at once, which finds
   * the new account and starts afresh.
   */
  private void round() throws GraphException, NodeError {
    try {
      try {
        roundOnce();
      } catch (AccountChangedInRound e) {
        host.log().debug(Why.of(e) + "; polling again as the new account");
        roundOnce();
      }
    } finally {
      roundToken = null;
    }
  }

  private void roundOnce() throws GraphException, NodeError {
    // Before any call that uses the saved place: is it this account's? The token read
    // here, which the account is checked with, signs every call of the poll (RoundToken).
    String service = GraphClients.name(spec.service());
    String token = GraphClients.tokens(host, service).accessToken(); // typed
    roundAccount = account(token);
    roundToken = new RoundToken(service, token);
    GraphClient g = client();
    Context context = host.context(Context.Level.NODE);
    JsonNode state = context.get(STATE_KEY);
    String savedAccount = state == null ? "" : state.path("account").asString("");
    if (state != null && savedAccount.isEmpty()) {
      // Saved before the account check existed: the place adopts the account seen now, quietly, and is kept; the
      // check guards every switch after this.
      ObjectNode adopted = ((ObjectNode) state).deepCopy();
      adopted.put("account", roundAccount);
      try {
        context.set(STATE_KEY, adopted);
      } catch (ContextFull e) {
        // Not saved now (the account id is a little more): the poll goes on with it, and the
        // place saved after the first page carries it.
        host.log()
            .debug("The account of the saved place could not be saved yet: " + Why.of(e));
      }
      state = adopted;
      host.log().debug("The saved place now belongs to the account " + roundAccount);
    } else if (state != null && !roundAccount.equals(savedAccount)) {
      accountChanged(context, savedAccount, roundAccount);
      state = null;
    }
    String url;
    Map<String, String> query = null;
    boolean silent;
    boolean firstRun;
    java.time.Instant caughtUpAt = null;
    String startedAt;
    boolean expired =
        state != null
            && spec.maxAge() != null
            && java.time.Instant.parse(state.path("startedAt").asString("1970-01-01T00:00:00Z"))
                .plus(spec.maxAge())
                .isBefore(host.now());
    pageSize = pageSize(spec.headers());
    if (expired) {
      host.log().info("The saved place is old enough to be renewed; starting a new window quietly");
      if (spec.source().equals(state.path("source").asString("")) && !drain(g, context, state)) {
        return; // stopped
      }
    }
    if (state == null || expired || !spec.source().equals(state.path("source").asString(""))) {
      url = spec.startPath();
      query = spec.startQuery().get();
      silent = expired || !spec.emitExisting();
      startedAt = host.now().toString();
      firstRun = true;
      host.log().info("first run: " + spec.kind(silent));
    } else {
      startedAt = state.path("startedAt").asString(host.now().toString());
      url = state.path("link").asString();
      silent = state.path("silent").asBoolean(false);
      firstRun = state.path("firstRun").asBoolean(false);
      caughtUpAt = instant(state.path("caughtUpAt"));
    }
    // When this poll began: what the delta link at its end is up to date to. Not taken per page,
    // so a poll of many pages or long waits does not claim more than it has seen.
    java.time.Instant roundStart = host.now();
    int pages = 0;
    boolean restarted = false;
    Set<String> seenLinks = new LinkedHashSet<>();
    while (!stopped) {
      JsonNode page;
      try {
        page = page(g, url, query);
      } catch (GraphException e) {
        if (e.status() == 410 && !restarted) {
          // The saved place has expired: start again as a first run.
          restarted = true;
          // The saved place (and its caughtUpAt) stays until the first page of the new start has
          // been saved over it: if that fails, the next poll gets the 410 again and retries.
          url = spec.startPath();
          roundStart = host.now();
          startedAt = host.now().toString();
          firstRun = true;
          pages = 0;
          if (spec.catchUpQuery() != null && caughtUpAt != null) {
            // Catch up from the last time we were up to date, and emit: that is the gap. A minute
            // earlier, because the clock of the service is not ours.
            java.time.Instant from =
                caughtUpAt.minus(CLOCK_SKEW).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
            host.log().warn("The saved place expired (410 Gone); catching up from " + from);
            query = spec.catchUpQuery().apply(from);
            silent = false;
          } else {
            host.log()
                .warn("The saved place in the changes has expired (410 Gone); starting again");
            query = spec.startQuery().get();
            silent = !spec.emitExisting();
            caughtUpAt = null;
            host.log().info("first run: " + spec.kind(silent));
          }
          continue;
        }
        throw e;
      }
      if (stopped) {
        return;
      }
      query = null;
      pages++;
      JsonNode value = page.path("value");
      if (value.isArray() && !silent) {
        emitPage(context, url, value);
      }
      String next = text(page.path("@odata.nextLink"));
      String delta = text(page.path("@odata.deltaLink"));
      if (next != null) {
        if (!seenLinks.add(next)) {
          throw new NodeError("Graph keeps giving the same next link");
        }
        save(context, next, silent, firstRun, startedAt, caughtUpAt);
        url = next;
        if (firstRun && pages % LOG_EVERY_PAGES == 0) {
          host.log().info("first run: page " + pages);
        }
      } else if (delta != null) {
        caughtUpAt = roundStart;
        save(context, delta, false, false, startedAt, caughtUpAt);
        if (!firstRun && context.get(DRAINED_KEY) != null) {
          context.delete(DRAINED_KEY); // the new window has been polled past the switch
          drainedUnsaved = null;
        }
        if (firstRun) {
          host.log().info("first run: caught up; watching for changes");
        }
        return;
      } else {
        throw new NodeError("Graph's answer has neither a next link nor a delta link");
      }
    }
  }

  /**
   * Before a window is renewed: reads the old saved place to its delta link and emits what is
   * waiting there (the changes since the last poll), as an ordinary poll would, so the renewal,
   * whose first run is quiet, does not drop them. Saves after each page with the old start time, so
   * if this fails the next poll goes on draining. A 410 on the old place means there is nothing
   * left to read: logged, and the renewal goes on.
   *
   * @return false if the poller stopped meanwhile
   */
  private boolean drain(GraphClient g, Context context, JsonNode state)
      throws GraphException, NodeError {
    String url = text(state.path("link"));
    if (url == null || url.isEmpty()) {
      return true;
    }
    String startedAt = state.path("startedAt").asString();
    boolean silent = state.path("silent").asBoolean(false);
    boolean firstRun = state.path("firstRun").asBoolean(false);
    java.time.Instant caughtUpAt = instant(state.path("caughtUpAt"));
    java.time.Instant roundStart = host.now();
    Set<String> seenLinks = new LinkedHashSet<>();
    while (!stopped) {
      JsonNode page;
      try {
        page = page(g, url, null);
      } catch (GraphException e) {
        if (e.status() == 410) {
          host.log()
              .warn(
                  "The old window expired (410 Gone) before the changes waiting in it were read"
                      + (caughtUpAt == null
                          ? ""
                          : "; changes since " + caughtUpAt + " may be lost"));
          return true;
        }
        throw e;
      }
      if (stopped) {
        return false;
      }
      JsonNode value = page.path("value");
      if (value.isArray() && !silent) {
        draining = new LinkedHashSet<>();
        try {
          emitPage(context, url, value);
        } finally {
          rememberDrained(context, draining);
          draining = null;
        }
      }
      String next = text(page.path("@odata.nextLink"));
      String delta = text(page.path("@odata.deltaLink"));
      if (next != null) {
        if (!seenLinks.add(next)) {
          throw new NodeError("Graph keeps giving the same next link");
        }
        save(context, next, silent, firstRun, startedAt, caughtUpAt);
        url = next;
      } else if (delta != null) {
        save(context, delta, false, false, startedAt, roundStart);
        return true;
      } else {
        throw new NodeError("Graph's answer has neither a next link nor a delta link");
      }
    }
    return false;
  }

  /** Marks an item read by {@link GraphClient#skim}: too large to be read whole. */
  static final String TOO_LARGE = "@modcron.tooLarge";

  /** Items per page asked for in this poll; halved when a page is too large to read. */
  private int pageSize;

  /**
   * One page. If it is larger than the client reads, the same page is asked for again with half as
   * many items ({@code Prefer: odata.maxpagesize}), down to one, for the rest of the poll; the
   * saved place is the same link, so nothing is skipped. If even one item is too large, it can
   * never be read: that page is read once more as a stream for the item's id and the links only
   * ({@link GraphClient#skim}), the item is skipped visibly (a warn line, and the node's alarm
   * names it after the poll), and the poll goes on past it, as Gmail In does with a mail too
   * large.
   */
  private JsonNode page(GraphClient g, String url, Map<String, String> query)
      throws GraphException, NodeError {
    while (true) {
      try {
        return g.call("GET", url, query, headers(), null);
      } catch (AnswerTooLarge e) {
        if (pageSize <= 1) {
          JsonNode skimmed = g.skim(url, query, headers());
          int n = skimmed.path("value").size();
          if (n > 1) {
            // maxpagesize is a hint (drive delta sizes its own pages): which of these is too large
            // cannot be told, and skipping them all would lose the rest. Stuck: the place stays.
            throw new NodeError(
                Why.of(e)
                    + ", and Graph gave "
                    + n
                    + " items although asked for one at a time, so the one that is too large"
                    + " cannot be skipped alone");
          }
          // The item goes through the page as usual, marked: judged like any item, a removal
          // sent as one (it is all a removal carries), anything else skipped visibly (emitPage).
          ObjectNode out = (ObjectNode) skimmed.deepCopy();
          for (JsonNode item : out.path("value")) {
            ((ObjectNode) item).put(TOO_LARGE, true);
          }
          return out;
        }
        pageSize = Math.max(1, pageSize / 2);
        host.log()
            .warn(
                Why.of(e)
                    + "; asking for the same page again, "
                    + pageSize
                    + (pageSize == 1 ? " item" : " items")
                    + " at a time");
      }
    }
  }

  /** The spec's headers, with the page size of this poll. */
  private Map<String, String> headers() {
    Map<String, String> h = spec.headers();
    if (h == null || pageSize <= 0 || pageSize == pageSize(h)) {
      return h;
    }
    Map<String, String> copy = new java.util.LinkedHashMap<>(h);
    copy.computeIfPresent(
        "Prefer", (k, v) -> MAX_PAGE_SIZE.matcher(v).replaceAll("odata.maxpagesize=" + pageSize));
    return copy;
  }

  /** The page size the headers ask for, or 0 if they do not say. */
  static int pageSize(Map<String, String> headers) {
    String prefer = headers == null ? null : headers.get("Prefer");
    if (prefer == null) {
      return 0;
    }
    java.util.regex.Matcher m = MAX_PAGE_SIZE.matcher(prefer);
    return m.find() ? Integer.parseInt(m.group(1)) : 0;
  }

  private void save(
      Context context,
      String link,
      boolean silent,
      boolean firstRun,
      String startedAt,
      java.time.Instant caughtUpAt) {
    ObjectNode s = Support.F.objectNode();
    s.put("source", spec.source());
    s.put("account", roundAccount);
    s.put("link", link);
    s.put("silent", silent);
    s.put("firstRun", firstRun);
    if (caughtUpAt != null) {
      s.put("caughtUpAt", caughtUpAt.toString());
    }
    s.put("startedAt", startedAt);
    context.set(STATE_KEY, s);
    sentPage = null; // the place has moved: nothing is read again
    sentKeys = null;
    if (context.get(PARTIAL_KEY) != null) {
      context.delete(PARTIAL_KEY); // the place has moved past the page that was cut short
    }
  }

  /**
   * Emits the wanted items of a page. All items are judged before the first is emitted, so a judge
   * that has to ask Graph and fails leaves the page unsent, to be read again from the same place.
   *
   * <p>If the trigger is disabled part-way through the page (the engine refuses the emit), the
   * items already sent are noted in the node context ({@link #PARTIAL_KEY}) before the refusal goes
   * on; the place has not moved, so after the enable the page is read again and those items are
   * skipped, not sent twice.
   */
  private void emitPage(Context context, String page, JsonNode items)
      throws GraphException, NodeError {
    java.util.List<JsonNode> wanted = new java.util.ArrayList<>();
    for (JsonNode item : items) {
      boolean removed = item.has("@removed");
      boolean accepted = spec.accept().test(item); // a judge sees removals too (Files In's folder)
      if (removed ? spec.emitDeletions() : accepted) {
        wanted.add(item);
      }
    }
    Set<String> sent = new LinkedHashSet<>();
    Set<String> drained = null;
    JsonNode d = draining == null ? context.get(DRAINED_KEY) : null;
    if (d != null) {
      drained = new java.util.HashSet<>();
      for (JsonNode k : d.path("keys")) {
        drained.add(k.asString(""));
      }
    }
    JsonNode partial = context.get(PARTIAL_KEY);
    if (partial != null && page.equals(partial.path("page").asString(""))) {
      for (JsonNode k : partial.path("sent")) {
        sent.add(k.asString(""));
      }
    }
    // Versions sent from this page while its place was not saved (the context was full): by
    // version, not id, so an item changed meanwhile is sent again.
    Set<String> versions = new LinkedHashSet<>();
    if (sentKeys != null && page.equals(sentPage)) {
      versions.addAll(sentKeys);
    }
    for (JsonNode item : wanted) {
      if (item.has(TOO_LARGE)) {
        if (!item.has("@removed")) {
          skipped(
              item.path("id").asString("(no id)"),
              "larger than "
                  + GraphClient.MAX_ANSWER_BYTES / (1024 * 1024)
                  + " MB, the most Graph's answer may be (for Mail In, Fields without body would"
                  + " read it)");
          continue;
        }
        item = ((ObjectNode) item).deepCopy();
        ((ObjectNode) item).remove(TOO_LARGE); // a removal is only its id: sent as it is
      }
      String key = itemKey(item);
      if (sent.contains(key)) {
        continue; // sent before the trigger was disabled part-way through this page
      }
      if (versions.contains(versionKey(item))) {
        continue; // sent, and the place not saved (the context was full)
      }
      if (drained != null && drained.contains(versionKey(item))) {
        host.log()
            .debug("Not sent again: " + versionKey(item) + " was sent when the window was renewed");
        continue;
      }
      try {
        emit(item);
      } catch (TriggerDisabled e) {
        sentPage = page;
        sentKeys = versions;
        if (!sent.isEmpty()) {
          ObjectNode p = Support.F.objectNode();
          p.put("page", page);
          var keys = p.putArray("sent");
          sent.forEach(keys::add);
          try {
            context.set(PARTIAL_KEY, p);
          } catch (ContextFull full) {
            // The note is refused: the memory above holds it, and the stale refusal goes on.
          }
        }
        throw e;
      }
      sent.add(key);
      versions.add(versionKey(item));
      if (draining != null) {
        draining.add(versionKey(item));
      }
    }
    // Kept in memory until the place moves past this page: if saving the place is refused (the
    // context is full), the page is read again and none of these is sent twice.
    sentPage = page;
    sentKeys = versions;
  }

  /** The page last sent and the keys of the items sent from it, until the place moves past it. */
  private String sentPage;

  private Set<String> sentKeys;

  /** Changes a drain sent whose note in {@link #DRAINED_KEY} was refused (context full). */
  private Set<String> drainedUnsaved;

  /** Adds the changes a drain sent to {@link #DRAINED_KEY}, at most {@link #MAX_DRAINED}. */
  private void rememberDrained(Context context, Set<String> keys) {
    if (keys.isEmpty() && drainedUnsaved == null) {
      return;
    }
    Set<String> all = new LinkedHashSet<>();
    JsonNode old = context.get(DRAINED_KEY);
    if (old != null) {
      old.path("keys").forEach(k -> all.add(k.asString("")));
    }
    if (drainedUnsaved != null) {
      all.addAll(drainedUnsaved);
    }
    all.addAll(keys);
    ObjectNode d = Support.F.objectNode();
    var arr = d.putArray("keys");
    all.stream().skip(Math.max(0, all.size() - MAX_DRAINED)).forEach(arr::add);
    try {
      context.set(DRAINED_KEY, d);
      drainedUnsaved = null;
    } catch (ContextFull e) {
      drainedUnsaved = all; // kept in memory, written with the next page
      throw e;
    }
  }

  /** One version of a change: the item's id and its lastModifiedDateTime (and whether removed). */
  static String versionKey(JsonNode item) {
    return itemKey(item) + "@" + item.path("lastModifiedDateTime").asString("");
  }

  /** What tells one change of a page from another: the item's id, and whether it was removed. */
  static String itemKey(JsonNode item) {
    String id = item.path("id").asString("");
    if (id.isEmpty()) {
      id = "#" + item.toString().hashCode();
    }
    return item.has("@removed") ? id + " removed" : id;
  }

  private void emit(JsonNode item) {
    boolean removed = item.has("@removed");
    Message m = host.newMessage(item);
    if (removed) {
      m = m.withTags(Set.of("deleted"));
    }
    host.emit("out", m);
  }

  private static java.time.Instant instant(JsonNode n) {
    try {
      return n != null && n.isString() ? java.time.Instant.parse(n.asString()) : null;
    } catch (java.time.format.DateTimeParseException e) {
      return null;
    }
  }

  private static String text(JsonNode n) {
    return n != null && n.isString() ? n.asString() : null;
  }
}
