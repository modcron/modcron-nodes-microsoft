// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.NodeError;
import com.modcron.node.NodeType;
import com.modcron.node.Problem;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.Triggerable;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

@NodeType(
    id = "ms-mail-in",
    takesOutsideInput = true,
    name = "Microsoft Mail In",
    category = "triggers",
    icon = "mail-opened",
    description =
        "Watches a mail folder through Microsoft Graph and sends one message into the flow for each"
            + " mail that arrives or changes (a delta query, so it can poll often). The payload is"
            + " the Graph message. With 'Emit deletions' on, a mail that is deleted or moved out of"
            + " the folder also leaves, with the tag deleted and only its id in the payload. The"
            + " place in the changes is kept in the node context, so nothing is missed or repeated"
            + " across restarts. The first time it runs it starts from now (sends nothing for the"
            + " mail already there), looks back (sends the mail received in the last N hours, at"
            + " most 5,000) or emits all the mail in the folder, as set; from now and look back ask"
            + " Graph only for recent mail, so they reach the place in the changes quickly even in"
            + " a very large folder, while emit existing reads the whole folder. If Graph says the"
            + " saved place has expired (410 Gone) it catches up from a minute before the last time"
            + " it was up to date (with from now and look back; a few mails may be sent twice), and"
            + " with emit existing it starts again. A page over 10 MB is asked for again in smaller"
            + " pages; a single mail over 10 MB is skipped, named on the node's alarm (set Fields"
            + " without body to get it). Throttling (429) is waited out."
            + DeltaPoller.FAILURES_HELP
            + DeltaPoller.ACCOUNT_HELP
            + " Can be triggered by hand: runs one poll now, through the same path as a scheduled"
            + " poll; it takes no payload.")
