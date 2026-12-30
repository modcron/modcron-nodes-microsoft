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
    id = "ms-files-in",
    name = "Microsoft Files In",
    category = "microsoft-365",
    icon = "cloud-download",
    description =
        "Watches a OneDrive or SharePoint drive through Microsoft Graph and sends one message into"
            + " the flow for each file (and, if asked, folder) that is created or changed (a delta"
            + " query on the whole drive; Graph does not offer one per folder, so a folder is"
            + " filtered here). The payload is the Graph drive item. With 'Emit deletions' on, a"
            + " deleted item also leaves, with the tag deleted and only its id in the payload;"
            + " deletions are not filtered by folder. The place in the changes is kept in the node"
            + " context, so nothing is missed or repeated across restarts. The first run emits"
            + " everything already in the drive or starts from now, as set (starting from now is"
            + " quick, even for a large drive); if Graph says the saved place has expired (410"
            + " Gone) it starts again the same way. Throttling (429) is waited out."
            + DeltaPoller.FAILURES_HELP
            + DeltaPoller.ACCOUNT_HELP
            + " Can be triggered by hand: runs one poll now, through the same path as a scheduled"
            + " poll; it takes no payload.")
public class MsFilesIn implements TriggerNode<MsFilesIn.Config>, Triggerable<MsFilesIn.Config> {

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "microsoft-365",
              required = true,
              help = Help.SERVICE)
          String service,
      @Field(
              label = "Drive",
              kind = FieldKind.SELECT,
              options = {"me", "user", "site", "group", "drive"},
              defaultValue = "\"me\"",
              help = "Whose drive: me, a user's, a SharePoint site's, a group's, or a drive by id.")
          String driveType,
      @Field(
              label = "Drive owner",
              kind = FieldKind.TEXT,
              showWhen = "driveType!=me",
              help = "The user, site, group or drive id, for the Drive types other than me.")
          String driveOwner,
      @Field(
              label = "Folder",
              kind = FieldKind.TEXT,
              help =
                  "Optional. Only items in this folder (and below), as a path from the root, for"
                      + " example /Documents/Inbox. Leave empty for the whole drive.")
          String folder,
      @Field(
              label = "Include folders",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "Also send a message when a folder itself changes. Off: files only.")
          Boolean includeFolders,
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
                      + " nothing for what is already there; emit-existing sends all of it. After a"
                      + " switch of account, from-now skips what happened in between; emit-existing"
                      + " sends everything in the drive again.")
          String firstRun,
      @Field(
              label = "Emit deletions",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "Also send a message for each item removed (tag deleted).")
          Boolean emitDeletions) {}

  private DeltaPoller poller;

  @Override
  public void start(TriggerHost<Config> host) throws NodeError {
    Config c = host.config();
    BadSetting wrong = null;
    String base = "/me/drive"; // never polled if the settings are wrong
    try {
      base = new DriveRef(c.driveType(), c.driveOwner()).base(null);
    } catch (BadSetting e) {
      wrong = e;
    }
    String drive = base;
    String path = drive + "/root/delta";
    boolean existing = "emit-existing".equals(c.firstRun());
    String folder = Support.blank(c.folder()) ? "" : c.folder().strip();
    // The filter asks Graph through the poller's client, whose waits the poller's stop ends.
    var self = new java.util.concurrent.atomic.AtomicReference<DeltaPoller>();
    FolderFilter inFolder =
        folder.isEmpty() || folder.equals("/")
            ? null
            : new FolderFilter(
                () -> self.get().client(),
                drive,
                folder,
                host::now,
                (id, why) -> self.get().skipped(id, why));
    boolean folders = Boolean.TRUE.equals(c.includeFolders());
    poller =
        new DeltaPoller(
            host,
            new DeltaPoller.Spec(
                c.service(),
                c.intervalSeconds() == null ? 60 : c.intervalSeconds(),
                existing,
                Boolean.TRUE.equals(c.emitDeletions()),
                "files:" + path + ":" + folder,
                path,
                () -> existing ? Map.of() : Map.of("token", "latest"),
                Map.of("Prefer", "odata.maxpagesize=50"),
                item -> accept(item, inFolder, folders),
                null));
    self.set(poller);
    if (wrong != null) {
      poller.cannotUse(wrong);
    }
    if (inFolder != null) {
      poller.onAccountChange(inFolder::forget); // the folder's id and parents were the old one's
    }
    poller.start();
  }

  /** Whether an item is one the trigger should send. */
  static boolean accept(JsonNode item, FolderFilter inFolder, boolean folders)
      throws GraphException, NodeError {
    if (inFolder != null) {
      inFolder.learn(item); // also from folders that are not sent, and from removals
    }
    if (item.has("@removed")) {
      return false; // deletions are not filtered by folder: 'Emit deletions' decides
    }
    if (!folders && item.has("folder")) {
      return false;
    }
    return inFolder == null || inFolder.inside(item);
  }

  /**
   * Whether a drive item is in a folder (at any depth), by ids. Graph's delta items do not carry
   * {@code parentReference.path} (the driveItem delta documentation: "When using delta you should
   * always track items by id"), so the folder is found by its path once, and an item is inside if
   * walking up its {@code parentReference.id}s reaches the folder's id. The parent of each folder
   * met is kept: from the delta items themselves (a moved folder comes in the delta with its new
   * parent, its contents do not) or, for one not seen yet, by asking Graph for it once.
   *
   * <p>The folder's id is looked up again a day after the last look-up, when the
   * folder itself is removed in the delta, and after a look-up of a parent answers 404: the folder
   * may have been deleted and made again at the same path, with a new id. An item whose parent is
   * gone (404) cannot be placed: it is skipped, and the skip is reported (a warn line and the
   * node's alarm naming the item's id).
   */
  static final class FolderFilter {
    /** How long a looked-up folder id is trusted. */
    static final java.time.Duration RESOLVE_EVERY = java.time.Duration.ofDays(1);

    /** Reports an item that was skipped, with why. */
    interface Skips {
      void skipped(String id, String why);
    }

    /** More folders than this and the kept parents are forgotten and asked for again. */
    static final int MAX_KEPT = 50_000;

    /** How deep a walk up goes before the item is taken as outside. */
    static final int MAX_DEPTH = 1_000;

    interface Client {
      GraphClient get() throws NodeError;
    }

    private final Client client;
    private final String base;
    private final String folder;
    private final java.util.function.Supplier<java.time.Instant> now;
    private final Skips skips;
    private String folderId;
    private java.time.Instant resolvedAt;

    /** Folder id to its parent's id; "" for the root (or a folder that is gone). */
    private final java.util.Map<String, String> parents = new java.util.HashMap<>();

    FolderFilter(
        Client client,
        String base,
        String folder,
        java.util.function.Supplier<java.time.Instant> now,
        Skips skips) {
      this.client = client;
      this.base = base;
      this.folder = folder;
      this.now = now;
      this.skips = skips;
    }

    /** Forgets the folder's id and the parents kept: they belong to another account. */
    void forget() {
      folderId = null;
      parents.clear();
    }

    /** The folder's id now, or null until it is looked up (again). */
    String folderId() {
      return folderId;
    }

    boolean inside(JsonNode item) throws GraphException, NodeError {
      if (folderId != null && now.get().isAfter(resolvedAt.plus(RESOLVE_EVERY))) {
        folderId = null; // once a day: the folder may have been made again with a new id
      }
      if (folderId == null) {
        // A 404 here (no such folder) is handled like any 404 of the poll (DeltaPoller.Trouble).
        JsonNode f =
            client
                .get()
                .get(base + "/root:" + DriveRef.encodePath(folder), Map.of("$select", "id"));
        String id = f.path("id").asString("");
        if (id.isEmpty()) {
          throw new NodeError("Graph gave no id for the folder " + folder);
        }
        folderId = id;
        resolvedAt = now.get();
      }
      String parent = parentId(item);
      for (int depth = 0; !parent.isEmpty() && depth < MAX_DEPTH; depth++) {
        if (parent.equals(folderId)) {
          return true;
        }
        String up = parents.get(parent);
        if (up == null) {
          up = lookUp(parent);
          if (up == null) {
            // The parent is gone: this item cannot be placed. The watched folder may be gone
            // too and made again with a new id, so look it up again next time.
            parents.put(parent, "");
            folderId = null;
            skips.skipped(
                item.path("id").asString("?"),
                "its folder "
                    + parent
                    + " is gone (404), so it cannot be told whether it is in "
                    + folder);
            return false;
          }
          if (parents.size() >= MAX_KEPT) {
            parents.clear();
          }
          parents.put(parent, up);
        }
        parent = up;
      }
      return false;
    }

    /** Keeps the parent of a folder that comes in the delta (its current place). */
    void learn(JsonNode item) {
      String id = item.path("id").asString("");
      if (item.has("@removed") && id.equals(folderId)) {
        folderId = null; // the watched folder was removed: look it up again (it may be remade)
        return;
      }
      if (item.has("folder") && !id.isEmpty()) {
        if (parents.size() >= MAX_KEPT) {
          parents.clear();
        }
        parents.put(id, parentId(item));
      }
    }

    /**
     * The parent id of a folder, asked of Graph; "" for the root, null for a folder that is gone.
     */
    private String lookUp(String id) throws GraphException, NodeError {
      try {
        return parentId(
            client
                .get()
                .get(base + "/items/" + Support.enc(id), Map.of("$select", "id,parentReference")));
      } catch (GraphException e) {
        if (e.status() == 404) {
          return null;
        }
        throw e;
      }
    }

    private static String parentId(JsonNode item) {
      return item.path("parentReference").path("id").asString("");
    }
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
    if (c.driveType() != null && !DriveRef.TYPES.contains(c.driveType())) {
      problems.add(Problem.error("driveType", "Choose me, user, site, group or drive."));
    }
    if (c.driveType() != null && !c.driveType().equals("me") && Support.blank(c.driveOwner())) {
      problems.add(Problem.error("driveOwner", "This drive needs an owner id."));
    }
    if (c.intervalSeconds() != null && c.intervalSeconds() < DeltaPoller.MIN_INTERVAL_SECONDS) {
      problems.add(Problem.error("intervalSeconds", "The shortest interval is 5 seconds."));
    }
    if (c.firstRun() != null && !List.of("from-now", "emit-existing").contains(c.firstRun())) {
      problems.add(Problem.error("firstRun", "Choose from-now or emit-existing."));
    }
    return problems;
  }
}
