// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.Attachment;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "ms-files",
    name = "Microsoft Files",
    category = "microsoft-365",
    icon = "cloud",
    simulateSafe = false,
    description =
        "Works with files in OneDrive and SharePoint through Microsoft Graph, one operation at a"
            + " time: list a folder, get an item, download a file (into an attachment), upload a"
            + " file from an attachment (files over 4 MB go up in pieces through an upload"
            + " session), create a folder, move, copy, delete, search, create a sharing link, and"
            + " list sites and drives. The drive is yours, a user's, a SharePoint site's or"
            + " group's, or a drive by id. An item is named by id or by a path from the drive's"
            + " root; a path wins when both are set, and none means the root. Text fields may use"
            + " {{path}}, and the item id defaults to {{payload.id}}, so the node chains after"
            + " Microsoft Files In. The result is written to the result path: the Graph resource"
            + " for one item, {items, count} for a list, and {ok: true} for a delete. Anything"
            + " Graph rejects (not found, no access, a name already taken with 'fail', throttling"
            + " that does not clear) goes to the error output with the status, Graph's error code"
            + " and its message, and so do a missing id, name or attachment. Throttled calls (429)"
            + " are repeated after the time Graph asks for; after 502, 503 or 504 only reads,"
            + " deletes and PUTs are repeated, never a send, create or change, which may have gone"
            + " through. The operation really happens even in a preview, so this node is not safe"
            + " to simulate.")
public class MsFiles implements ProcessNode<MsFiles.Config> {

  static final List<String> OPERATIONS =
      List.of(
          "list-children",
          "get-item",
          "download",
          "upload",
          "create-folder",
          "move",
          "copy",
          "delete",
          "search",
          "create-link",
          "list-sites",
          "list-drives");

  /** Files up to this size go up in one call; larger ones through an upload session. */
  static final int SIMPLE_UPLOAD_LIMIT = 4_000_000;

