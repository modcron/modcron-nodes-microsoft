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
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "ms-planner",
    name = "Microsoft Planner",
    category = "microsoft-365",
    icon = "layout-kanban",
    simulateSafe = false,
    description =
        "Works with Microsoft Planner plans and tasks through Microsoft Graph, one operation at a"
            + " time: list plans (yours, or a group's), list a plan's buckets, list tasks (a"
            + " plan's, or all assigned to you), get, create, update, complete and delete a task."
            + " Update, complete and delete read the task first to get the version tag Planner"
            + " requires. Text fields may use {{path}}; the task id defaults to {{payload.id}}. The"
            + " result is written to the result path: the Graph resource for one item, {items,"
            + " count} for a list, {ok: true} for a delete. Anything Graph rejects (no such plan, a"
            + " task changed by someone else in between, no permission) goes to the error output"
            + " with the status, Graph's error code and its message, and so do a missing id, a"
            + " create with no title, plan or bucket and an update with nothing to change."
            + " Throttled calls (429) are repeated after the time Graph asks for; after 502, 503 or"
            + " 504 only reads, deletes and PUTs are repeated, never a send, create or change,"
            + " which may have gone through. The operation really happens even in a preview, so"
            + " this node is not safe to simulate.")
public class MsPlanner implements ProcessNode<MsPlanner.Config> {

