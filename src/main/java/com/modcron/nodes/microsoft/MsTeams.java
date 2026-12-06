// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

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
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "ms-teams",
    name = "Microsoft Teams",
    category = "microsoft-365",
    icon = "brand-teams",
    simulateSafe = false,
    description =
        "Works with Microsoft Teams through Microsoft Graph, one operation at a time: list the"
            + " teams you have joined and their channels, send a message to a channel, reply to a"
            + " channel message, list a channel's messages, list your chats, send a message to a"
            + " chat and list a chat's messages. Text fields may use {{path}}; ids come from a"
            + " path, so the node chains after another Teams or Graph node. The result is written"
            + " to the result path: the Graph resource for one item (a sent message comes back as"
            + " it was created), {items, count} for a list. Anything Graph rejects (no such team,"
            + " channel or chat, no permission, a message that is too long) goes to the error"
            + " output with the status, Graph's error code and its message, and so do a missing id"
            + " or empty message. Throttled calls (429) are repeated after the time Graph asks for;"
            + " after 502, 503 or 504 only reads, deletes and PUTs are repeated, never a send,"
            + " create or change, which may have gone through. Sending really happens even in a"
            + " preview, so this node is not safe to simulate.")
public class MsTeams implements ProcessNode<MsTeams.Config> {

