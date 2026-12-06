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
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

@NodeType(
    id = "ms-calendar-in",
    name = "Microsoft Calendar In",
    category = "triggers",
    icon = "calendar-bolt",
    description =
        "Watches a calendar through Microsoft Graph and sends one message into the flow for each"
            + " event that is created or changed in a window of time (a delta query on the calendar"
            + " view, so repeating events appear as their occurrences). The payload is the Graph"
            + " event. With 'Emit deletions' on, a deleted or cancelled event also leaves, with the"
            + " tag deleted and only its id in the payload. The window runs from some days before"
            + " to some days after the time the trigger first ran; Graph fixes it for the saved"
            + " place, so the trigger moves the window on by itself when less than a day of it is"
            + " left: it first sends the changes waiting in the old window, then reads the new one"
            + " quietly. The place in the changes is kept in the node context, so nothing is missed"
            + " or repeated across restarts. The first run emits the events already in the window"
            + " or starts from now, as set; if Graph says the saved place has expired (410 Gone) it"
            + " starts again the same way. Throttling (429) is waited out."
            + DeltaPoller.FAILURES_HELP
            + DeltaPoller.ACCOUNT_HELP
            + " Can be triggered by hand: runs one poll now, through the same path as a scheduled"
            + " poll; it takes no payload.")
public class MsCalendarIn
    implements TriggerNode<MsCalendarIn.Config>, Triggerable<MsCalendarIn.Config> {

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "microsoft-365",
              required = true,
              help = Help.SERVICE)
          String service,
      @Field(
              label = "Calendar owner",
              kind = FieldKind.TEXT,
              defaultValue = "\"me\"",
              help = "Whose calendar: me, or a user id or address the account may use.")
          String owner,
      @Field(
              label = "Calendar",
              kind = FieldKind.TEXT,
              help = "A calendar id. Leave empty for the main calendar.")
          String calendar,
      @Field(
              label = "Days before",
              kind = FieldKind.NUMBER,
              defaultValue = "1",
              help = "How many days before now the window starts.")
          Integer daysBefore,
      @Field(
              label = "Days after",
              kind = FieldKind.NUMBER,
              defaultValue = "90",
              help = "How many days after now the window ends.")
          Integer daysAfter,
      @Field(
              label = "Poll every (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "60",
              help = "How often to ask Graph for changes. At least 5.")
          Integer intervalSeconds,
      @Field(
              label = "First run",
              kind = FieldKind.SELECT,
              options = {"from-now", "emit-existing"},
              defaultValue = "\"from-now\"",
              help =
                  "What to do the first time, after the saved place expires, and when the service"
                      + " is signed in as a different account (starting afresh): from-now sends"
                      + " nothing for the events already there; emit-existing sends all of them."
                      + " After a switch of account, from-now skips what happened in between;"
                      + " emit-existing sends all of the new account's events again.")
          String firstRun,
      @Field(
              label = "Emit deletions",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "Also send a message for each event removed (tag deleted).")
          Boolean emitDeletions) {}

  private static final DateTimeFormatter ISO =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

  private DeltaPoller poller;

  @Override
  public void start(TriggerHost<Config> host) {
    Config c = host.config();
    String user = MsMailIn.user(c.owner());
    String path =
        user
            + (Support.blank(c.calendar())
                ? "/calendarView/delta"
                : "/calendars/" + Support.enc(c.calendar().strip()) + "/calendarView/delta");
    int before = c.daysBefore() == null ? 1 : Math.max(0, c.daysBefore());
    int after = c.daysAfter() == null ? 90 : Math.max(1, c.daysAfter());
    // The window is fixed in the saved place, so it is made again when a day or less is left.
    java.util.function.Supplier<Map<String, String>> window =
        () -> {
          Instant now = host.now();
          Map<String, String> query = new LinkedHashMap<>();
          query.put("startDateTime", ISO.format(now.minus(before, ChronoUnit.DAYS)));
          query.put("endDateTime", ISO.format(now.plus(after, ChronoUnit.DAYS)));
          return query;
        };
    poller =
        new DeltaPoller(
            host,
            new DeltaPoller.Spec(
                c.service(),
                c.intervalSeconds() == null ? 60 : c.intervalSeconds(),
                "emit-existing".equals(c.firstRun()),
                Boolean.TRUE.equals(c.emitDeletions()),
                "calendar:" + path + ":" + before + ":" + after,
                path,
                window,
                Map.of("Prefer", "odata.maxpagesize=50"),
                item -> true,
                Duration.ofDays(Math.max(1, after - 1))));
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

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    Support.checkService(c.service(), draft, problems);
    if (c.intervalSeconds() != null && c.intervalSeconds() < DeltaPoller.MIN_INTERVAL_SECONDS) {
      problems.add(Problem.error("intervalSeconds", "The shortest interval is 5 seconds."));
    }
    if (c.daysBefore() != null && c.daysBefore() < 0) {
      problems.add(Problem.error("daysBefore", "Days before is 0 or more."));
    }
    if (c.daysAfter() != null && c.daysAfter() < 1) {
      problems.add(Problem.error("daysAfter", "Days after is at least 1."));
    }
    if (c.firstRun() != null && !List.of("from-now", "emit-existing").contains(c.firstRun())) {
      problems.add(Problem.error("firstRun", "Choose from-now or emit-existing."));
    }
    return problems;
  }
}