  /** The size of one piece of an upload session: a multiple of 320 KiB, as Graph requires. */
  static final int CHUNK = 12 * 327_680;

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "microsoft-365",
              required = true,
              help = Help.SERVICE)
          String service,
      @Field(
              label = "Operation",
              kind = FieldKind.SELECT,
              required = true,
              options = {
                "list-children",
                "get-item",
                "download",
                "upload",
                "create-folder",
                "move",
                "copy",
                "delete",
                "search",
                "create-link",
                "list-sites",
                "list-drives"
              },
              defaultValue = "\"list-children\"",
              help = "What to do. The fields below say which operations use them.")
          String operation,
      @Field(
              label = "Drive",
              kind = FieldKind.SELECT,
              options = {"me", "user", "site", "group", "drive"},
              defaultValue = "\"me\"",
              help =
                  "Whose drive: me (your OneDrive), a user's, a SharePoint site's default document"
                      + " library, a group's, or any drive by its id.")
          String driveType,
      @Field(
              label = "Drive owner",
              kind = FieldKind.TEXT,
              showWhen = "driveType!=me",
              templates = true,
              help =
                  "The user, site, group or drive id, for the Drive types other than me. For"
                      + " list-drives and list-sites with a site, the site id. May use {{path}}.")
          String driveOwner,
      @Field(
              label = "Item id",
              kind = FieldKind.TEXT,
              defaultValue = "\"{{payload.id}}\"",
              showWhen =
                  "operation=list-children|get-item|download|upload|create-folder|move|copy|delete|create-link",
              templates = true,
              help =
                  "The file or folder to work on. For upload and create-folder it is the folder to"
                      + " put the new item in. May use {{path}}. Empty means the root unless an"
                      + " item path is given.")
          String itemId,
      @Field(
              label = "Item path",
              kind = FieldKind.TEXT,
              showWhen =
                  "operation=list-children|get-item|download|upload|create-folder|move|copy|delete|create-link",
              templates = true,
              help =
                  "A path from the drive's root, for example /Documents/report.docx. Wins over the"
                      + " item id. May use {{path}}. A value from the message cannot bring a '..'"
                      + " segment. If the path begins with such a value, whoever wrote the message"
                      + " chooses any place in the drive: begin it with a fixed folder, such as"
                      + " /Inbox/{{payload.name}}.")
          String itemPath,
      @Field(
              label = "Name",
              kind = FieldKind.TEXT,
              showWhen = "operation=upload|create-folder|move|copy",
              templates = true,
              help =
                  "upload: the name of the file to create (default: the attachment's name)."
                      + " create-folder: the folder's name. move and copy: a new name (optional)."
                      + " May use {{path}}. A value from the message cannot bring a '..' segment.")
          String name,
      @Field(
              label = "Destination folder",
              kind = FieldKind.TEXT,
              showWhen = "operation=move|copy",
              templates = true,
              help =
                  "move and copy: the folder to put the item in, as an id, or as a path starting"
                      + " with / from the root of the same drive. May use {{path}}. A value from"
                      + " the message cannot bring a '..' segment. If this begins with such a"
                      + " value, whoever wrote the message chooses any folder of the drive.")
          String destination,
      @Field(
              label = "Attachment",
              kind = FieldKind.TEXT,
              showWhen = "operation=upload|download",
              help =
                  "upload: the name of the attachment to upload. download: the name to give the"
                      + " attachment (default: the file's name).")
          String attachment,
      @Field(
              label = "If the name exists",
              kind = FieldKind.SELECT,
              options = {"replace", "rename", "fail"},
              defaultValue = "\"replace\"",
              showWhen = "operation=upload|create-folder",
              help =
                  "upload, create-folder: replace the existing item, keep both by renaming the new"
                      + " one, or fail (the message goes to the error output).")
          String conflict,
      @Field(
              label = "Search",
              kind = FieldKind.TEXT,
              showWhen = "operation=search|list-sites",
              templates = true,
              help =
                  "search: the text to look for in file names and contents. list-sites: part of a"
                      + " site name (empty lists the sites you follow or all). May use {{path}}.")
          String search,
      @Field(
              label = "Link type",
              kind = FieldKind.TEXT,
              options = {"view", "edit", "embed"},
              defaultValue = "\"view\"",
              showWhen = "operation=create-link",
              help =
                  "create-link: what the link allows. The names offered are the usual ones; any"
                      + " other type Microsoft Graph accepts is sent as typed.")
          String linkType,
      @Field(
              label = "Link scope",
              kind = FieldKind.SELECT,
              options = {"organization", "anonymous", "users"},
              defaultValue = "\"organization\"",
              showWhen = "operation=create-link",
              help =
                  "create-link: who may use the link. anonymous may be switched off by your"
                      + " administrator.")
          String linkScope,
      @Field(
              label = "Most items",
              kind = FieldKind.NUMBER,
              defaultValue = "100",
              showWhen = "operation=list-children|search|list-sites|list-drives",
              help = "The most items a list or search returns.")
          Integer top,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = Help.RESULT_PATH)
          String resultPath) {}

  private record Done(JsonNode json, Message message) {}

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String op = c.operation() == null ? "list-children" : c.operation();
    if (!OPERATIONS.contains(op)) {
      throw new NodeError("Unknown operation: " + op);
    }
    GraphClient g = GraphClients.of(host, c.service());
    Done done;
    // A download is read into working memory reserved for it first, and attached from there.
    try (Downloads into =
        new Downloads(host.memory(), host.simulating())) {
      done = run(op, c, in, g, into);
    } catch (GraphException e) {
      throw Support.fail(e);
    }
    Message out = done.message() == null ? in : done.message();
    return Outputs.to("out", Support.write(out, c.resultPath(), done.json()));
  }

  private Done run(String op, Config c, Message in, GraphClient g, Downloads into)
      throws GraphException, NodeError {
    checkPlace(op, c, in);
    DriveRef drive = new DriveRef(c.driveType(), c.driveOwner());
    int top = Support.top(c.top(), 100);
    switch (op) {
      case "list-children" -> {
        String item = drive.item(in, c.itemId(), c.itemPath());
        return new Done(
            Support.items(
                g.list(
                    DriveRef.sub(item, "/children"),
                    Support.query("$top", String.valueOf(Math.min(top, 200))),
                    top)),
            null);
      }
      case "get-item" -> {
        return new Done(g.get(drive.item(in, c.itemId(), c.itemPath()), null), null);
      }
      case "download" -> {
        String item = requireItem(drive, c, in);
        JsonNode meta = g.get(item, Support.query("$select", "id,name,size,file,webUrl"));
        if (meta.has("folder")) {
          throw new NodeError("The item is a folder, not a file");
        }
        byte[] bytes = g.download(DriveRef.sub(item, "/content"), into);
        String name =
            Support.blank(c.attachment())
                ? meta.path("name").asString("file")
                : Support.text(c.attachment(), in);
        String type = meta.path("file").path("mimeType").asString("application/octet-stream");
        ObjectNode result = GraphClient.object();
        result.put("id", meta.path("id").asString());
        result.put("name", meta.path("name").asString());
        result.put("size", bytes.length);
        result.put("contentType", type);
        result.put("attachment", name);
        return new Done(result, into.attach(in, name, type, bytes));
      }
      case "upload" -> {
        String attachmentName = Support.required(c.attachment(), in, "attachment name");
        Attachment a = in.attachments().get(attachmentName);
        if (a == null) {
          throw new NodeError("The message has no attachment named " + attachmentName);
        }
        String name = Support.blank(c.name()) ? attachmentName : Support.text(c.name(), in);
        String target = drive.child(in, c.itemId(), c.itemPath(), name);
        String conflict = Support.blank(c.conflict()) ? "replace" : c.conflict();
        byte[] bytes = a.bytesDoNotModify();
        if (bytes.length <= SIMPLE_UPLOAD_LIMIT) {
          return new Done(
              g.raw(
                      "PUT",
                      target + ":/content",
                      Map.of("@microsoft.graph.conflictBehavior", conflict),
                      null,
                      bytes,
                      a.contentType() == null ? "application/octet-stream" : a.contentType())
                  .answer(),
              null);
        }
        return new Done(uploadInPieces(g, target, conflict, bytes), null);
      }
      case "create-folder" -> {
        String name = Support.required(c.name(), in, "folder name");
        ObjectNode body = GraphClient.object();
        body.put("name", name);
        body.putObject("folder");
        body.put(
            "@microsoft.graph.conflictBehavior",
            Support.blank(c.conflict()) ? "fail" : c.conflict());
        String parent = drive.item(in, c.itemId(), c.itemPath());
        return new Done(g.post(DriveRef.sub(parent, "/children"), body), null);
      }
      case "move" -> {
        String item = requireItem(drive, c, in);
        ObjectNode body = GraphClient.object();
        String dest = Support.required(c.destination(), in, "destination folder");
        body.putObject("parentReference").put("id", folderId(g, drive, dest, in));
        String name = Support.text(c.name(), in);
        if (!name.isEmpty()) {
          body.put("name", name);
        }
        return new Done(g.patch(item, body), null);
      }
      case "copy" -> {
        String item = requireItem(drive, c, in);
        String dest = Support.required(c.destination(), in, "destination folder");
        JsonNode folder = folder(g, drive, dest, in);
        ObjectNode body = GraphClient.object();
        ObjectNode parent = body.putObject("parentReference");
        parent.put("id", folder.path("id").asString());
        if (folder.path("parentReference").path("driveId").isString()) {
          parent.put("driveId", folder.path("parentReference").path("driveId").asString());
        }
        String name = Support.text(c.name(), in);
        if (!name.isEmpty()) {
          body.put("name", name);
        }
        GraphClient.Raw raw =
            g.raw(
                "POST",
                item + "/copy",
                null,
                null,
                GraphClient.JSON.writeValueAsBytes(body),
                "application/json");
        ObjectNode result = Support.ok();
        if (raw.headers().containsKey("location")) {
          result.put("monitorUrl", raw.headers().get("location"));
        }
        return new Done(result, null);
      }
      case "delete" -> {
        g.delete(requireItem(drive, c, in));
        return new Done(Support.ok(), null);
      }
      case "search" -> {
        String text = Support.required(c.search(), in, "search text");
        String q = text.replace("'", "''");
        return new Done(
            Support.items(
                g.list(
                    drive.base(in) + "/root/search(q='" + Support.enc(q) + "')",
                    Support.query("$top", String.valueOf(Math.min(top, 200))),
                    top)),
            null);
      }
      case "create-link" -> {
        String item = requireItem(drive, c, in);
        ObjectNode body = GraphClient.object();
        body.put("type", Support.blank(c.linkType()) ? "view" : c.linkType());
        body.put("scope", Support.blank(c.linkScope()) ? "organization" : c.linkScope());
        return new Done(g.post(item + "/createLink", body), null);
      }
      case "list-sites" -> {
        String search = Support.text(c.search(), in);
        return new Done(
            Support.items(
                g.list("/sites", Support.query("search", search.isEmpty() ? "*" : search), top)),
            null);
      }
      case "list-drives" -> {
        String owner = Support.text(c.driveOwner(), in);
        String type = Support.blank(c.driveType()) ? "me" : c.driveType();
        String path =
            switch (type) {
              case "site" ->
                  "/sites/"
                      + Support.enc(Support.required(c.driveOwner(), in, "site id"))
                      + "/drives";
              case "user" ->
                  "/users/"
                      + Support.enc(Support.required(c.driveOwner(), in, "user id"))
                      + "/drives";
              case "group" ->
                  "/groups/"
                      + Support.enc(Support.required(c.driveOwner(), in, "group id"))
                      + "/drives";
              default -> "/me/drives";
            };
        return new Done(
            Support.items(
                g.list(path, Support.query("$top", String.valueOf(Math.min(top, 200))), top)),
            null);
      }
      default -> throw new NodeError("Unknown operation: " + op);
    }
  }

  private static boolean usesItemPath(String op) {
    return !List.of("search", "list-sites", "list-drives").contains(op);
  }

  /** Before any call: no value from the message leads out of the place the author wrote. */
  private static void checkPlace(String op, Config c, Message in) throws NodeError {
    if (usesItemPath(op)) {
      FilledIn.check("Item path", c.itemPath(), in);
    }
    if (List.of("upload", "create-folder", "move", "copy").contains(op)) {
      FilledIn.check("Name", c.name(), in);
    }
    if (op.equals("upload") && Support.blank(c.name())) {
      FilledIn.check("Attachment", c.attachment(), in); // it names the file too
    }
    if (List.of("move", "copy").contains(op)) {
      FilledIn.check("Destination folder", c.destination(), in);
    }
  }

  /** The item address, which must name something (not just the root). */
  private static String requireItem(DriveRef drive, Config c, Message in) throws NodeError {
    String item = drive.item(in, c.itemId(), c.itemPath());
    if (item.endsWith("/root")) {
      throw new NodeError("There is no item id or item path");
    }
    return item;
  }

  private static JsonNode folder(GraphClient g, DriveRef drive, String dest, Message in)
      throws GraphException, NodeError {
    String ref =
        dest.startsWith("/")
            ? drive.base(in) + "/root:" + DriveRef.encodePath(dest)
            : drive.base(in) + "/items/" + Support.enc(dest);
    return g.get(ref, Support.query("$select", "id,parentReference"));
  }

  private static String folderId(GraphClient g, DriveRef drive, String dest, Message in)
      throws GraphException, NodeError {
    if (!dest.startsWith("/")) {
      return dest;
    }
    return folder(g, drive, dest, in).path("id").asString();
  }

  /** Uploads through an upload session, piece by piece. */
  private static JsonNode uploadInPieces(
      GraphClient g, String target, String conflict, byte[] bytes)
      throws GraphException, NodeError {
    ObjectNode request = GraphClient.object();
    request.putObject("item").put("@microsoft.graph.conflictBehavior", conflict);
    JsonNode session = g.post(target + ":/createUploadSession", request);
    String url = session.path("uploadUrl").asString("");
    if (url.isEmpty()) {
      throw new NodeError("Graph gave no upload address");
    }
    int total = bytes.length;
    for (int start = 0; start < total; start += CHUNK) {
      int end = Math.min(total, start + CHUNK);
      Map<String, String> headers = new LinkedHashMap<>();
      headers.put("Content-Range", "bytes " + start + "-" + (end - 1) + "/" + total);
      headers.put("Content-Type", "application/octet-stream");
      GraphClient.Raw r =
          g.rawWithoutToken("PUT", url, headers, Arrays.copyOfRange(bytes, start, end));
      if (end == total) {
        return r.answer();
      }
    }
    throw new NodeError("The upload did not finish");
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    String op = c.operation();
    if (Support.blank(op) || !OPERATIONS.contains(op)) {
      problems.add(Problem.error("operation", "Choose an operation."));
      return problems;
    }
    for (String t :
        new String[] {
          c.driveOwner(), c.itemId(), c.itemPath(), c.name(), c.destination(), c.search()
        }) {
      Support.checkTemplate("fields", t, problems);
    }
    if (c.driveType() != null && !DriveRef.TYPES.contains(c.driveType())) {
      problems.add(Problem.error("driveType", "Choose me, user, site, group or drive."));
    }
    if (c.driveType() != null
        && !c.driveType().equals("me")
        && Support.blank(c.driveOwner())
        && !op.equals("list-sites")) {
      problems.add(Problem.error("driveOwner", "This drive needs an owner id."));
    }
    if (op.equals("upload") && Support.blank(c.attachment())) {
      problems.add(Problem.error("attachment", "Upload needs the name of an attachment."));
    }
    if (op.equals("create-folder") && Support.blank(c.name())) {
      problems.add(Problem.error("name", "Create-folder needs a name."));
    }
    if (List.of("move", "copy").contains(op) && Support.blank(c.destination())) {
      problems.add(Problem.error("destination", "This operation needs a destination folder."));
    }
    if (usesItemPath(op)) {
      FilledIn.warnIfOutsidersChoose("itemPath", "Item path", c.itemPath(), draft, problems);
    }
    if (List.of("move", "copy").contains(op)) {
      FilledIn.warnIfOutsidersChoose(
          "destination", "Destination folder", c.destination(), draft, problems);
    }
    if (op.equals("search") && Support.blank(c.search())) {
      problems.add(Problem.error("search", "Search needs the text to look for."));
    }
    if (c.top() != null && c.top() < 1) {
      problems.add(Problem.error("top", "Most items is at least 1."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
