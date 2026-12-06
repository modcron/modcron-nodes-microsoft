// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.DraftView;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Small helpers the Microsoft nodes share. */
final class Support {
  private Support() {}

  static final JsonNodeFactory F = JsonNodeFactory.instance;

  static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  /** Renders {{path}} in a field; null and blank stay blank. */
  static String text(String template, Message in) throws NodeError {
    if (blank(template)) {
      return "";
    }
    try {
      return Path.render(template, in).strip();
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path in a field: " + e.getMessage(), e);
    }
  }

  /** Renders {{path}} in a field without trimming it (for message bodies). */
  static String render(String template, Message in) throws NodeError {
    if (template == null) {
      return "";
    }
    try {
      return Path.render(template, in);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path in a field: " + e.getMessage(), e);
    }
  }

  /**
   * Renders the Graph Request node's path field. Usually a path after the API version, rendered
   * with {@link Path#renderUrlPath}: {@code {{path}}} values are encoded, and the result must start
   * with {@code /}, {@code ?} or {@code #}. A whole Graph address is accepted on purpose, in two
   * explicit forms only: text that itself starts with {@code https://} or {@code http://}
   * (rendered with {@link Path#renderUrl}, host rule included), or a field that is one placeholder
   * whose value starts with one (such as a saved {@code @odata.nextLink}). Either way the client
   * then refuses any address that is not on the Graph host ({@link GraphClient#checkAddress}).
   * Empty if the field renders to nothing.
   */
  static String graphPath(String template, Message in) throws NodeError {
    if (blank(template)) {
      return "";
    }
    String t = template.strip();
    try {
      if (isWholeAddress(t)) {
        return Path.renderUrl(t, in).strip();
      }
      if (isOnePlaceholder(t)) {
        String value = Path.render(t, in).strip();
        if (isWholeAddress(value)) {
          return value;
        }
      }
      return Path.renderUrlPath(t, in);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path: " + e.getMessage(), e);
    }
  }

  /** The problems of a Graph Request path field that depend only on its text. */
  static void checkGraphPath(String field, String template, List<Problem> problems) {
    if (blank(template)) {
      return;
    }
    String t = template.strip();
    List<String> found =
        isWholeAddress(t) ? Path.checkUrlTemplate(t) : Path.checkUrlPathTemplate(t);
    found.forEach(p -> problems.add(Problem.error(field, p)));
  }

  private static boolean isWholeAddress(String s) {
    String l = s.toLowerCase(java.util.Locale.ROOT);
    return l.startsWith("https://") || l.startsWith("http://");
  }

  /** Whether a (stripped) template is exactly one {@code {{path}}} or {@code {{{path}}}}. */
  static boolean isOnePlaceholder(String t) {
    if (Path.templatePaths(t).size() != 1) {
      return false;
    }
    if (t.startsWith("{{{")) {
      return t.endsWith("}}}") && t.indexOf("}}}") == t.length() - 3;
    }
    return t.startsWith("{{") && t.endsWith("}}") && t.indexOf("}}") == t.length() - 2;
  }

  /** Renders a field that must not be empty. */
  static String required(String template, Message in, String what) throws NodeError {
    String t = text(template, in);
    if (t.isEmpty()) {
      throw new NodeError("There is no " + what);
    }
    return t;
  }

  /** A path segment: an id or a name, encoded. */
  static String enc(String segment) {
    return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
  }

  /** {@code /me}, or {@code /users/<id or name>} for another mailbox or calendar. */
  static String user(String user, Message in) throws NodeError {
    String u = text(user, in);
    return u.isEmpty() || u.equalsIgnoreCase("me") ? "/me" : "/users/" + enc(u);
  }

  /** Writes a result at the result path (the payload by default). */
  static Message write(Message in, String resultPath, JsonNode result) throws NodeError {
    try {
      return Path.parse(blank(resultPath) ? "payload" : resultPath).write(in, result);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Cannot write the result: " + e.getMessage(), e);
    }
  }

  /** {@code {items: [...], count: n}}. */
  static ObjectNode items(List<JsonNode> items) {
    ObjectNode o = F.objectNode();
    ArrayNode a = o.putArray("items");
    items.forEach(a::add);
    o.put("count", items.size());
    return o;
  }

  /** The result of an operation that gives nothing back. */
  static ObjectNode ok() {
    return F.objectNode().put("ok", true);
  }

  static Map<String, String> query(String... pairs) {
    Map<String, String> q = new LinkedHashMap<>();
    for (int i = 0; i + 1 < pairs.length; i += 2) {
      if (!blank(pairs[i + 1])) {
        q.put(pairs[i], pairs[i + 1]);
      }
    }
    return q;
  }

  /**
   * Parses a JSON object given in a field (after {{path}} rendering); null if the field is empty.
   */
  static ObjectNode jsonObject(String template, Message in, String what) throws NodeError {
    String t = text(template, in);
    if (t.isEmpty()) {
      return null;
    }
    try {
      JsonNode n = GraphClient.JSON.readTree(t);
      if (!n.isObject()) {
        throw new NodeError(what + " must be a JSON object");
      }
      return (ObjectNode) n;
    } catch (tools.jackson.core.JacksonException e) {
      throw new NodeError(what + " is not valid JSON: " + e.getOriginalMessage(), e);
    }
  }

  /** Merges the fields of {@code extra} over {@code body} (extra wins). */
  static ObjectNode merge(ObjectNode body, ObjectNode extra) {
    if (extra != null) {
      extra.properties().forEach(e -> body.set(e.getKey(), e.getValue()));
    }
    return body;
  }

  /** Graph recipient objects for addresses (each address may use {{path}}). */
  static ArrayNode recipients(List<String> addresses, Message in) throws NodeError {
    ArrayNode a = F.arrayNode();
    if (addresses != null) {
      for (String raw : addresses) {
        String address = text(raw, in);
        if (!address.isEmpty()) {
          a.addObject().putObject("emailAddress").put("address", address);
        }
      }
    }
    return a;
  }

  /** Turns a Graph error into a NodeError with the status, code and message. */
  static NodeError fail(GraphException e) {
    return new NodeError(e.describe(), e);
  }

  /** Number of items to fetch, from a field. */
  static int top(Integer top, int fallback) {
    return top == null || top < 1 ? fallback : Math.min(top, 10_000);
  }

  static void checkTemplate(String field, String t, List<Problem> problems) {
    Paths.checkTemplate(field, t, problems);
  }

  static void checkService(String service, DraftView draft, List<Problem> problems) {
    if (blank(service)) {
      problems.add(Problem.error("service", "Choose a Microsoft 365 service."));
    }
  }

  static void checkResultPath(String resultPath, List<Problem> problems) {
    if (!blank(resultPath)) {
      if (!Path.isValid(resultPath)) {
        problems.add(Problem.error("resultPath", "Not a valid path."));
      } else if (!Path.parse(resultPath).root().equals("payload")) {
        problems.add(Problem.error("resultPath", "The result can only be written under payload."));
      }
    }
  }

  /** The base64 of an attachment's bytes. */
  static String base64(byte[] bytes) {
    return java.util.Base64.getEncoder().encodeToString(bytes);
  }
}