  static final List<String> OPERATIONS =
      List.of(
          "list-plans",
          "list-buckets",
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
                "list-plans",
                "list-buckets",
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
              label = "Group id",
              kind = FieldKind.TEXT,
              showWhen = "operation=list-plans",
              templates = true,
              help = "list-plans: list the plans of this group instead of yours. May use {{path}}.")
          String groupId,
      @Field(
              label = "Plan id",
              kind = FieldKind.TEXT,
              showWhen = "operation=list-buckets|list-tasks|create-task",
              templates = true,
              help =
                  "The plan (list-buckets, create-task; list-tasks lists the tasks assigned to you"
                      + " when it is empty). May use {{path}}.")
          String planId,
      @Field(
              label = "Bucket id",
              kind = FieldKind.TEXT,
              showWhen = "operation=create-task|update-task",
              templates = true,
              help =
                  "create-task, update-task: the bucket. Find it with list-buckets. May use"
                      + " {{path}}.")
          String bucketId,
      @Field(
              label = "Task id",
              kind = FieldKind.TEXT,
              defaultValue = "\"{{payload.id}}\"",
              showWhen = "operation=get-task|update-task|complete-task|delete-task",
              templates = true,
              help = "The task to work on (get, update, complete, delete). May use {{path}}.")
          String taskId,
      @Field(
              label = "Title",
              kind = FieldKind.TEXT,
              showWhen = "operation=create-task|update-task",
              templates = true,
              help = "create-task, update-task. May use {{path}}.")
          String title,
      @Field(
              label = "Assign to",
              kind = FieldKind.LIST,
              showWhen = "operation=create-task|update-task",
              templates = true,
              help =
                  "create-task, update-task: user ids to assign the task to. Each may use"
                      + " {{path}}.")
          List<String> assignees,
      @Field(
              label = "Due date",
              kind = FieldKind.TEXT,
              showWhen = "operation=create-task|update-task",
              templates = true,
              help =
                  "create-task, update-task: an ISO date and time such as 2026-12-31T17:00:00Z, or"
                      + " a date such as 2026-12-31 (taken as midnight UTC). May use {{path}}.")
          String dueDate,
      @Field(
              label = "Percent complete",
              kind = FieldKind.NUMBER,
              showWhen = "operation=create-task|update-task",
              help =
                  "create-task, update-task: 0 to 100. Leave empty to keep it. complete-task sets"
                      + " 100.")
          Integer percentComplete,
      @Field(
              label = "Most items",
              kind = FieldKind.NUMBER,
              defaultValue = "100",
              showWhen = "operation=list-plans|list-buckets|list-tasks",
              help = "The most items a list returns.")
          Integer top,
      @Field(
              label = "Extra fields (JSON)",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=create-task|update-task",
              templates = true,
              help =
                  "Optional. A JSON object merged into the task that is sent to Graph, for"
                      + " priority, start date, categories and the like. May use {{path}}.")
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
    Map<String, String> prefer = Map.of("Prefer", "return=representation");
    switch (op) {
      case "list-plans" -> {
        String group = Support.text(c.groupId(), in);
        String path =
            group.isEmpty()
                ? "/me/planner/plans"
                : "/groups/" + Support.enc(group) + "/planner/plans";
        return Support.items(g.list(path, null, top));
      }
      case "list-buckets" -> {
        return Support.items(g.list("/planner/plans/" + plan(c, in) + "/buckets", null, top));
      }
      case "list-tasks" -> {
        String plan = Support.text(c.planId(), in);
        String path =
            plan.isEmpty() ? "/me/planner/tasks" : "/planner/plans/" + Support.enc(plan) + "/tasks";
        return Support.items(g.list(path, null, top));
      }
      case "get-task" -> {
        return g.get(task(c, in), null);
      }
      case "create-task" -> {
        ObjectNode body = fields(c, in, true);
        body.put("planId", Support.required(c.planId(), in, "plan id"));
        return g.call("POST", "/planner/tasks", null, prefer, body);
      }
      case "update-task" -> {
        ObjectNode body = fields(c, in, false);
        if (!Support.blank(c.bucketId())) {
          body.put("bucketId", Support.text(c.bucketId(), in));
        }
        if (body.isEmpty()) {
          throw new NodeError("There is nothing to update");
        }
        return patch(g, c, in, body, prefer);
      }
      case "complete-task" -> {
        ObjectNode body = GraphClient.object();
        body.put("percentComplete", 100);
        return patch(g, c, in, body, prefer);
      }
      case "delete-task" -> {
        String etag = g.get(task(c, in), null).path("@odata.etag").asString("");
        g.call("DELETE", task(c, in), null, Map.of("If-Match", etag), null);
        return Support.ok();
      }
      default -> throw new NodeError("Unknown operation: " + op);
    }
  }

  /** Planner needs the task's current version tag in If-Match. */
  private static JsonNode patch(
      GraphClient g, Config c, Message in, ObjectNode body, Map<String, String> prefer)
      throws GraphException, NodeError {
    String path = task(c, in);
    String etag = g.get(path, null).path("@odata.etag").asString("");
    Map<String, String> headers = new java.util.LinkedHashMap<>(prefer);
    headers.put("If-Match", etag);
    return g.call("PATCH", path, null, headers, body);
  }

  private static String plan(Config c, Message in) throws NodeError {
    return Support.enc(Support.required(c.planId(), in, "plan id"));
  }

  private static String task(Config c, Message in) throws NodeError {
    return "/planner/tasks/" + Support.enc(Support.required(c.taskId(), in, "task id"));
  }

  private static ObjectNode fields(Config c, Message in, boolean create) throws NodeError {
    ObjectNode t = GraphClient.object();
    String title = Support.text(c.title(), in);
    if (create && title.isEmpty()) {
      throw new NodeError("There is no title");
    }
    if (!title.isEmpty()) {
      t.put("title", title);
    }
    if (create) {
      t.put("bucketId", Support.required(c.bucketId(), in, "bucket id"));
    }
    String due = Support.text(c.dueDate(), in);
    if (!due.isEmpty()) {
      t.put("dueDateTime", due.length() <= 10 ? due + "T00:00:00Z" : due);
    }
    if (c.percentComplete() != null) {
      t.put("percentComplete", Math.max(0, Math.min(100, c.percentComplete())));
    }
    if (c.assignees() != null && !c.assignees().isEmpty()) {
      ObjectNode assignments = t.putObject("assignments");
      for (String a : c.assignees()) {
        String id = Support.text(a, in);
        if (!id.isEmpty()) {
          ObjectNode x = assignments.putObject(id);
          x.put("@odata.type", "#microsoft.graph.plannerAssignment");
          x.put("orderHint", " !");
        }
      }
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
          c.groupId(), c.planId(), c.bucketId(), c.taskId(), c.title(), c.dueDate(), c.extra()
        }) {
      Support.checkTemplate("fields", t, problems);
    }
    if (List.of("list-buckets", "create-task").contains(op) && Support.blank(c.planId())) {
      problems.add(Problem.error("planId", "This operation needs a plan id."));
    }
    if (op.equals("create-task") && Support.blank(c.bucketId())) {
      problems.add(Problem.error("bucketId", "Create-task needs a bucket id."));
    }
    if (op.equals("create-task") && Support.blank(c.title())) {
      problems.add(Problem.error("title", "Create-task needs a title."));
    }
    if (c.percentComplete() != null && (c.percentComplete() < 0 || c.percentComplete() > 100)) {
      problems.add(Problem.error("percentComplete", "Percent complete is 0 to 100."));
    }
    if (c.top() != null && c.top() < 1) {
      problems.add(Problem.error("top", "Most items is at least 1."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
