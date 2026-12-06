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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "ms-calendar",
    name = "Microsoft Calendar",
    category = "microsoft-365",
    icon = "calendar-event",
    simulateSafe = false,
    description =
        "Works with Outlook calendars through Microsoft Graph, one operation at a time: list events"
            + " (in a time range, as a calendar view with repeats expanded, or all), get, create,"
            + " update, delete, accept, tentatively accept and decline an invitation, find meeting"
            + " times, read free/busy and list calendars. Text fields may use {{path}}; the event"
            + " id defaults to {{payload.id}}, so the node chains after Microsoft Calendar In."
            + " Times are ISO 8601 text such as 2026-12-03T09:00:00 in the chosen time zone. The"
            + " result is written to the result path: the Graph resource for one item, {items,"
            + " count} for a list, the answer of Graph for find-times and free-busy, and {ok: true}"
            + " for an operation that gives nothing back. Anything Graph rejects goes to the error"
            + " output with the status, Graph's error code and its message, and so do a missing id,"
            + " time or attendee. Throttled calls (429) are repeated after the time Graph asks for;"
            + " after 502, 503 or 504 only reads, deletes and PUTs are repeated, never a send,"
            + " create or change, which may have gone through. The operation really happens even in"
            + " a preview (invitations are sent), so this node is not safe to simulate.")
public class MsCalendar implements ProcessNode<MsCalendar.Config> {