public class MsMailIn implements TriggerNode<MsMailIn.Config>, Triggerable<MsMailIn.Config> {

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "microsoft-365",
              required = true,
              help = Help.SERVICE)
          String service,
      @Field(
              label = "Mailbox",
              kind = FieldKind.TEXT,
              defaultValue = "\"me\"",
              help = "Whose mailbox: me, or a user id or address the account may use.")
          String mailbox,
      @Field(
              label = "Folder",
              kind = FieldKind.TEXT,
              defaultValue = "\"inbox\"",
              help =
                  "The folder to watch: inbox, drafts, sentitems, deleteditems, archive, junkemail"
                      + " or a folder id.")
          String folder,
      @Field(
              label = "Poll every (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "60",
              help = "How often to ask Graph for changes. At least 5.")
          Integer intervalSeconds,
      @Field(
              label = "First run",
              kind = FieldKind.SELECT,
              options = {"from-now", "look-back", "emit-existing"},
              defaultValue = "\"from-now\"",
              help =
                  "What to do the first time, after the saved place expires, and when the service"
                      + " is signed in as a different account (starting afresh): from-now sends"
                      + " nothing for the mail already there; look-back sends the mail received in"
                      + " the last N hours (see Look back); emit-existing sends all of it, which"
                      + " takes long in a very large folder (Graph is read 50 mails at a time)."
                      + " After a switch of account, from-now skips what happened in between;"
                      + " look-back sends the last N hours of the new account's mail; emit-existing"
                      + " sends all of the folder again.")
          String firstRun,
      @Field(
              label = "Emit deletions",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "Also send a message for each mail removed from the folder (tag deleted).")
          Boolean emitDeletions,
      @Field(
              label = "Fields",
              kind = FieldKind.TEXT,
              help =
                  "Optional. Comma-separated Graph fields to fetch, for example"
                      + " id,subject,from,receivedDateTime,bodyPreview. Leave empty for the usual"
                      + " set.")
          String select,
      @Field(
              label = "Look back (hours)",
              kind = FieldKind.NUMBER,
              defaultValue = "72",
              showWhen = "firstRun=look-back",
              help =
                  "How many hours back to send mail from, counted from the first run. Fractions are"
                      + " allowed (0.5 is half an hour). Graph returns at most 5,000 mails for"
                      + " such a query, so a longer look-back in a busy mailbox is cut short.")
          Double lookBackHours) {

    /** A config without the look-back (as before it was added). */
    public Config(
        String service,
        String mailbox,
        String folder,
        Integer intervalSeconds,
        String firstRun,
        Boolean emitDeletions,
        String select) {
      this(service, mailbox, folder, intervalSeconds, firstRun, emitDeletions, select, null);
    }
  }

  static final String FROM_NOW = "from-now";
  static final String LOOK_BACK = "look-back";
  static final String EMIT_EXISTING = "emit-existing";
  static final double DEFAULT_LOOK_BACK_HOURS = 72;

  private DeltaPoller poller;

  @Override
  public void start(TriggerHost<Config> host) {
    Config c = host.config();
    String user = user(c.mailbox());
    String folder = Support.blank(c.folder()) ? "inbox" : c.folder().strip();
    String path = user + "/mailFolders/" + Support.enc(folder) + "/messages/delta";
    Map<String, String> query = new LinkedHashMap<>();
    if (!Support.blank(c.select())) {
      query.put("$select", c.select().strip());
    }
    Map<String, String> headers = Map.of("Prefer", "odata.maxpagesize=50");
    // The source does not hold the time: it names what is polled, and must stay the same.
    String source = "mail:" + path + "?" + query;
    String mode = c.firstRun() == null ? FROM_NOW : c.firstRun();
    double hours =
        Math.min(
            c.lookBackHours() == null ? DEFAULT_LOOK_BACK_HOURS : c.lookBackHours(),
            24.0 * 365 * 100); // a century is far enough, and keeps the date in range
    // Called once at the start of each first run (and again at a 410), so the time is fixed
    // for that whole run, however many pages it takes.
    java.util.function.Supplier<Map<String, String>> startQuery =
        () -> {
          Instant since =
              switch (mode) {
                case EMIT_EXISTING -> null;
                case LOOK_BACK -> host.now().minusMillis(Math.round(hours * 3_600_000));
                default -> host.now();
              };
          return since == null ? new LinkedHashMap<>(query) : filtered(query, since);
        };
    poller =
        new DeltaPoller(
            host,
            new DeltaPoller.Spec(
                c.service(),
                c.intervalSeconds() == null ? 60 : c.intervalSeconds(),
                EMIT_EXISTING.equals(mode) || LOOK_BACK.equals(mode),
                Boolean.TRUE.equals(c.emitDeletions()),
                source,
                path,
                startQuery,
                headers,
                item -> true,
                null,
                LOOK_BACK.equals(mode) ? "looking back " + number(hours) + " h" : null,
                EMIT_EXISTING.equals(mode) ? null : since -> filtered(query, since)));
    poller.start();
  }

  /** One poll now, as a scheduled one; see {@link DeltaPoller#pollByHand}. */
  @Override
  public void trigger(TriggerHost<Config> host, JsonNode payload) throws NodeError {
    DeltaPoller p = poller;
    if (p == null) {
      throw new NodeError("This trigger is not polling");
    }
    p.pollByHand(payload);
  }

  @Override
  public void stop(TriggerHost<Config> host) {
    if (poller != null) {
      poller.stop();
      poller = null;
    }
  }

  private static Map<String, String> filtered(Map<String, String> query, Instant since) {
    Map<String, String> q = new LinkedHashMap<>(query);
    q.put("$filter", "receivedDateTime ge " + since.truncatedTo(ChronoUnit.SECONDS));
    return q;
  }

  /** 72 for 72.0, 0.5 for 0.5. */
  static String number(double n) {
    return new java.math.BigDecimal(n)
        .setScale(3, java.math.RoundingMode.HALF_UP)
        .stripTrailingZeros()
        .toPlainString();
  }

  static String user(String mailbox) {
    return Support.blank(mailbox) || mailbox.strip().equalsIgnoreCase("me")
        ? "/me"
        : "/users/" + Support.enc(mailbox.strip());
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    Support.checkService(c.service(), draft, problems);
    if (c.intervalSeconds() != null && c.intervalSeconds() < DeltaPoller.MIN_INTERVAL_SECONDS) {
      problems.add(Problem.error("intervalSeconds", "The shortest interval is 5 seconds."));
    }
    if (c.firstRun() != null
        && !List.of(FROM_NOW, LOOK_BACK, EMIT_EXISTING).contains(c.firstRun())) {
      problems.add(Problem.error("firstRun", "Choose from-now, look-back or emit-existing."));
    }
    if (LOOK_BACK.equals(c.firstRun())) {
      Double h = c.lookBackHours();
      if (h == null) {
        problems.add(Problem.error("lookBackHours", "Say how many hours to look back."));
      } else if (!(h > 0) || Double.isInfinite(h)) {
        problems.add(Problem.error("lookBackHours", "The hours to look back must be above 0."));
      }
    }
    return problems;
  }
}
