// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.Message;
import com.modcron.node.NodeError;

/**
 * Where a OneDrive or SharePoint drive is and how to point at an item in it. Shared by the Files
 * and Excel nodes.
 */
record DriveRef(String type, String owner) {
  static final java.util.List<String> TYPES =
      java.util.List.of("me", "user", "site", "group", "drive");

  /** The drive's own path, such as {@code /me/drive} or {@code /sites/<id>/drive}. */
  String base(Message in) throws NodeError {
    String t = type == null || type.isBlank() ? "me" : type;
    if (t.equals("me")) {
      return "/me/drive";
    }
    String o = in == null ? (owner == null ? "" : owner.strip()) : Support.text(owner, in);
    if (o.isEmpty()) {
      throw new BadSetting("There is no drive owner (user, site, group or drive id)");
    }
    return switch (t) {
      case "user" -> "/users/" + Support.enc(o) + "/drive";
      case "site" -> "/sites/" + Support.enc(o) + "/drive";
      case "group" -> "/groups/" + Support.enc(o) + "/drive";
      case "drive" -> "/drives/" + Support.enc(o);
      default -> throw new BadSetting("Unknown drive type: " + t);
    };
  }

  /**
   * The address of an item: by path (from the drive's root) if a path is given, else by id, else
   * the root. A path ref ends with a colon when it needs one before a sub-resource, so use {@link
   * #sub} to add one.
   */
  String item(Message in, String itemId, String itemPath) throws NodeError {
    String base = base(in);
    String path = Support.text(itemPath, in);
    if (!path.isEmpty() && !path.equals("/")) {
      return base + "/root:" + encodePath(path);
    }
    String id = Support.text(itemId, in);
    if (!id.isEmpty()) {
      return base + "/items/" + Support.enc(id);
    }
    return base + "/root";
  }

  /** Adds a sub-resource such as {@code /children} or {@code /content} to an item address. */
  static String sub(String item, String sub) {
    return item.contains("/root:") ? item + ":" + sub : item + sub;
  }

  /** The address of a child with a name, for upload. */
  String child(Message in, String itemId, String itemPath, String name) throws NodeError {
    String item = item(in, itemId, itemPath);
    if (item.endsWith("/root")) {
      return item + ":/" + Support.enc(name);
    }
    if (item.contains("/root:")) {
      return item + "/" + Support.enc(name);
    }
    return item + ":/" + Support.enc(name);
  }

  static String encodePath(String path) {
    StringBuilder b = new StringBuilder();
    for (String part : (path.startsWith("/") ? path : "/" + path).split("/")) {
      if (!part.isEmpty()) {
        b.append('/').append(Support.enc(part));
      }
    }
    return b.toString();
  }
}
