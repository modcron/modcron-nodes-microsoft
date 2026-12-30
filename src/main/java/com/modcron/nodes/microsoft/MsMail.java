// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.Attachment;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Logger;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "ms-mail",
    name = "Microsoft Mail",
    category = "microsoft-365",
    icon = "mail",
    simulateSafe = false,
    description =
        "Works with Outlook mail through Microsoft Graph, one operation at a time: list and search"
            + " messages, get one, send, reply, reply to all, forward, create a draft and send it,"
            + " update (read flag, categories, importance, flag), move, copy, delete, list and get"
            + " attachments, add an attachment, and list and create mail folders. Text fields may"
            + " use {{path}}; ids come from a path, so the node chains after Microsoft Mail In or"
            + " another Mail node (the message id defaults to {{payload.id}}). The result is"
            + " written to the result path: the Graph resource for one item, {items, count} for a"
            + " list, and {ok: true} for an operation that gives nothing back. Send, send-draft,"
            + " reply, reply-all and forward answer {ok: true, accepted: true, mailbox, ...,"
            + " graphStatus}: accepted by Microsoft for sending; a bounce comes later, by mail."
            + " Send adds the to, cc and bcc counts of what was posted and savedToSentItems;"
            + " forward the to count; the others the messageId. 'get attachment'"
            + " also adds the file to the message as an attachment; when a mail holds several"
            + " with the same name, the later ones get a number, such as image (2).png, and the result gives"
            + " their originalName too. Anything Graph rejects (not"
            + " found, no access, bad request, throttling that does not clear after the retries)"
            + " goes to the error output with the status, Graph's error code and its message, and"
            + " so do a missing id or address, an attachment the message does not have and an"
            + " attachment over 3 MB (Graph's limit for this call). Throttled calls (429) are"
            + " repeated after the time Graph asks for; after 502, 503 or 504 only reads, deletes"
            + " and PUTs are repeated, never a send, create or change, which may have gone through."
            + " The operation really happens even in a preview, so this node is not safe to"
            + " simulate.")
public class MsMail implements ProcessNode<MsMail.Config> {