  static final List<String> OPERATIONS =
      List.of(
          "list",
          "get",
          "create",
          "update",
          "delete",
          "accept",
          "tentatively-accept",
          "decline",
          "find-times",
          "free-busy",
          "list-calendars");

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
                "get",
                "create",
                "update",
                "delete",
                "accept",
                "tentatively-accept",
                "decline",
                "find-times",
                "free-busy",
                "list-calendars"
              },
              defaultValue = "\"list\"",
              help = "What to do. The fields below say which operations use them.")
          String operation,
      @Field(
              label = "Calendar owner",
              kind = FieldKind.TEXT,
              defaultValue = "\"me\"",
              templates = true,
              help =
                  "Whose calendar: me, or a user id or address whose calendar the account may use."
                      + " May use {{path}}.")
          String owner,
      @Field(
              label = "Calendar",
              kind = FieldKind.TEXT,
              showWhen = "operation=list|create",
              templates = true,
              help =
                  "A calendar id (see list-calendars). Leave empty for the main calendar. Used by"
                      + " list and create. May use {{path}}.")
          String calendar,
      @Field(
              label = "Event id",
              kind = FieldKind.TEXT,
              defaultValue = "\"{{payload.id}}\"",
              showWhen = "operation=get|update|delete|accept|tentatively-accept|decline",
              templates = true,
              help =
                  "The event to work on (get, update, delete, accept, tentatively-accept,"
                      + " decline). May use {{path}}.")
          String eventId,
      @Field(
              label = "Start",
              kind = FieldKind.TEXT,
              showWhen = "operation=list|create|update|find-times|free-busy",
              templates = true,
              help =
                  "A time such as 2026-12-03T09:00:00. For list: the start of the range (give both"
                      + " ends to get a calendar view; leave both empty to list all events). For"
                      + " create and update: when the event starts. For find-times and free-busy:"
                      + " the start of the window. May use {{path}}.")
          String start,
      @Field(
              label = "End",
              kind = FieldKind.TEXT,
              showWhen = "operation=list|create|update|find-times|free-busy",
              templates = true,
              help = "The end time, in the same form as Start. May use {{path}}.")
          String end,
      @Field(
              label = "Time zone",
              kind = FieldKind.TEXT,
              defaultValue = "\"UTC\"",
              showWhen = "operation=list|get|create|update|find-times|free-busy",
              help =
                  "The time zone of Start and End and of the times in the answer, for example UTC,"
                      + " Europe/London or W. Europe Standard Time.")
          String timeZone,
      @Field(
              label = "Most items",
              kind = FieldKind.NUMBER,
              defaultValue = "50",
              showWhen = "operation=list|list-calendars",
              help = "The most items list and list-calendars return.")
          Integer top,
      @Field(
              label = "Subject",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              templates = true,
              help = "The event's subject (create, update). May use {{path}}.")
          String subject,
      @Field(
              label = "Body",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=create|update",
              templates = true,
              help = "The event's description (create, update). May use {{path}}.")
          String body,
      @Field(
              label = "Body type",
              kind = FieldKind.SELECT,
              options = {"text", "html"},
              defaultValue = "\"text\"",
              showWhen = "operation=create|update",
              help = "Whether the body is plain text or HTML.")
          String bodyType,
      @Field(
              label = "Location",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              templates = true,
              help = "Where it takes place (create, update). May use {{path}}.")
          String location,
      @Field(
              label = "Attendees",
              kind = FieldKind.LIST,
              showWhen = "operation=create|update|find-times|free-busy",
              templates = true,
              help =
                  "Addresses to invite (create, update), or to look for in find-times, or whose"
                      + " free/busy to read (free-busy). Each may use {{path}}.")
          List<String> attendees,
      @Field(
              label = "All day",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=create",
              help =
                  "create: an all-day event. Start and End must then be midnight, End the day"
                      + " after.")
          Boolean allDay,
      @Field(
              label = "Online meeting",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=create",
              help = "create: add a Teams meeting.")
          Boolean onlineMeeting,
      @Field(
              label = "Comment",
              kind = FieldKind.TEXT,
              showWhen = "operation=accept|tentatively-accept|decline",
              templates = true,
              help =
                  "accept, tentatively-accept, decline: a note to the organiser. May use {{path}}.")
          String comment,
      @Field(
              label = "Send response",
              kind = FieldKind.BOOLEAN,
              defaultValue = "true",
              showWhen = "operation=accept|tentatively-accept|decline",
              help = "accept, tentatively-accept, decline: tell the organiser.")
          Boolean sendResponse,
      @Field(
              label = "Meeting length (minutes)",
              kind = FieldKind.NUMBER,
              defaultValue = "30",
              showWhen = "operation=find-times|free-busy",
              help = "find-times: how long the meeting is. free-busy: the length of each slot.")
          Integer minutes,
      @Field(
              label = "Extra fields (JSON)",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=create|update|find-times|free-busy",
              templates = true,
              help =
                  "Optional. A JSON object merged into the event (create, update) or the request"
                      + " (find-times, free-busy) that is sent to Graph, for anything this node has"
                      + " no field for, for example {\"recurrence\": {...}, \"showAs\": \"busy\"}."
                      + " May use {{path}}.")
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
    String op = c.operation() == null ? "list" : c.operation();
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
    String u = Support.user(c.owner(), in);
    String zone = Support.blank(c.timeZone()) ? "UTC" : c.timeZone().strip();
    Map<String, String> prefer = Map.of("Prefer", "outlook.timezone=\"" + zone + "\"");
    int top = Support.top(c.top(), 50);
    String calendar = Support.text(c.calendar(), in);
    String calendarPath =
        calendar.isEmpty() ? u + "/calendar" : u + "/calendars/" + Support.enc(calendar);
    switch (op) {
      case "list" -> {
        String start = Support.text(c.start(), in);
        String end = Support.text(c.end(), in);
        if (start.isEmpty() != end.isEmpty()) {
          throw new NodeError("Give both a start and an end, or neither");
        }
        List<JsonNode> items;
        if (start.isEmpty()) {
          items =
              g.list(
                  calendarPath + "/events",
                  Support.query("$top", String.valueOf(Math.min(top, 50))),
                  prefer,
                  top);
        } else {
          items =
              g.list(
                  calendarPath + "/calendarView",
                  Support.query(
                      "startDateTime",
                      start,
                      "endDateTime",
                      end,
                      "$top",
                      String.valueOf(Math.min(top, 50)),
                      "$orderby",
                      "start/dateTime"),
                  prefer,
                  top);
        }
        return Support.items(items);
      }
      case "get" -> {
        return g.call("GET", u + "/events/" + id(c, in), null, prefer, null);
      }
      case "create" -> {
        ObjectNode event = event(c, in, zone, true);
        return g.call("POST", calendarPath + "/events", null, prefer, event);
      }
      case "update" -> {
        ObjectNode event = event(c, in, zone, false);
        if (event.isEmpty()) {
          throw new NodeError("There is nothing to update");
        }
        return g.call("PATCH", u + "/events/" + id(c, in), null, prefer, event);
      }
      case "delete" -> {
        g.delete(u + "/events/" + id(c, in));
        return Support.ok();
      }
      case "accept", "tentatively-accept", "decline" -> {
        String action =
            op.equals("accept") ? "accept" : op.equals("decline") ? "decline" : "tentativelyAccept";
        ObjectNode body = GraphClient.object();
        body.put("comment", Support.text(c.comment(), in));
        body.put("sendResponse", !Boolean.FALSE.equals(c.sendResponse()));
        g.post(u + "/events/" + id(c, in) + "/" + action, body);
        return Support.ok();
      }
      case "find-times" -> {
        ArrayNode attendees = attendees(c, in);
        String start = Support.required(c.start(), in, "start of the window");
        String end = Support.required(c.end(), in, "end of the window");
        ObjectNode body = GraphClient.object();
        body.set("attendees", attendees);
        ObjectNode constraint = body.putObject("timeConstraint");
        constraint.put("activityDomain", "work");
        ObjectNode slot = constraint.putArray("timeSlots").addObject();
        slot.set("start", time(start, zone));
        slot.set("end", time(end, zone));
        body.put("meetingDuration", "PT" + (c.minutes() == null ? 30 : c.minutes()) + "M");
        Support.merge(body, Support.jsonObject(c.extra(), in, "Extra fields"));
        return g.call("POST", u + "/findMeetingTimes", null, prefer, body);
      }
      case "free-busy" -> {
        ArrayNode schedules = GraphClient.JSON.createArrayNode();
        for (String a : c.attendees() == null ? List.<String>of() : c.attendees()) {
          String t = Support.text(a, in);
          if (!t.isEmpty()) {
            schedules.add(t);
          }
        }
        if (schedules.isEmpty()) {
          throw new NodeError("There is no address to read the free/busy time of");
        }
        ObjectNode body = GraphClient.object();
        body.set("schedules", schedules);
        body.set("startTime", time(Support.required(c.start(), in, "start of the window"), zone));
        body.set("endTime", time(Support.required(c.end(), in, "end of the window"), zone));
        body.put("availabilityViewInterval", c.minutes() == null ? 30 : c.minutes());
        Support.merge(body, Support.jsonObject(c.extra(), in, "Extra fields"));
        return g.call("POST", u + "/calendar/getSchedule", null, prefer, body);
      }
      case "list-calendars" -> {
        return Support.items(
            g.list(
                u + "/calendars", Support.query("$top", String.valueOf(Math.min(top, 50))), top));
      }
      default -> throw new NodeError("Unknown operation: " + op);
    }
  }

  private static String id(Config c, Message in) throws NodeError {
    return Support.enc(Support.required(c.eventId(), in, "event id"));
  }

  private static ObjectNode time(String dateTime, String zone) {
    ObjectNode t = GraphClient.object();
    t.put("dateTime", dateTime);
    t.put("timeZone", zone);
    return t;
  }

  private static ArrayNode attendees(Config c, Message in) throws NodeError {
    ArrayNode a = GraphClient.JSON.createArrayNode();
    if (c.attendees() != null) {
      for (String raw : c.attendees()) {
        String address = Support.text(raw, in);
        if (!address.isEmpty()) {
          ObjectNode o = a.addObject();
          o.putObject("emailAddress").put("address", address);
          o.put("type", "required");
        }
      }
    }
    return a;
  }

  /** The event for create (everything given) or update (only what is given). */
  private static ObjectNode event(Config c, Message in, String zone, boolean create)
      throws NodeError {
    ObjectNode e = GraphClient.object();
    String subject = Support.text(c.subject(), in);
    if (create && subject.isEmpty()) {
      throw new NodeError("There is no subject");
    }
    if (!subject.isEmpty()) {
      e.put("subject", subject);
    }
    if (!Support.blank(c.body())) {
      ObjectNode b = e.putObject("body");
      b.put("contentType", "html".equals(c.bodyType()) ? "html" : "text");
      b.put("content", Support.render(c.body(), in));
    }
    String start = Support.text(c.start(), in);
    String end = Support.text(c.end(), in);
    if (create && (start.isEmpty() || end.isEmpty())) {
      throw new NodeError("There is no start or end time");
    }
    if (!start.isEmpty()) {
      e.set("start", time(start, zone));
    }
    if (!end.isEmpty()) {
      e.set("end", time(end, zone));
    }
    String location = Support.text(c.location(), in);
    if (!location.isEmpty()) {
      e.putObject("location").put("displayName", location);
    }
    ArrayNode attendees = attendees(c, in);
    if (!attendees.isEmpty()) {
      e.set("attendees", attendees);
    }
    if (create && Boolean.TRUE.equals(c.allDay())) {
      e.put("isAllDay", true);
    }
    if (create && Boolean.TRUE.equals(c.onlineMeeting())) {
      e.put("isOnlineMeeting", true);
      e.put("onlineMeetingProvider", "teamsForBusiness");
    }
    return Support.merge(e, Support.jsonObject(c.extra(), in, "Extra fields"));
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
          c.owner(),
          c.calendar(),
          c.eventId(),
          c.start(),
          c.end(),
          c.subject(),
          c.body(),
          c.location(),
          c.comment(),
          c.extra()
        }) {
      Support.checkTemplate("fields", t, problems);
    }
    if (op.equals("create")) {
      if (Support.blank(c.subject())) {
        problems.add(Problem.error("subject", "Create needs a subject."));
      }
      if (Support.blank(c.start()) || Support.blank(c.end())) {
        problems.add(Problem.error("start", "Create needs a start and an end time."));
      }
    }
    if (List.of("find-times", "free-busy").contains(op)
        && (c.attendees() == null || c.attendees().isEmpty())) {
      problems.add(Problem.error("attendees", "This operation needs at least one address."));
    }
    if (List.of("find-times", "free-busy").contains(op)
        && (Support.blank(c.start()) || Support.blank(c.end()))) {
      problems.add(
          Problem.error("start", "This operation needs a start and an end of the window."));
    }
    if (c.top() != null && c.top() < 1) {
      problems.add(Problem.error("top", "Most items is at least 1."));
    }
    if (c.minutes() != null && c.minutes() < 1) {
      problems.add(Problem.error("minutes", "The length is at least 1 minute."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
