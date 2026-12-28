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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "ms-graph",
    name = "Microsoft Graph Request",
    category = "microsoft-365",
    icon = "api",
    simulateSafe = false,
    description =
        "Makes any call to Microsoft Graph: the way to reach everything the other Microsoft nodes"
            + " do not cover, including $batch. Give a method, a path such as /me/drive/recent (or"
            + " a whole Graph address), a query, headers and a JSON body, or the bytes of an"
            + " attachment as the body. All text fields may use {{path}}; in the path, values are"
            + " encoded (write {{{path}}} for a value that is itself a path). The access token is"
            + " only ever sent to the Graph host. The answer's JSON is written to the result path"
            + " (or, with 'Whole answer', status, headers and body); an answer that is not JSON,"
            + " such as a file, is added to the message as an attachment, named response and with"
            + " the content type the answer gives, unless 'Attachment name' or 'Attachment content"
            + " type' say otherwise; the result gives its name. With"
            + " 'Follow paging' on, a GET collection is read page after page (up to 'Most items')"
            + " and written as {items, count}. Anything Graph rejects goes to the error output with"
            + " the status, Graph's error code and its message, and so do a missing path, a body"
            + " that is not valid JSON and a missing attachment. Throttled calls (429) are repeated"
            + " after the time Graph asks for; after 502, 503 or 504 only reads, deletes and PUTs"
            + " are repeated, never a send, create or change, which may have gone through. The call"
            + " really happens even in a preview, so this node is not safe to simulate.")
