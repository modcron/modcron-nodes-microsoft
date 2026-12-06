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
    id = "ms-todo",
    name = "Microsoft To Do",
    category = "microsoft-365",
    icon = "checklist",
    simulateSafe = false,
    description =
        "Works with Microsoft To Do lists and tasks through Microsoft Graph, one operation at a"
            + " time: list the task lists, create a list, list tasks, get, create, update, complete"
            + " and delete a task. Text fields may use {{path}}; the task id defaults to"
            + " {{payload.id}}, so the node chains after Microsoft To Do In. The result is written"
            + " to the result path: the Graph resource for one item, {items, count} for a list,"
            + " {ok: true} for a delete. Anything Graph rejects goes to the error output with the"
            + " status, Graph's error code and its message, and so do a missing list or task id, a"
            + " create with no title and an update with nothing to change. Throttled calls (429)"
            + " are repeated after the time Graph asks for; after 502, 503 or 504 only reads,"
            + " deletes and PUTs are repeated, never a send, create or change, which may have gone"
            + " through. The operation really happens even in a preview, so this node is not safe"
            + " to simulate.")
public class MsTodo implements ProcessNode<MsTodo.Config> {

  static final List<String> OPERATIONS =
      List.of(
          "list-lists",
          "create-list",
          "list-tasks",
          "get-task",
          "create-task",
          "update-task",
          "complete-task",
          "delete-task");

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
                "list-lists",
                "create-list",
                "list-tasks",
                "get-task",
                "create-task",
                "update-task",
                "complete-task",
                "delete-task"
              },
              defaultValue = "\"list-tasks\"",
              help = "What to do. The fields below say which operations use them.")
          String operation,
      @Field(
              label = "List id",
              kind = FieldKind.TEXT,
              showWhen =
                  "operation=list-tasks|get-task|create-task|update-task|complete-task|delete-task",
              templates = true,
              help =
                  "The task list (every task operation). Find it with list-lists. May use"
                      + " {{path}}.")
          String listId,
      @Field(
              label = "Task id",
              kind = FieldKind.TEXT,
              defaultValue = "\"{{payload.id}}\"",
              showWhen = "operation=get-task|update-task|complete-task|delete-task",
              templates = true,
              help = "The task to work on (get, update, complete, delete). May use {{path}}.")
          String taskId,
      @Field(
              label = "List name",
              kind = FieldKind.TEXT,
              showWhen = "operation=create-list",
              templates = true,
              help = "create-list: the new list's name. May use {{path}}.")
          String listName,
      @Field(
              label = "Title",
              kind = FieldKind.TEXT,
              showWhen = "operation=create-task|update-task",
              templates = true,
              help = "create-task, update-task: the task's title. May use {{path}}.")
          String title,
      @Field(
              label = "Notes",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=create-task|update-task",
              templates = true,
              help = "create-task, update-task: the task's notes. May use {{path}}.")
          String notes,
      @Field(
              label = "Due date",
              kind = FieldKind.TEXT,
              showWhen = "operation=create-task|update-task",
              templates = true,
              help =
                  "create-task, update-task: a date such as 2026-12-31, or a date and time such as"
                      + " 2026-12-31T17:00:00 (in the time zone below). May use {{path}}.")
          String dueDate,
      @Field(
              label = "Time zone",
              kind = FieldKind.TEXT,
              defaultValue = "\"UTC\"",
              showWhen = "operation=create-task|update-task",
              help = "The time zone of the due date.")
          String timeZone,
      @Field(
              label = "Importance",
              kind = FieldKind.SELECT,
              options = {"unchanged", "low", "normal", "high"},
              defaultValue = "\"unchanged\"",
              showWhen = "operation=create-task|update-task",
              help = "create-task, update-task: the task's importance.")
          String importance,
      @Field(
              label = "Status",
              kind = FieldKind.SELECT,
              options = {
                "unchanged",
                "notStarted",
                "inProgress",
                "completed",
                "waitingOnOthers",
                "deferred"
              },
              defaultValue = "\"unchanged\"",
              showWhen = "operation=create-task|update-task",
              help = "create-task, update-task: the task's status.")
          String status,
      @Field(
              label = "Filter",
              kind = FieldKind.TEXT,
              showWhen = "operation=list-tasks",
              templates = true,
              help =
                  "list-tasks: an OData filter, for example status ne 'completed'. May use"
                      + " {{path}}.")
          String filter,
      @Field(
              label = "Most items",
              kind = FieldKind.NUMBER,
              defaultValue = "100",
              showWhen = "operation=list-lists|list-tasks",
              help = "The most items a list returns.")
          Integer top,
      @Field(
              label = "Extra fields (JSON)",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=create-task|update-task",
              templates = true,
              help =
                  "Optional. A JSON object merged into the task that is sent to Graph, for"
                      + " reminders, recurrence, categories and the like. May use {{path}}.")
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
    String op = c.operation() == null ? "list-tasks" : c.operation();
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
    switch (op) {
      case "list-lists" -> {
        return Support.items(
            g.list(
                "/me/todo/lists", Support.query("$top", String.valueOf(Math.min(top, 100))), top));
      }
      case "create-list" -> {
        ObjectNode body = GraphClient.object();
        body.put("displayName", Support.required(c.listName(), in, "list name"));
        return g.post("/me/todo/lists", body);
      }
      case "list-tasks" -> {
        return Support.items(
            g.list(
                list(c, in) + "/tasks",
                Support.query(
                    "$top",
                    String.valueOf(Math.min(top, 100)),
                    "$filter",
                    Support.text(c.filter(), in)),
                top));
      }
      case "get-task" -> {
        return g.get(task(c, in), null);
      }
      case "create-task" -> {
        ObjectNode body = task(c, in, true);
        return g.post(list(c, in) + "/tasks", body);
      }
      case "update-task" -> {
        ObjectNode body = task(c, in, false);
        if (body.isEmpty()) {
          throw new NodeError("There is nothing to update");
        }
        return g.patch(task(c, in), body);
      }
      case "complete-task" -> {
        ObjectNode body = GraphClient.object();
        body.put("status", "completed");
        return g.patch(task(c, in), body);
      }
      case "delete-task" -> {
        g.delete(task(c, in));
        return Support.ok();
      }
      default -> throw new NodeError("Unknown operation: " + op);
    }
  }

  private static String list(Config c, Message in) throws NodeError {
    return "/me/todo/lists/" + Support.enc(Support.required(c.listId(), in, "list id"));
  }

  private static String task(Config c, Message in) throws NodeError {
    return list(c, in) + "/tasks/" + Support.enc(Support.required(c.taskId(), in, "task id"));
  }

  private static ObjectNode task(Config c, Message in, boolean create) throws NodeError {
    ObjectNode t = GraphClient.object();
    String title = Support.text(c.title(), in);
    if (create && title.isEmpty()) {
      throw new NodeError("There is no title");
    }
    if (!title.isEmpty()) {
      t.put("title", title);
    }
    String notes = Support.render(c.notes(), in);
    if (!notes.isBlank()) {
      ObjectNode b = t.putObject("body");
      b.put("contentType", "text");
      b.put("content", notes);
    }
    String due = Support.text(c.dueDate(), in);
    if (!due.isEmpty()) {
      ObjectNode d = t.putObject("dueDateTime");
      d.put("dateTime", due.length() <= 10 ? due + "T00:00:00" : due);
      d.put("timeZone", Support.blank(c.timeZone()) ? "UTC" : c.timeZone().strip());
    }
    if (!Support.blank(c.importance()) && !c.importance().equals("unchanged")) {
      t.put("importance", c.importance());
    }
    if (!Support.blank(c.status()) && !c.status().equals("unchanged")) {
      t.put("status", c.status());
    }
    return Support.merge(t, Support.jsonObject(c.extra(), in, "Extra fields"));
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
          c.listId(),
          c.taskId(),
          c.listName(),
          c.title(),
          c.notes(),
          c.dueDate(),
          c.filter(),
          c.extra()
        }) {
      Support.checkTemplate("fields", t, problems);
    }
    if (!List.of("list-lists", "create-list").contains(op) && Support.blank(c.listId())) {
      problems.add(Problem.error("listId", "This operation needs a list id."));
    }
    if (op.equals("create-list") && Support.blank(c.listName())) {
      problems.add(Problem.error("listName", "Create-list needs a name."));
    }
    if (op.equals("create-task") && Support.blank(c.title())) {
      problems.add(Problem.error("title", "Create-task needs a title."));
    }
    if (c.top() != null && c.top() < 1) {
      problems.add(Problem.error("top", "Most items is at least 1."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