  static final List<String> OPERATIONS =
      List.of(
          "list",
          "search",
          "get",
          "send",
          "reply",
          "reply-all",
          "forward",
          "create-draft",
          "send-draft",
          "update",
          "move",
          "copy",
          "delete",
          "list-attachments",
          "get-attachment",
          "add-attachment",
          "list-folders",
          "create-folder");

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
                "list",
                "search",
                "get",
                "send",
                "reply",
                "reply-all",
                "forward",
                "create-draft",
                "send-draft",
                "update",
                "move",
                "copy",
                "delete",
                "list-attachments",
                "get-attachment",
                "add-attachment",
                "list-folders",
                "create-folder"
              },
              defaultValue = "\"list\"",
              help = "What to do. The fields below say which operations use them.")
          String operation,
      @Field(
              label = "Mailbox",
              kind = FieldKind.TEXT,
              defaultValue = "\"me\"",
              templates = true,
              help =
                  "Whose mailbox: me (the signed-in user), or a user id or address for a shared or"
                      + " delegated mailbox the account may use. May use {{path}}.")
          String mailbox,
      @Field(
              label = "Message id",
              kind = FieldKind.TEXT,
              defaultValue = "\"{{payload.id}}\"",
              showWhen =
                  "operation=get|reply|reply-all|forward|send-draft|update|move|copy|delete|list-attachments|get-attachment|add-attachment",
              templates = true,
              help =
                  "The message to work on. May use {{path}}. Used by get, reply, reply-all,"
                      + " forward, send-draft, update, move, copy, delete, list-attachments,"
                      + " get-attachment and add-attachment.")
          String messageId,
      @Field(
              label = "Folder",
              kind = FieldKind.TEXT,
              defaultValue = "\"inbox\"",
              showWhen = "operation=list|create-draft|list-folders|create-folder",
              templates = true,
              help =
                  "A mail folder: inbox, drafts, sentitems, deleteditems, archive, junkemail, or a"
                      + " folder id. May use {{path}}. Used by list, create-draft (where the draft"
                      + " is kept) and as the parent of list-folders and create-folder (leave"
                      + " empty there for the top level).")
          String folder,
      @Field(
              label = "Destination folder",
              kind = FieldKind.TEXT,
              showWhen = "operation=move|copy",
              templates = true,
              help =
                  "Where move and copy put the message: a folder name such as archive, or a folder"
                      + " id. May use {{path}}.")
          String destinationFolder,
      @Field(
              label = "Search",
              kind = FieldKind.TEXT,
              showWhen = "operation=search",
              templates = true,
              help =
                  "Text to search for in all mail (search). Graph's search syntax works, for"
                      + " example from:anna or subject:invoice. May use {{path}}.")
          String search,
      @Field(
              label = "Filter",
              kind = FieldKind.TEXT,
              showWhen = "operation=list",
              templates = true,
              help =
                  "An OData filter for list, for example isRead eq false or receivedDateTime ge"
                      + " 2026-12-01T00:00:00Z. May use {{path}}.")
          String filter,
      @Field(
              label = "Most items",
              kind = FieldKind.NUMBER,
              defaultValue = "25",
              showWhen = "operation=list|search|list-attachments|list-folders",
              help = "The most items list, search, list-attachments and list-folders return.")
          Integer top,
      @Field(
              label = "To",
              kind = FieldKind.LIST,
              showWhen = "operation=send|forward|create-draft",
              templates = true,
              help =
                  "Recipient addresses (send, forward, create-draft): a@example.com or Name"
                      + " <a@example.com>. An entry written out may hold several, separated by ;"
                      + " or a comma; each becomes its own recipient. An entry with {{path}} gives"
                      + " one address: to send to several from a message, give a list. Anything"
                      + " that is not an address is refused, not sent.")
          List<String> to,
      @Field(
              label = "Cc",
              kind = FieldKind.LIST,
              showWhen = "operation=send|create-draft",
              templates = true,
              help = "Addresses to copy (send, create-draft), as in To. Each may use {{path}}.")
          List<String> cc,
      @Field(
              label = "Bcc",
              kind = FieldKind.LIST,
              showWhen = "operation=send|create-draft",
              templates = true,
              help =
                  "Addresses to copy in secret (send, create-draft), as in To. Each may use"
                      + " {{path}}.")
          List<String> bcc,
      @Field(
              label = "Subject",
              kind = FieldKind.TEXT,
              showWhen = "operation=send|create-draft",
              templates = true,
              help =
                  "The subject (send, create-draft; update leaves it as it is). May use {{path}}.")
          String subject,
      @Field(
              label = "Body",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=send|create-draft|reply|reply-all|forward",
              templates = true,
              help =
                  "The text of the mail (send, create-draft), or the comment above the quoted"
                      + " message (reply, reply-all, forward). May use {{path}}.")
          String body,
      @Field(
              label = "Body type",
              kind = FieldKind.SELECT,
              options = {"text", "html"},
              defaultValue = "\"text\"",
              showWhen = "operation=send|create-draft",
              help = "Whether the body is plain text or HTML (send and create-draft).")
          String bodyType,
      @Field(
              label = "Save to sent items",
              kind = FieldKind.BOOLEAN,
              defaultValue = "true",
              showWhen = "operation=send",
              help = "send: keep a copy in Sent Items.")
          Boolean saveToSentItems,
      @Field(
              label = "Attach",
              kind = FieldKind.LIST,
              showWhen = "operation=send|create-draft|add-attachment",
              help =
                  "Names of attachments of the incoming message to attach (send, create-draft,"
                      + " add-attachment). Leave empty for none; for add-attachment empty means"
                      + " all of them.")
          List<String> attach,
      @Field(
              label = "Attachment id",
              kind = FieldKind.TEXT,
              showWhen = "operation=get-attachment",
              templates = true,
              help =
                  "The attachment to get (get-attachment). May use {{path}}. Leave empty to get all"
                      + " of the message's attachments.")
          String attachmentId,
      @Field(
              label = "Read",
              kind = FieldKind.SELECT,
              options = {"unchanged", "read", "unread"},
              defaultValue = "\"unchanged\"",
              showWhen = "operation=update",
              help = "update: mark the message read or unread.")
          String read,
      @Field(
              label = "Categories",
              kind = FieldKind.LIST,
              showWhen = "operation=update",
              templates = true,
              help =
                  "update: replace the message's categories with these. Leave empty to keep them."
                      + " Each may use {{path}}.")
          List<String> categories,
      @Field(
              label = "Importance",
              kind = FieldKind.SELECT,
              options = {"unchanged", "low", "normal", "high"},
              defaultValue = "\"unchanged\"",
              showWhen = "operation=send|create-draft|update",
              help = "update, send, create-draft: the importance.")
          String importance,
      @Field(
              label = "Flag",
              kind = FieldKind.SELECT,
              options = {"unchanged", "notFlagged", "flagged", "complete"},
              defaultValue = "\"unchanged\"",
              showWhen = "operation=update",
              help = "update: the follow-up flag.")
          String flag,
      @Field(
              label = "Folder name",
              kind = FieldKind.TEXT,
              showWhen = "operation=create-folder",
              templates = true,
              help = "create-folder: the name of the new folder. May use {{path}}.")
          String folderName,
      @Field(
              label = "Extra fields (JSON)",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=send|create-draft|update|create-folder",
              templates = true,
              help =
                  "Optional. A JSON object merged into the message (send, create-draft, update) or"
                      + " the folder (create-folder) that is sent to Graph, for anything this node"
                      + " has no field for, for example {\"replyTo\": [...]}. May use {{path}}."
                      + " Its fields win over the node's; a send whose Extra fields leave To"
                      + " (toRecipients) empty or not a list, or give a recipient that is not one"
                      + " address, is refused, not sent.")
          String extra,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = "Where the result is written. Must be under payload, or the payload itself.")
          String resultPath) {}

  /** What an operation gave: JSON for the result path, and perhaps a changed message. */
  private record Done(JsonNode json, Message message) {}

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    // before the service is asked for or any field is read: whatever has changed since, those files are added
    AddedSoFar.refuseIfCut(host, in);
    boolean saidByTheMessage = false;
    try {
      Outputs out = handle(in, host);
      saidByTheMessage = true;
      return out;
    } catch (NodeError | com.modcron.node.Overloaded e) {
      saidByTheMessage = true;
      AddedSoFar.forget(host, in); // the message leaves by the error output, in words of its own
      throw e;
    } finally {
      if (!saidByTheMessage) {
        AddedSoFar.log(host, in);
      }
    }
    // anything else thrown (the engine ending a wait, a crash it may retry) keeps what was added
  }

  private Outputs handle(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String op = c.operation() == null ? "list" : c.operation();
    if (!OPERATIONS.contains(op)) {
      throw new NodeError("Unknown operation: " + op);
    }
    GraphClient g = GraphClients.of(host, c.service());
    Done done;
    // Attachments are read into working memory reserved for them first, and attached from there.
    try (Downloads into = new Downloads(host.memory(), host.simulating())) {
      done = run(op, c, in, g, into, host);
    } catch (GraphException e) {
      throw Support.fail(e);
    }
    Message out = done.message() == null ? in : done.message();
    return Outputs.to("out", Support.write(out, c.resultPath(), done.json()));
  }

  private Done run(
      String op, Config c, Message in, GraphClient g, Downloads into, NodeHost<Config> host)
      throws GraphException, NodeError {
    Logger log = host.log();
    String u = Support.user(c.mailbox(), in);
    int top = Support.top(c.top(), 25);
    switch (op) {
      case "list" -> {
        String folder = folderId(c.folder(), in, "inbox");
        List<JsonNode> items =
            g.list(
                u + "/mailFolders/" + Support.enc(folder) + "/messages",
                Support.query(
                    "$top", String.valueOf(Math.min(top, 50)),
                    "$orderby", Support.blank(c.filter()) ? "receivedDateTime desc" : null,
                    "$filter", Support.text(c.filter(), in)),
                top);
        return new Done(Support.items(items), null);
      }
      case "search" -> {
        String text = Support.required(c.search(), in, "search text");
        List<JsonNode> items =
            g.list(
                u + "/messages",
                Support.query(
                    "$top",
                    String.valueOf(Math.min(top, 50)),
                    "$search",
                    "\"" + text.replace("\"", "") + "\""),
                top);
        return new Done(Support.items(items), null);
      }
      case "get" -> {
        return new Done(g.get(u + "/messages/" + id(c, in), null), null);
      }
      case "send" -> {
        ObjectNode message = message(c, in, true);
        ObjectNode body = GraphClient.object();
        body.set("message", message);
        boolean save = !Boolean.FALSE.equals(c.saveToSentItems());
        body.put("saveToSentItems", save);
        GraphClient.Raw r = g.postForStatus(u + "/sendMail", body);
        ObjectNode result = accepted(c, in);
        result.put("to", message.path("toRecipients").size());
        result.put("cc", message.path("ccRecipients").size());
        result.put("bcc", message.path("bccRecipients").size());
        result.put("savedToSentItems", save);
        result.put("graphStatus", r.status());
        return new Done(result, null);
      }
      case "create-draft" -> {
        String folder = Support.text(c.folder(), in);
        String path =
            Support.blank(folder) || folder.equals("inbox")
                ? u + "/messages"
                : u + "/mailFolders/" + Support.enc(folder) + "/messages";
        return new Done(g.post(path, message(c, in, true)), null);
      }
      case "send-draft" -> {
        String id = Support.required(c.messageId(), in, "message id");
        GraphClient.Raw r = g.postForStatus(u + "/messages/" + Support.enc(id) + "/send", null);
        return new Done(accepted(c, in, id).put("graphStatus", r.status()), null);
      }
      case "reply", "reply-all" -> {
        ObjectNode body = GraphClient.object();
        body.put("comment", Support.text(c.body(), in));
        String id = Support.required(c.messageId(), in, "message id");
        GraphClient.Raw r =
            g.postForStatus(
                u + "/messages/" + Support.enc(id) + (op.equals("reply") ? "/reply" : "/replyAll"),
                body);
        return new Done(accepted(c, in, id).put("graphStatus", r.status()), null);
      }
      case "forward" -> {
        ArrayNode to = Support.recipients("To", c.to(), in);
        if (to.isEmpty()) {
          throw new NodeError("There is no address to forward to");
        }
        ObjectNode body = GraphClient.object();
        body.put("comment", Support.text(c.body(), in));
        body.set("toRecipients", to);
        String id = Support.required(c.messageId(), in, "message id");
        GraphClient.Raw r = g.postForStatus(u + "/messages/" + Support.enc(id) + "/forward", body);
        ObjectNode result = accepted(c, in, id).put("to", to.size());
        return new Done(result.put("graphStatus", r.status()), null);
      }
      case "update" -> {
        ObjectNode body = GraphClient.object();
        if ("read".equals(c.read())) {
          body.put("isRead", true);
        } else if ("unread".equals(c.read())) {
          body.put("isRead", false);
        }
        if (c.categories() != null && !c.categories().isEmpty()) {
          ArrayNode cats = body.putArray("categories");
          for (String cat : c.categories()) {
            String t = Support.text(cat, in);
            if (!t.isEmpty()) {
              cats.add(t);
            }
          }
        }
        if (!Support.blank(c.importance()) && !c.importance().equals("unchanged")) {
          body.put("importance", c.importance());
        }
        if (!Support.blank(c.flag()) && !c.flag().equals("unchanged")) {
          body.putObject("flag").put("flagStatus", c.flag());
        }
        Support.merge(body, Support.jsonObject(c.extra(), in, "Extra fields"));
        if (body.isEmpty()) {
          throw new NodeError("There is nothing to update");
        }
        return new Done(g.patch(u + "/messages/" + id(c, in), body), null);
      }
      case "move", "copy" -> {
        String dest = Support.required(c.destinationFolder(), in, "destination folder");
        ObjectNode body = GraphClient.object();
        body.put("destinationId", dest);
        return new Done(
            g.post(u + "/messages/" + id(c, in) + (op.equals("move") ? "/move" : "/copy"), body),
            null);
      }
      case "delete" -> {
        g.delete(u + "/messages/" + id(c, in));
        return new Done(Support.ok(), null);
      }
      case "list-attachments" -> {
        List<JsonNode> items =
            g.list(
                u + "/messages/" + id(c, in) + "/attachments",
                Support.query("$select", "id,name,contentType,size,isInline"),
                top);
        return new Done(Support.items(items), null);
      }
      case "get-attachment" -> {
        String messagePath = u + "/messages/" + id(c, in);
        String attachmentId = Support.text(c.attachmentId(), in);
        // Only the ids and sizes first; then each attachment in turn, its base64 decoded as it is
        // read into working memory reserved for it first, and attached from there without a copy.
        List<String> ids = new ArrayList<>();
        List<Long> sizes = new ArrayList<>();
        if (attachmentId.isEmpty()) {
          for (JsonNode a :
              g.list(messagePath + "/attachments", Support.query("$select", "id,size"), 1000)) {
            ids.add(a.path("id").asString());
            sizes.add(a.path("size").asLong(0));
          }
        } else {
          ids.add(attachmentId);
          sizes.add(0L);
        }
        Message out = in;
        ArrayNode meta = GraphClient.JSON.createArrayNode();
        Set<String> given = new HashSet<>();
        List<String> renamed = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
          Map<String, String> fields = new java.util.HashMap<>();
          // Graph's size is of the attachment as stored, a little more than its bytes: room for
          // it covers them, and what is left is given back by a shorter copy.
          byte[] bytes =
              g.read(
                  messagePath + "/attachments/" + Support.enc(ids.get(i)),
                  null,
                  into.base64Reader("contentBytes", sizes.get(i), fields, g.timeout()));
          if (bytes == null) {
            continue; // an item or reference attachment has no bytes
          }
          String original = fields.getOrDefault("name", "attachment");
          // A second attachment of one name would replace the first on the message.
          String name =
              given.contains(original)
                  ? numbered(original, n -> given.contains(n) || in.attachments().containsKey(n))
                  : original;
          given.add(name);
          String type = fields.getOrDefault("contentType", "application/octet-stream");
          out = into.attach(out, name, type, bytes);
          ObjectNode m = GraphClient.object();
          m.put("id", fields.getOrDefault("id", ids.get(i)));
          m.put("name", name);
          if (!name.equals(original)) {
            m.put("originalName", original);
            renamed.add("'" + shortened(original) + "' is now '" + shortened(name) + "'");
          }
          m.put("contentType", fields.getOrDefault("contentType", ""));
          m.put("size", bytes.length);
          meta.add(m);
        }
        if (!renamed.isEmpty()) {
          log.info(renamedWords(renamed));
        }
        ObjectNode result = GraphClient.object();
        result.set("attachments", meta);
        result.put("count", meta.size());
        return new Done(result, out);
      }
      case "add-attachment" -> {
        String path = u + "/messages/" + id(c, in) + "/attachments";
        ArrayNode added = GraphClient.JSON.createArrayNode();
        ArrayNode all = attachments(c, in, true);
        if (all.isEmpty()) {
          throw new NodeError("There is no attachment to add");
        }
        for (JsonNode a : all) {
          int before = added.size();
          if (before > 0) {
            AddedSoFar.keep(host, in, before, all.size());
          }
          try {
            added.add(g.post(path, a));
          } catch (GraphException | NodeError e) {
            if (before == 0) {
              throw e;
            }
            NodeError why = e instanceof GraphException ge ? Support.fail(ge) : (NodeError) e;
            throw new NodeError(
                before
                    + " of "
                    + all.size()
                    + (before == 1 ? " files was" : " files were")
                    + " added to the draft; file "
                    + (before + 1)
                    + " ("
                    // from outside: a line break in it must not begin a line in the log
                    + shortened(a.path("name").asString("")).replaceAll("\\p{Cntrl}", " ")
                    + ") failed: "
                    + why.getMessage().replaceFirst("\\.$", "") // Graph's words may end in a full stop
                    + notTried(before + 2, all.size()),
                why);
          }
        }
        AddedSoFar.forget(host, in);
        ObjectNode result = GraphClient.object();
        result.set("attachments", added);
        result.put("count", added.size());
        return new Done(result, null);
      }
      case "list-folders" -> {
        String parent = Support.text(c.folder(), in);
        String path =
            Support.blank(parent)
                ? u + "/mailFolders"
                : u + "/mailFolders/" + Support.enc(parent) + "/childFolders";
        return new Done(
            Support.items(
                g.list(path, Support.query("$top", String.valueOf(Math.min(top, 100))), top)),
            null);
      }
      case "create-folder" -> {
        String name = Support.required(c.folderName(), in, "folder name");
        String parent = Support.text(c.folder(), in);
        String path =
            Support.blank(parent)
                ? u + "/mailFolders"
                : u + "/mailFolders/" + Support.enc(parent) + "/childFolders";
        ObjectNode body = GraphClient.object();
        body.put("displayName", name);
        Support.merge(body, Support.jsonObject(c.extra(), in, "Extra fields"));
        return new Done(g.post(path, body), null);
      }
      default -> throw new NodeError("Unknown operation: " + op);
    }
  }

  /**
   * The start of the answer of a send-like operation: {ok, accepted, mailbox}. Accepted means
   * Microsoft took the mail for sending (Graph answered 2xx, usually 202); delivery comes after,
   * and a bounce comes later, by mail. The mailbox is "me" or the address the mail went from.
   */
  private static ObjectNode accepted(Config c, Message in) throws NodeError {
    String box = Support.text(c.mailbox(), in);
    ObjectNode o = Support.ok();
    o.put("accepted", true);
    o.put("mailbox", box.isEmpty() || box.equalsIgnoreCase("me") ? "me" : box);
    return o;
  }

  /** {ok, accepted, mailbox, messageId}: send-draft, reply, reply-all, forward. */
  private static ObjectNode accepted(Config c, Message in, String messageId) throws NodeError {
    ObjectNode o = accepted(c, in);
    o.put("messageId", messageId);
    return o;
  }

  private static String id(Config c, Message in) throws NodeError {
    return Support.enc(Support.required(c.messageId(), in, "message id"));
  }

  private static String folderId(String folder, Message in, String fallback) throws NodeError {
    String f = Support.text(folder, in);
    return f.isEmpty() ? fallback : f;
  }

  /** The first of {@code image (2).png}, {@code image (3).png} ... that is not taken. */
  private static String numbered(String name, Predicate<String> taken) {
    int dot = name.lastIndexOf('.');
    String stem = dot > 0 ? name.substring(0, dot) : name;
    String extension = dot > 0 ? name.substring(dot) : "";
    int n = 2;
    while (taken.test(stem + " (" + n + ")" + extension)) {
      n++;
    }
    return stem + " (" + n + ")" + extension;
  }

  /** What became of the files after one that failed; nothing if there are none. */
  private static String notTried(int first, int last) {
    return first > last
        ? ""
        : first == last
            ? ". File " + last + " was not tried"
            : ". Files " + first + AddedSoFar.upTo(first, last) + last + " were not tried";
  }

  /** A name for the log: whoever sent the mail chose it, at any length. */
  private static String shortened(String name) {
    return name.codePointCount(0, name.length()) <= 80
        ? name
        : name.substring(0, name.offsetByCodePoints(0, 80)) + "…";
  }

  /** One log line for all of a mail's renamed attachments; the names come from outside. */
  private static String renamedWords(List<String> renamed) {
    int shown = Math.min(renamed.size(), 5);
    String more = renamed.size() > shown ? ", and " + (renamed.size() - shown) + " more" : "";
    return ("The mail has attachments with the same name, so the later ones got a number: "
            + String.join(", ", renamed.subList(0, shown))
            + more)
        .replaceAll("\\p{Cntrl}", " ");
  }

  /** The Graph message object for send and create-draft. */
  private static ObjectNode message(Config c, Message in, boolean withAttachments)
      throws NodeError {
    ObjectNode m = GraphClient.object();
    m.put("subject", Support.text(c.subject(), in));
    ObjectNode body = m.putObject("body");
    body.put("contentType", "html".equals(c.bodyType()) ? "html" : "text");
    body.put("content", Support.render(c.body(), in));
    ArrayNode to = Support.recipients("To", c.to(), in);
    if (to.isEmpty() && c.operation() != null && c.operation().equals("send")) {
      throw new NodeError("There is no address to send to");
    }
    m.set("toRecipients", to);
    m.set("ccRecipients", Support.recipients("Cc", c.cc(), in));
    m.set("bccRecipients", Support.recipients("Bcc", c.bcc(), in));
    if (!Support.blank(c.importance()) && !c.importance().equals("unchanged")) {
      m.put("importance", c.importance());
    }
    if (withAttachments) {
      ArrayNode attachments = attachments(c, in, false);
      if (!attachments.isEmpty()) {
        m.set("attachments", attachments);
      }
    }
    Support.merge(m, Support.jsonObject(c.extra(), in, "Extra fields"));
    if ("send".equals(c.operation())) {
      checkMergedRecipients(m);
    }
    return m;
  }

  /**
   * For send, after Extra fields are merged (they win over the node's fields, so they could replace
   * To with nothing): To must still be a non-empty list, Cc and Bcc lists if present, and every
   * recipient one address. Refused in words before anything is sent.
   */
  private static void checkMergedRecipients(ObjectNode m) throws NodeError {
    JsonNode to = m.get("toRecipients");
    if (to == null || !to.isArray() || to.isEmpty()) {
      throw new NodeError(
          "There is no address to send to: Extra fields replace To (toRecipients) with "
              + (to == null || to.isNull()
                  ? "nothing"
                  : to.isArray() ? "an empty list" : "something that is not a list"));
    }
    for (String list : List.of("toRecipients", "ccRecipients", "bccRecipients")) {
      JsonNode l = m.get(list);
      if (l == null) {
        continue;
      }
      if (!l.isArray()) {
        throw new NodeError("Extra fields give " + list + " as something that is not a list");
      }
      for (JsonNode r : l) {
        JsonNode address = r.path("emailAddress").path("address");
        if (!address.isString() || !Support.isOneAddress(address.asString().strip())) {
          throw new NodeError(
              "Extra fields give a recipient in "
                  + list
                  + " that is not one address: "
                  + r
                  + "; each needs {\"emailAddress\": {\"address\": \"a@example.com\"}}");
        }
      }
    }
  }

  /** Graph file attachments built from the incoming message's attachments. */
  private static ArrayNode attachments(Config c, Message in, boolean allIfNoneNamed)
      throws NodeError {
    ArrayNode out = GraphClient.JSON.createArrayNode();
    List<String> names = new ArrayList<>();
    if (c.attach() != null) {
      for (String n : c.attach()) {
        String t = Support.text(n, in);
        if (!t.isEmpty()) {
          names.add(t);
        }
      }
    }
    if (names.isEmpty() && allIfNoneNamed) {
      names.addAll(in.attachments().keySet());
    }
    for (String name : names) {
      Attachment a = in.attachments().get(name);
      if (a == null) {
        throw new NodeError("The message has no attachment named " + name);
      }
      if (a.size() > 3 * 1024 * 1024) {
        throw new NodeError(
            "The attachment " + name + " is over 3 MB, which Graph does not take here");
      }
      ObjectNode f = out.addObject();
      f.put("@odata.type", "#microsoft.graph.fileAttachment");
      f.put("name", name);
      f.put("contentType", a.contentType() == null ? "application/octet-stream" : a.contentType());
      f.put("contentBytes", Support.base64(a.bytesDoNotModify()));
    }
    return out;
  }

  /**
   * The draft check of a recipient field: each part of an entry with no {{path}} must be an address
   * (one with a path is checked at run time, as it renders).
   */
  private static void checkEntries(String field, List<String> entries, List<Problem> problems) {
    if (entries == null) {
      return;
    }
    String label = field.equals("to") ? "To" : field.equals("cc") ? "Cc" : "Bcc";
    for (String e : entries) {
      if (e == null || e.isBlank() || e.contains("{{")) {
        continue;
      }
      for (String part : Support.split(e)) {
        if (Support.recipient(part) == null) {
          problems.add(Problem.error(field, Support.notAnAddress(label, part)));
        }
      }
    }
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
          c.mailbox(),
          c.messageId(),
          c.folder(),
          c.destinationFolder(),
          c.search(),
          c.filter(),
          c.subject(),
          c.body(),
          c.attachmentId(),
          c.folderName(),
          c.extra()
        }) {
      Support.checkTemplate("fields", t, problems);
    }
    if (op.equals("search") && Support.blank(c.search())) {
      problems.add(Problem.error("search", "Search needs the text to search for."));
    }
    if (List.of("move", "copy").contains(op) && Support.blank(c.destinationFolder())) {
      problems.add(
          Problem.error("destinationFolder", "This operation needs a destination folder."));
    }
    if (List.of("send", "forward", "create-draft").contains(op)) {
      checkEntries("to", c.to(), problems);
    }
    if (List.of("send", "create-draft").contains(op)) {
      checkEntries("cc", c.cc(), problems);
      checkEntries("bcc", c.bcc(), problems);
    }
    if (op.equals("send") && (c.to() == null || c.to().isEmpty())) {
      problems.add(Problem.error("to", "Send needs at least one address."));
    }
    if (op.equals("forward") && (c.to() == null || c.to().isEmpty())) {
      problems.add(Problem.error("to", "Forward needs at least one address."));
    }
    if (op.equals("create-folder") && Support.blank(c.folderName())) {
      problems.add(Problem.error("folderName", "Create-folder needs a name."));
    }
    if (c.top() != null && c.top() < 1) {
      problems.add(Problem.error("top", "Most items is at least 1."));
    }
    if (c.extra() != null && !c.extra().isBlank() && !c.extra().contains("{{")) {
      try {
        if (!GraphClient.JSON.readTree(c.extra()).isObject()) {
          problems.add(Problem.error("extra", "Extra fields must be a JSON object."));
        }
      } catch (RuntimeException e) {
        problems.add(Problem.error("extra", "Extra fields are not valid JSON."));
      }
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