public class MsGraph implements ProcessNode<MsGraph.Config> {

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "microsoft-365",
              required = true,
              help = Help.SERVICE)
          String service,
      @Field(
              label = "Method",
              kind = FieldKind.TEXT,
              options = {"GET", "POST", "PUT", "PATCH", "DELETE"},
              defaultValue = "\"GET\"",
              help = "The HTTP method.")
          String method,
      @Field(
              label = "Path",
              kind = FieldKind.TEXT,
              required = true,
              templates = true,
              help =
                  "A path after the API version, starting with /, for example /me/messages or"
                      + " /me/messages/{{payload.id}}. Values of {{path}} are encoded, so an id"
                      + " with / or + stays one piece; a path taken from the message needs"
                      + " {{{payload.path}}}, and a field that is only a placeholder must still"
                      + " give /... Or a whole Graph address (such as an @odata.nextLink):"
                      + " typed, or as the only placeholder; it must be on the Graph host.")
          String path,
      @Field(
              label = "API version",
              kind = FieldKind.SELECT,
              options = {"v1.0", "beta"},
              defaultValue = "\"v1.0\"",
              help = "v1.0 is the stable API. beta has newer calls that may change.")
          String apiVersion,
      @Field(
              label = "Query",
              kind = FieldKind.KEY_VALUE,
              templates = true,
              help =
                  "Query parameters, for example $filter or $top. Values may use {{path}} and are"
                      + " encoded for you.")
          Map<String, String> query,
      @Field(
              label = "Headers",
              kind = FieldKind.KEY_VALUE,
              templates = true,
              help =
                  "Extra request headers, for example ConsistencyLevel: eventual. May use"
                      + " {{path}}.")
          Map<String, String> headers,
      @Field(
              label = "Body (JSON)",
              kind = FieldKind.MULTILINE,
              templates = true,
              showWhen = "method=POST|PUT|PATCH",
              help =
                  "The request body as JSON, for POST, PUT and PATCH. May use {{path}}. Ignored"
                      + " when a body attachment is set.")
          String body,
      @Field(
              label = "Body attachment",
              kind = FieldKind.TEXT,
              showWhen = "method=POST|PUT|PATCH",
              help =
                  "The name of an attachment of the incoming message to send as the raw body, for"
                      + " example to upload a file with PUT.")
          String bodyAttachment,
      @Field(
              label = "Body content type",
              kind = FieldKind.TEXT,
              showWhen = "method=POST|PUT|PATCH",
              help =
                  "The content type of the body attachment. Leave empty to use the attachment's"
                      + " own.")
          String bodyContentType,
      @Field(
              label = "Follow paging",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "method=GET",
              help = "For GET: follow @odata.nextLink and collect the items of every page.")
          Boolean followPaging,
      @Field(
              label = "Most items",
              kind = FieldKind.NUMBER,
              defaultValue = "1000",
              showWhen = "followPaging=true",
              help = "With 'Follow paging': stop after this many items.")
          Integer maxItems,
      @Field(
              label = "Whole answer",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "Write {status, headers, body} instead of just the body.")
          Boolean wholeAnswer,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = Help.RESULT_PATH)
          String resultPath,
      @Field(
              label = "Attachment name",
              kind = FieldKind.TEXT,
              templates = true,
              defaultValue = "\"response\"",
              help =
                  "The name of the attachment made from an answer that is not JSON, such as a"
                      + " file, for example {{payload.subject}}.eml. May contain a path in double"
                      + " braces, such as {{payload.subject}}, read from the incoming message. Left"
                      + " empty, the name is response. A name that is empty once the paths are"
                      + " filled in, has a control character such as a newline, or is longer than"
                      + " 255 bytes in UTF-8 goes to the error output before Graph is called. An"
                      + " attachment of the same name on the message is replaced.")
          String attachmentName,
      @Field(
              label = "Attachment content type",
              kind = FieldKind.TEXT,
              help =
                  "The content type of that attachment, for example message/rfc822 for a mail."
                      + " Leave empty to use the answer's own.")
          String attachmentContentType) {}

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String method = Support.blank(c.method()) ? "GET" : c.method().toUpperCase();
    if (!List.of("GET", "POST", "PUT", "PATCH", "DELETE").contains(method)) {
      throw new NodeError("Unknown method: " + c.method());
    }
    String path = Support.graphPath(c.path(), in);
    if (path.isEmpty()) {
      throw new NodeError("There is no path");
    }
    // Before the call: a bad path or name must not fail after Graph has already acted.
    String attachmentName =
        Support.blank(c.attachmentName())
            ? "response"
            : checkedAttachmentName(Support.text(c.attachmentName(), in));
    GraphClient g = GraphClients.of(host, c.service(), "beta".equals(c.apiVersion()));
    Map<String, String> query = new LinkedHashMap<>();
    if (c.query() != null) {
      for (Map.Entry<String, String> e : c.query().entrySet()) {
        query.put(e.getKey(), Support.text(e.getValue(), in));
      }
    }
    Map<String, String> headers = new LinkedHashMap<>();
    if (c.headers() != null) {
      for (Map.Entry<String, String> e : c.headers().entrySet()) {
        headers.put(e.getKey(), Support.text(e.getValue(), in));
      }
    }
    byte[] body = null;
    String contentType = null;
    if (!Support.blank(c.bodyAttachment())) {
      Attachment a = in.attachments().get(c.bodyAttachment());
      if (a == null) {
        throw new NodeError("The message has no attachment named " + c.bodyAttachment());
      }
      body = a.copyBytes();
      contentType =
          !Support.blank(c.bodyContentType())
              ? c.bodyContentType()
              : a.contentType() == null ? "application/octet-stream" : a.contentType();
    } else if (!Support.blank(c.body())) {
      String text = Support.render(c.body(), in);
      try {
        GraphClient.JSON.readTree(text);
      } catch (tools.jackson.core.JacksonException e) {
        throw new NodeError("The body is not valid JSON: " + e.getOriginalMessage(), e);
      }
      body = text.getBytes(StandardCharsets.UTF_8);
      contentType = "application/json";
    }

    Message out = in;
    JsonNode result;
    try {
      if (Boolean.TRUE.equals(c.followPaging()) && method.equals("GET")) {
        int max = Support.top(c.maxItems(), 1000);
        result = Support.items(g.list(path, query, headers, max));
      } else {
        GraphClient.Raw raw = g.raw(method, path, query, headers, body, contentType);
        String type = raw.headers().getOrDefault("content-type", "");
        JsonNode answer;
        if (raw.body().length == 0) {
          answer = Boolean.TRUE.equals(c.wholeAnswer()) ? null : Support.ok();
        } else if (type.isEmpty() || type.contains("json")) {
          answer = raw.answer();
        } else {
          String attachmentType =
              Support.blank(c.attachmentContentType()) ? type : c.attachmentContentType().strip();
          out = out.withAttachment(attachmentName, attachmentType, raw.body());
          ObjectNode meta = GraphClient.object();
          meta.put("contentType", attachmentType);
          meta.put("size", raw.body().length);
          meta.put("attachment", attachmentName);
          answer = meta;
        }
        if (Boolean.TRUE.equals(c.wholeAnswer())) {
          ObjectNode whole = GraphClient.object();
          whole.put("status", raw.status());
          ObjectNode h = whole.putObject("headers");
          raw.headers().forEach(h::put);
          whole.set("body", answer == null ? Support.F.nullNode() : answer);
          result = whole;
        } else {
          result = answer;
        }
      }
    } catch (GraphException e) {
      throw Support.fail(e);
    }
    return Outputs.to("out", Support.write(out, c.resultPath(), result));
  }

  /** The name as given, or a refusal in words. A slash or backslash is a plain character in it. */
  private static String checkedAttachmentName(String name) throws NodeError {
    if (name.isEmpty()) {
      throw new NodeError("The attachment name is empty");
    }
    if (name.chars().anyMatch(Character::isISOControl)) {
      throw new NodeError("The attachment name has a control character, such as a newline");
    }
    int bytes = name.getBytes(StandardCharsets.UTF_8).length;
    if (bytes > 255) {
      throw new NodeError(
          "The attachment name is " + bytes + " bytes long in UTF-8; the most is 255 bytes");
    }
    return name;
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    if (Support.blank(c.path())) {
      problems.add(Problem.error("path", "A path is required."));
    }
    Support.checkGraphPath("path", c.path(), problems);
    Support.checkTemplate("body", c.body(), problems);
    Support.checkTemplate("attachmentName", c.attachmentName(), problems);
    if (c.query() != null) {
      c.query().values().forEach(v -> Support.checkTemplate("query", v, problems));
    }
    if (c.headers() != null) {
      c.headers().values().forEach(v -> Support.checkTemplate("headers", v, problems));
    }
    if (c.method() != null
        && !List.of("GET", "POST", "PUT", "PATCH", "DELETE").contains(c.method().toUpperCase())) {
      problems.add(Problem.error("method", "Unknown method: " + c.method()));
    }
    if (!Support.blank(c.body()) && !c.body().contains("{{") && Support.blank(c.bodyAttachment())) {
      try {
        GraphClient.JSON.readTree(c.body());
      } catch (RuntimeException e) {
        problems.add(Problem.error("body", "The body is not valid JSON."));
      }
    }
    if (c.maxItems() != null && c.maxItems() < 1) {
      problems.add(Problem.error("maxItems", "Most items is at least 1."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
