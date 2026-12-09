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
      throw new NodeError("Bad path in a field: " + Why.of(e), e);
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
      throw new NodeError("Bad path in a field: " + Why.of(e), e);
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
      throw new NodeError("Bad path: " + Why.of(e), e);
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
      throw new NodeError("Cannot write the result: " + Why.of(e), e);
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

  /**
   * Graph recipient objects for the entries of a recipient field such as To. An entry written out
   * may hold several addresses: it is split at {@code ;} and {@code ,} (not inside quotes or angle
   * brackets). An entry with {{path}} gives one address, or a JSON list of them ({@link
   * #rendered}).
   * Each part must be one address, {@code a@x.com} or {@code Name <a@x.com>} (the name is sent as
   * the recipient's name); empty parts are left out. A part that is not an address is refused,
   * naming the field and the part, before anything is sent.
   */
  static ArrayNode recipients(String field, List<String> addresses, Message in) throws NodeError {
    ArrayNode a = F.arrayNode();
    if (addresses != null) {
      for (String raw : addresses) {
        List<String> parts =
            raw != null && raw.contains("{{") ? rendered(field, raw, text(raw, in)) : split(raw);
        for (String part : parts) {
          ObjectNode r = recipient(part);
          if (r == null) {
            throw new NodeError(notAnAddress(field, part));
          }
          a.add(r);
        }
      }
    }
    return a;
  }

  /**
   * The parts of an entry that uses {{path}}, as it renders. Text from a message (a form, a
   * webhook) is not split: it is one address, or nothing, so it cannot fan out to everyone it
   * lists. Several come only as a JSON list, each element one address. Text that holds several is
   * refused, saying to give a list.
   */
  static List<String> rendered(String field, String template, String value) throws NodeError {
    String t = value == null ? "" : value.strip();
    List<String> parts = new java.util.ArrayList<>();
    if (t.startsWith("[") && t.endsWith("]")) {
      JsonNode list = null;
      try {
        list = GraphClient.JSON.readTree(t);
      } catch (RuntimeException notJson) {
        // Not a JSON list: one address, as text.
      }
      if (list != null && list.isArray()) {
        for (JsonNode e : list) {
          if (e.isString()) {
            if (!e.asString().isBlank()) {
              parts.add(e.asString().strip());
            }
          } else if (!e.isNull()) {
            parts.add(e.toString()); // refused as not an address, by its JSON
          }
        }
        return parts;
      }
    }
    if (t.isEmpty()) {
      return parts;
    }
    List<String> pieces = split(t);
    if (recipient(t) == null && !(pieces.size() == 1 && pieces.getFirst().equals(t))) {
      List<String> paths = Path.templatePaths(template);
      throw new NodeError(
          "'"
              + field
              + "' from "
              + (paths.isEmpty() ? template.strip() : String.join(", ", paths))
              + " holds more than one address: give a list to send to several");
    }
    parts.add(t);
    return parts;
  }

  /**
   * The parts of an entry of a recipient field: a JSON list's elements (a {{path}} that renders a
   * list), each split again, or the text split at {@code ;} and {@code ,} outside quotes and angle
   * brackets ({@code "Doe, Ann" <a@x.com>} stays one). Stripped; empty parts left out.
   */
  static List<String> split(String entry) {
    List<String> parts = new java.util.ArrayList<>();
    String t = entry == null ? "" : entry.strip();
    if (t.startsWith("[") && t.endsWith("]")) {
      JsonNode list = null;
      try {
        list = GraphClient.JSON.readTree(t);
      } catch (RuntimeException notJson) {
        // Not a JSON list: split as text.
      }
      if (list != null && list.isArray()) {
        for (JsonNode e : list) {
          if (e.isString()) {
            parts.addAll(split(e.asString()));
          } else if (!e.isNull()) {
            parts.add(e.toString()); // refused as not an address, by its JSON
          }
        }
        return parts;
      }
    }
    StringBuilder part = new StringBuilder();
    boolean quoted = false;
    boolean angled = false;
    for (int i = 0; i < t.length(); i++) {
      char ch = t.charAt(i);
      if (ch == '"' && !angled) {
        quoted = !quoted;
      } else if (ch == '<' && !quoted) {
        angled = true;
      } else if (ch == '>' && !quoted) {
        angled = false;
      } else if ((ch == ';' || ch == ',') && !quoted && !angled) {
        addPart(parts, part);
        continue;
      }
      part.append(ch);
    }
    addPart(parts, part);
    return parts;
  }

  private static void addPart(List<String> parts, StringBuilder part) {
    String p = part.toString().strip();
    if (!p.isEmpty()) {
      parts.add(p);
    }
    part.setLength(0);
  }

  /** The words for a part of a recipient field that is not an address. */
  static String notAnAddress(String field, String part) {
    return field
        + ": '"
        + part
        + "' is not an address: give addresses as a@example.com or Name <a@example.com>,"
        + " several in one entry separated by ; or a comma";
  }

  /** A name before an address in angle brackets: {@code Name <a@x.com>}, the name optional. */
  private static final java.util.regex.Pattern NAMED =
      java.util.regex.Pattern.compile("([^<>]*)<([^<>]*)>");

  /**
   * One address: one {@code @} with text on both sides, and no space, comma, semicolon, quote,
   * bracket or angle bracket, which would mean several addresses or a name in it.
   */
  private static final java.util.regex.Pattern ADDRESS =
      java.util.regex.Pattern.compile("[^\\s@,;<>\"()\\[\\]]+@[^\\s@,;<>\"()\\[\\]]+");

  /** Whether a text is exactly one address (no name). */
  static boolean isOneAddress(String s) {
    return s != null && ADDRESS.matcher(s).matches();
  }

  /**
   * The Graph recipient object for one entry, {@code {emailAddress: {address, name?}}}, or null if
   * the entry is not exactly one address.
   */
  static ObjectNode recipient(String entry) {
    String e = entry.strip();
    String name = "";
    String address = e;
    var m = NAMED.matcher(e);
    if (m.matches()) {
      name = m.group(1).strip();
      if (name.length() >= 2 && name.startsWith("\"") && name.endsWith("\"")) {
        name = name.substring(1, name.length() - 1).strip();
      } else if (name.contains("@") || name.contains("\"")) {
        return null; // an address (or a stray quote) before this one, not a name
      }
      address = m.group(2).strip();
    }
    if (!isOneAddress(address)) {
      return null;
    }
    ObjectNode r = F.objectNode();
    ObjectNode ea = r.putObject("emailAddress");
    ea.put("address", address);
    if (!name.isEmpty()) {
      ea.put("name", name);
    }
    return r;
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