  static final List<String> OPERATIONS =
      List.of(
          "list-teams",
          "list-channels",
          "send-channel-message",
          "reply-to-message",
          "list-channel-messages",
          "list-chats",
          "send-chat-message",
          "list-chat-messages");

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
                "list-teams", "list-channels", "send-channel-message", "reply-to-message",
                "list-channel-messages", "list-chats", "send-chat-message", "list-chat-messages"
              },
              defaultValue = "\"list-teams\"",
              help = "What to do. The fields below say which operations use them.")
          String operation,
      @Field(
              label = "Team id",
              kind = FieldKind.TEXT,
              showWhen =
                  "operation=list-channels|send-channel-message|reply-to-message|list-channel-messages",
              templates = true,
              help =
                  "The team (list-channels, send-channel-message, reply-to-message,"
                      + " list-channel-messages). Find it with list-teams. May use {{path}}.")
          String teamId,
      @Field(
              label = "Channel id",
              kind = FieldKind.TEXT,
              showWhen = "operation=send-channel-message|reply-to-message|list-channel-messages",
              templates = true,
              help =
                  "The channel (send-channel-message, reply-to-message, list-channel-messages)."
                      + " Find it with list-channels. May use {{path}}.")
          String channelId,
      @Field(
              label = "Chat id",
              kind = FieldKind.TEXT,
              showWhen = "operation=send-chat-message|list-chat-messages",
              templates = true,
              help =
                  "The chat (send-chat-message, list-chat-messages). Find it with list-chats. May"
                      + " use {{path}}.")
          String chatId,
      @Field(
              label = "Message id",
              kind = FieldKind.TEXT,
              defaultValue = "\"{{payload.id}}\"",
              showWhen = "operation=reply-to-message",
              templates = true,
              help = "reply-to-message: the channel message to reply to. May use {{path}}.")
          String messageId,
      @Field(
              label = "Message",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=send-channel-message|reply-to-message|send-chat-message",
              templates = true,
              help =
                  "The text to send (send-channel-message, reply-to-message, send-chat-message)."
                      + " May use {{path}}.")
          String content,
      @Field(
              label = "Message type",
              kind = FieldKind.SELECT,
              options = {"text", "html"},
              defaultValue = "\"text\"",
              showWhen = "operation=send-channel-message|reply-to-message|send-chat-message",
              help = "Whether the message is plain text or HTML.")
          String contentType,
      @Field(
              label = "Subject",
              kind = FieldKind.TEXT,
              showWhen = "operation=send-channel-message",
              templates = true,
              help = "send-channel-message: an optional subject line. May use {{path}}.")
          String subject,
      @Field(
              label = "Most items",
              kind = FieldKind.NUMBER,
              defaultValue = "50",
              showWhen =
                  "operation=list-teams|list-channels|list-channel-messages|list-chats|list-chat-messages",
              help = "The most items a list returns.")
          Integer top,
      @Field(
              label = "Extra fields (JSON)",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=send-channel-message|reply-to-message|send-chat-message",
              templates = true,
              help =
                  "Optional. A JSON object merged into the message that is sent to Graph, for"
                      + " mentions, importance, attachments and the like. May use {{path}}.")
          String extra,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = Help.RESULT_PATH)
          String resultPath) {}

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String op = c.operation() == null ? "list-teams" : c.operation();
    if (!OPERATIONS.contains(op)) {
      throw new NodeError("Unknown operation: " + op);
    }
    GraphClient g = GraphClients.of(host, c.service());
    JsonNode result;
    try {
      result = run(op, c, in, g);
    } catch (GraphException e) {
      throw Support.fail(e);
    }
    return Outputs.to("out", Support.write(in, c.resultPath(), result));
  }

  private JsonNode run(String op, Config c, Message in, GraphClient g)
      throws GraphException, NodeError {
    int top = Support.top(c.top(), 50);
    switch (op) {
      case "list-teams" -> {
        return Support.items(g.list("/me/joinedTeams", null, top));
      }
      case "list-channels" -> {
        return Support.items(g.list("/teams/" + team(c, in) + "/channels", null, top));
      }
      case "send-channel-message" -> {
        return g.post(channel(c, in) + "/messages", message(c, in, true));
      }
      case "reply-to-message" -> {
        String id = Support.enc(Support.required(c.messageId(), in, "message id"));
        return g.post(channel(c, in) + "/messages/" + id + "/replies", message(c, in, false));
      }
      case "list-channel-messages" -> {
        return Support.items(
            g.list(
                channel(c, in) + "/messages",
                Support.query("$top", String.valueOf(Math.min(top, 50))),
                top));
      }
      case "list-chats" -> {
        return Support.items(
            g.list("/me/chats", Support.query("$top", String.valueOf(Math.min(top, 50))), top));
      }
      case "send-chat-message" -> {
        return g.post(chat(c, in) + "/messages", message(c, in, false));
      }
      case "list-chat-messages" -> {
        return Support.items(
            g.list(
                chat(c, in) + "/messages",
                Support.query("$top", String.valueOf(Math.min(top, 50))),
                top));
      }
      default -> throw new NodeError("Unknown operation: " + op);
    }
  }

  private static String team(Config c, Message in) throws NodeError {
    return Support.enc(Support.required(c.teamId(), in, "team id"));
  }

  private static String channel(Config c, Message in) throws NodeError {
    return "/teams/"
        + team(c, in)
        + "/channels/"
        + Support.enc(Support.required(c.channelId(), in, "channel id"));
  }

  private static String chat(Config c, Message in) throws NodeError {
    return "/chats/" + Support.enc(Support.required(c.chatId(), in, "chat id"));
  }

  private static ObjectNode message(Config c, Message in, boolean withSubject) throws NodeError {
    String content = Support.render(c.content(), in);
    if (content.isBlank()) {
      throw new NodeError("There is no message to send");
    }
    ObjectNode m = GraphClient.object();
    if (withSubject && !Support.text(c.subject(), in).isEmpty()) {
      m.put("subject", Support.text(c.subject(), in));
    }
    ObjectNode body = m.putObject("body");
    body.put("contentType", "html".equals(c.contentType()) ? "html" : "text");
    body.put("content", content);
    return Support.merge(m, Support.jsonObject(c.extra(), in, "Extra fields"));
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    Support.checkService(c.service(), draft, problems);
    String op = c.operation();
    if (Support.blank(op) || !OPERATIONS.contains(op)) {
      problems.add(Problem.error("operation", "Choose an operation."));
      return problems;
    }
    for (String t :
        new String[] {
          c.teamId(), c.channelId(), c.chatId(), c.messageId(), c.content(), c.subject(), c.extra()
        }) {
      Support.checkTemplate("fields", t, problems);
    }
    boolean channelOp =
        List.of("send-channel-message", "reply-to-message", "list-channel-messages").contains(op);
    if ((channelOp || op.equals("list-channels")) && Support.blank(c.teamId())) {
      problems.add(Problem.error("teamId", "This operation needs a team id."));
    }
    if (channelOp && Support.blank(c.channelId())) {
      problems.add(Problem.error("channelId", "This operation needs a channel id."));
    }
    if (List.of("send-chat-message", "list-chat-messages").contains(op)
        && Support.blank(c.chatId())) {
      problems.add(Problem.error("chatId", "This operation needs a chat id."));
    }
    if (List.of("send-channel-message", "reply-to-message", "send-chat-message").contains(op)
        && Support.blank(c.content())) {
      problems.add(Problem.error("content", "This operation needs a message."));
    }
    if (c.top() != null && c.top() < 1) {
      problems.add(Problem.error("top", "Most items is at least 1."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
