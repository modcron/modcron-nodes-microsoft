// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.DraftView;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Keeps a value filled in from a message under the place the flow's author wrote. The text of a
 * field that is written out counts as the author's, and so do {@code {{vars.…}}} and {@code
 * {{secrets.…}}}: nobody sends those in a message.
 */
final class FilledIn {
  private FilledIn() {}

  /** A drive letter, or the two slashes or backslashes before a host. */
  private static final Pattern NEW_ROOT = Pattern.compile("\\s*([A-Za-z]:|[/\\\\]{2})");

  /**
   * Refuses, in words naming the field and the value's source, a value from the message that brings
   * a {@code ..} segment (also one made together with the text around it), or that starts a new
   * root after the author's text. A leading {@code /} there stays under that text. A field that
   * begins with the value may name any place: {@link #warnIfOutsidersChoose} says so in the draft.
   */
  static void check(String field, String template, Message in) throws NodeError {
    if (Support.blank(template)) {
      return;
    }
    StringBuilder whole = new StringBuilder();
    StringBuilder authors = new StringBuilder(); // the same, each value from the message as an x
    List<String> sources = new ArrayList<>();
    List<String> climbing = new ArrayList<>();
    boolean afterAuthorsText = false;
    for (String piece : pieces(template.strip())) {
      String text = Support.render(piece, in);
      whole.append(text);
      String source = source(piece);
      if (source == null) {
        authors.append(text);
        afterAuthorsText |= !text.isEmpty();
        continue;
      }
      authors.append('x');
      sources.add(source);
      if (climbs(text) > 0) {
        climbing.add(source);
      }
      if (afterAuthorsText && NEW_ROOT.matcher(text).lookingAt()) {
        throw new NodeError(
            "'"
                + field
                + "' from "
                + source
                + " starts with a drive letter or a host: after other text, a value from the"
                + " message can only name something under it");
      }
    }
    if (climbs(whole) > climbs(authors)) {
      throw new NodeError(
          "'"
              + field
              + "' from "
              + String.join(", ", climbing.isEmpty() ? sources : climbing)
              + " holds a '..' segment: a value from the message cannot point to a folder above");
    }
  }

  /** Warns when a field begins with a value from the message and someone outside can write it. */
  static void warnIfOutsidersChoose(
      String field, String label, String template, DraftView draft, List<Problem> problems) {
    if (draft == null || Support.blank(template) || !beginsWithAValue(template.strip())) {
      return;
    }
    List<String> triggers = draft.outsideInputTriggersUpstream();
    if (!triggers.isEmpty()) {
      problems.add(
          Problem.warning(
              field,
              label
                  + " begins with a value from the message, and the message comes from "
                  + String.join(", ", triggers)
                  + ", where someone outside the server wrote it. They can choose any place in the"
                  + " drive. Begin it with a fixed folder, such as /Inbox/{{payload.name}}."));
    }
  }

  private static boolean beginsWithAValue(String template) {
    try {
      return source(pieces(template).getFirst()) != null;
    } catch (IllegalArgumentException badPath) {
      return false; // the draft check of the template says what is wrong with it
    }
  }

  /**
   * How many segments are {@code ..}, between slashes or backslashes. A segment's parameter ({@code
   * ;x}, {@code :x}, also percent-encoded) does not count: a server or proxy may drop it and be left
   * with the {@code ..}.
   */
  private static long climbs(CharSequence text) {
    return Pattern.compile("[/\\\\]")
        .splitAsStream(text)
        .map(segment -> segment.replaceFirst("(?is)(;|:|%3a|%3b).*", ""))
        .filter(segment -> segment.strip().equals(".."))
        .count();
  }

  /** The path of a placeholder that reads the message; null for text, variables and secrets. */
  private static String source(String piece) {
    if (!piece.startsWith("{{")) {
      return null;
    }
    String path = Path.templatePaths(piece).getFirst();
    String root = Path.parse(path).root();
    return root.equals("vars") || root.equals("secrets") ? null : path;
  }

  /** A template's placeholders and the text between them, as {@link Path#render} reads it. */
  private static List<String> pieces(String template) {
    List<String> pieces = new ArrayList<>();
    int from = 0;
    int i = 0;
    while (i < template.length()) {
      if (template.startsWith("\\{{", i)) {
        i += 3;
      } else if (template.startsWith("{{", i)) {
        String close = template.startsWith("{{{", i) ? "}}}" : "}}";
        int end = template.indexOf(close, i + close.length());
        if (end < 0) {
          break; // rendering the rest says that it is not closed
        }
        if (i > from) {
          pieces.add(template.substring(from, i));
        }
        from = end + close.length();
        pieces.add(template.substring(i, from));
        i = from;
      } else {
        i++;
      }
    }
    if (from < template.length()) {
      pieces.add(template.substring(from));
    }
    return pieces;
  }
}
