// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.Context;
import com.modcron.node.ContextFull;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * How many files of a Modcron message were added to a draft, kept in node context between two files.
 * The node may wait there (when Graph answers 429), and a stop, a deploy or a plugin update that falls in
 * the wait puts the message back into the inbox: the node handles it again from the start. It then
 * finds this and refuses in words, instead of adding the first files a second time.
 *
 * <p>Kept by message id. A message has a new id each time it is delivered to a node, so what is
 * found here always belongs to the same delivery: a message sent again on purpose finds nothing.
 *
 * <p>After a stop, a deploy or a plugin update the count is exact. After a killed server or a crash
 * it can be too low: it holds what was done before the request under way, and context is saved only
 * from time to time.
 */
final class AddedSoFar {
  private AddedSoFar() {}

  /** The node context key, before the message id. */
  static final String KEY = "added:";

  /** How long it is kept for a message that did not come back (a reset, a hard shutdown). */
  static final Duration KEPT = Duration.ofDays(7);

  /**
   * Refuses a message whose files were added in part before the node was stopped; what was kept is
   * let go, as the message leaves by the error output.
   */
  static void refuseIfCut(NodeHost<?> host, Message in) throws NodeError {
    JsonNode kept = host.context(Context.Level.NODE).get(KEY + in.id());
    if (kept == null) {
      return;
    }
    forget(host, in);
    int done = kept.path("done").asInt();
    int total = kept.path("total").asInt();
    throw new NodeError(
        soFar(kept)
            + (total - done == 1
                ? ". File " + say(total) + " was not added"
                : ". Files " + say(done + 1) + upTo(done + 1, total) + say(total) + " were not added")
            // the check comes before the instruction: whoever stops reading there must have seen it
            + ", and nothing was added again. If the server was killed or the node crashed, more may have been"
            + " added than counted: look at the draft first. To complete it, add only the rest of the files.");
  }

  /** What was done of a message before its node was stopped. */
  private static String soFar(JsonNode kept) {
    int done = kept.path("done").asInt();
    return "The node was stopped or changed, or it crashed, while it added files to the draft: "
        + say(done)
        + " of "
        + say(kept.path("total").asInt())
        + (done == 1 ? " files was added" : " files were added");
  }

  /** Between the first and the last of a range: "3 and 4", "3 to 5". */
  static String upTo(int first, int last) {
    return last - first == 1 ? " and " : " to ";
  }

  /** A number as people read it: 12,000. */
  private static String say(int n) {
    return String.format(Locale.US, "%,d", n);
  }

  /**
   * Writes what was done to the node log, when the handler ends without a result or an error of its
   * own: a stop that came during a request sends the message to the error output in the engine's
   * words, which cannot say it.
   */
  static void log(NodeHost<?> host, Message in) {
    JsonNode kept = host.context(Context.Level.NODE).get(KEY + in.id());
    if (kept != null) {
      host.log().warn(soFar(kept) + " so far");
    }
  }

  /**
   * Keeps what has been added, when more is to follow. A full context does not fail the message, half
   * of which is done: the node goes on, and only a stop before the last request would then add
   * them again from the start.
   */
  static void keep(NodeHost<?> host, Message in, int done, int total) {
    ObjectNode kept = GraphClient.object();
    // a number: a later value must not be larger than the first, or a full context could refuse it
    kept.put("at", host.now().toEpochMilli());
    kept.put("done", done);
    kept.put("total", total);
    Context node = host.context(Context.Level.NODE);
    forgetOld(host, node);
    try {
      node.set(KEY + in.id(), kept);
    } catch (ContextFull e) {
      host.log()
          .warn(
              "Context is full: that "
                  + say(done)
                  + " of "
                  + say(total)
                  + " files were added"
                  + " could not be remembered. If this node is stopped or changed before the last"
                  + " file is added, all of them are added again. Free room in the context or raise"
                  + " modcron.context.memory. "
                  + e.getMessage());
    }
  }

  static void forget(NodeHost<?> host, Message in) {
    host.context(Context.Level.NODE).delete(KEY + in.id());
  }

  /**
   * Lets go of what belongs to messages that did not come back. Not as the node starts: after a long
   * stop a message that still waits in the inbox would lose it just before it is handled again.
   */
  private static void forgetOld(NodeHost<?> host, Context node) {
    Instant before = host.now().minus(KEPT);
    for (String k : node.keys()) {
      if (k.startsWith(KEY) && isBefore(node.get(k), before)) {
        node.delete(k);
      }
    }
  }

  private static boolean isBefore(JsonNode kept, Instant before) {
    return kept != null && kept.path("at").asLong(0) < before.toEpochMilli();
  }
}
