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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

@NodeType(
    id = "ms-contacts-in",
    name = "Microsoft Contacts In",
    category = "triggers",
    icon = "address-book",
    description =
        "Watches a contact folder through Microsoft Graph and sends one message into the flow for"
            + " each contact that is created or changed (a delta query). The payload is the Graph"
            + " contact. With 'Emit deletions' on, a deleted contact also leaves, with the tag"
            + " deleted and only its id in the payload. The place in the changes is kept in the"
            + " node context, so nothing is missed or repeated across restarts. The first run emits"
            + " the contacts already there or starts from now, as set; if Graph says the saved"
            + " place has expired (410 Gone) it starts again the same way. Throttling (429) is"
            + " waited out."
            + DeltaPoller.FAILURES_HELP
            + DeltaPoller.ACCOUNT_HELP
            + " Can be triggered by hand: runs one poll now, through the same path as a scheduled"
            + " poll; it takes no payload.")
public class MsContactsIn
    implements TriggerNode<MsContactsIn.Config>, Triggerable<MsContactsIn.Config> {

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "microsoft-365",
              required = true,
              help = Help.SERVICE)
          String service,
      @Field(
              label = "Owner",
              kind = FieldKind.TEXT,
              defaultValue = "\"me\"",
              help = "Whose contacts: me, or a user id or address the account may use.")
          String owner,
      @Field(
              label = "Contact folder",
              kind = FieldKind.TEXT,
              defaultValue = "\"contacts\"",
              help =
                  "The folder to watch: contacts (the main folder) or a contact folder id. Graph"
                      + " only offers changes per folder.")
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
              options = {"from-now", "emit-existing"},
              defaultValue = "\"from-now\"",
              help =
                  "What to do the first time, after the saved place expires, and when the service"
                      + " is signed in as a different account (starting afresh): from-now sends"
                      + " nothing for the contacts already there; emit-existing sends all of them."
                      + " After a switch of account, from-now skips what happened in between;"
                      + " emit-existing sends all of the new account's contacts again.")
          String firstRun,
      @Field(
              label = "Emit deletions",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "Also send a message for each contact removed (tag deleted).")
          Boolean emitDeletions) {}

  private DeltaPoller poller;

  @Override
  public void start(TriggerHost<Config> host) {
    Config c = host.config();
    String folder = Support.blank(c.folder()) ? "contacts" : c.folder().strip();
    String path =
        MsMailIn.user(c.owner()) + "/contactFolders/" + Support.enc(folder) + "/contacts/delta";
    poller =
        new DeltaPoller(
            host,
            new DeltaPoller.Spec(
                c.service(),
                c.intervalSeconds() == null ? 60 : c.intervalSeconds(),
                "emit-existing".equals(c.firstRun()),
                Boolean.TRUE.equals(c.emitDeletions()),
                "contacts:" + path,
                path,
                Map::of,
                Map.of("Prefer", "odata.maxpagesize=50"),
                item -> true,
                null));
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
    if (c.firstRun() != null && !List.of("from-now", "emit-existing").contains(c.firstRun())) {
      problems.add(Problem.error("firstRun", "Choose from-now or emit-existing."));
    }
    return problems;
  }
}
