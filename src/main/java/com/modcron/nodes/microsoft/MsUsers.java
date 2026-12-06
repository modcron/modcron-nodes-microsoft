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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

@NodeType(
    id = "ms-users",
    name = "Microsoft Users and Groups",
    category = "microsoft-365",
    icon = "users",
    simulateSafe = false,
    description =
        "Reads people and groups from the directory through Microsoft Graph, one operation at a"
            + " time: get me, get a user, list users, list groups, get a group, list the members of"
            + " a group, and list a user's groups. Text fields may use {{path}}. The result is"
            + " written to the result path: the Graph resource for one item, {items, count} for a"
            + " list. Anything Graph rejects (not found, no permission) goes to the error output"
            + " with the status, Graph's error code and its message, and so do a missing id."
            + " Throttled calls (429) are repeated after the time Graph asks for; after 502, 503 or"
            + " 504 only reads, deletes and PUTs are repeated, never a send, create or change,"
            + " which may have gone through. The calls only read, but they really happen even in a"
            + " preview, so this node is not safe to simulate.")
public class MsUsers implements ProcessNode<MsUsers.Config> {

  static final List<String> OPERATIONS =
      List.of(
          "get-me",
          "get-user",
          "list-users",
          "list-groups",
          "get-group",
          "list-group-members",
          "list-user-groups");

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
                "get-me",
                "get-user",
                "list-users",
                "list-groups",
                "get-group",
                "list-group-members",
                "list-user-groups"
              },
              defaultValue = "\"get-me\"",
              help = "What to do. The fields below say which operations use them.")
          String operation,
      @Field(
              label = "User id or address",
              kind = FieldKind.TEXT,
              defaultValue = "\"{{payload.id}}\"",
              showWhen = "operation=get-user|list-user-groups",
              templates = true,
              help =
                  "get-user and list-user-groups: the user's id or sign-in name. May use {{path}}.")
          String userId,
      @Field(
              label = "Group id",
              kind = FieldKind.TEXT,
              defaultValue = "\"{{payload.id}}\"",
              showWhen = "operation=get-group|list-group-members",
              templates = true,
              help = "get-group and list-group-members: the group's id. May use {{path}}.")
          String groupId,
      @Field(
              label = "Search",
              kind = FieldKind.TEXT,
              showWhen = "operation=list-users|list-groups",
              templates = true,
              help =
                  "list-users, list-groups: find by name, for example displayName:Anna. Graph's"
                      + " search syntax. May use {{path}}.")
          String search,
      @Field(
              label = "Filter",
              kind = FieldKind.TEXT,
              showWhen = "operation=list-users|list-groups|list-group-members",
              templates = true,
              help =
                  "list-users, list-groups, list-group-members: an OData filter, for example"
                      + " accountEnabled eq true. May use {{path}}.")
          String filter,
      @Field(
              label = "Fields",
              kind = FieldKind.TEXT,
              help =
                  "Optional. Comma-separated fields to fetch, for example"
                      + " id,displayName,mail,jobTitle. Leave empty for Graph's usual set.")
          String select,
      @Field(
              label = "Most items",
              kind = FieldKind.NUMBER,
              defaultValue = "100",
              showWhen = "operation=list-users|list-groups|list-group-members|list-user-groups",
              help = "The most items a list returns.")
          Integer top,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = Help.RESULT_PATH)
          String resultPath) {}

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String op = c.operation() == null ? "get-me" : c.operation();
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
    int top = Support.top(c.top(), 100);
    Map<String, String> q =
        new LinkedHashMap<>(
            Support.query("$select", c.select() == null ? null : c.select().strip()));
    String search = Support.text(c.search(), in);
    Map<String, String> headers = null;
    if (!search.isEmpty() && (op.equals("list-users") || op.equals("list-groups"))) {
      q.put("$search", "\"" + search.replace("\"", "") + "\"");
      q.put("$count", "true");
      headers = Map.of("ConsistencyLevel", "eventual");
    }
    String filter = Support.text(c.filter(), in);
    if (!filter.isEmpty()) {
      q.put("$filter", filter);
      if (headers == null && !op.equals("list-group-members")) {
        // Some filters on directory objects need advanced queries.
        headers = Map.of("ConsistencyLevel", "eventual");
        q.put("$count", "true");
      }
    }
    q.put("$top", String.valueOf(Math.min(top, 100)));
    switch (op) {
      case "get-me" -> {
        return g.get(
            "/me", Support.query("$select", c.select() == null ? null : c.select().strip()));
      }
      case "get-user" -> {
        return g.get(
            "/users/" + Support.enc(Support.required(c.userId(), in, "user id")),
            Support.query("$select", c.select() == null ? null : c.select().strip()));
      }
      case "list-users" -> {
        return Support.items(g.list("/users", q, headers, top));
      }
      case "list-groups" -> {
        return Support.items(g.list("/groups", q, headers, top));
      }
      case "get-group" -> {
        return g.get(
            "/groups/" + Support.enc(Support.required(c.groupId(), in, "group id")),
            Support.query("$select", c.select() == null ? null : c.select().strip()));
      }
      case "list-group-members" -> {
        String id = Support.enc(Support.required(c.groupId(), in, "group id"));
        return Support.items(g.list("/groups/" + id + "/members", q, headers, top));
      }
      case "list-user-groups" -> {
        String id = Support.enc(Support.required(c.userId(), in, "user id"));
        return Support.items(
            g.list(
                "/users/" + id + "/memberOf",
                Support.query("$top", String.valueOf(Math.min(top, 100))),
                top));
      }
      default -> throw new NodeError("Unknown operation: " + op);
    }
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    Support.checkService(c.service(), draft, problems);
    if (Support.blank(c.operation()) || !OPERATIONS.contains(c.operation())) {
      problems.add(Problem.error("operation", "Choose an operation."));
      return problems;
    }
    for (String t : new String[] {c.userId(), c.groupId(), c.search(), c.filter()}) {
      Support.checkTemplate("fields", t, problems);
    }
    if (c.top() != null && c.top() < 1) {
      problems.add(Problem.error("top", "Most items is at least 1."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
