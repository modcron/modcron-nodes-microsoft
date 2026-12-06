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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "ms-contacts",
    name = "Microsoft Contacts",
    category = "microsoft-365",
    icon = "address-book",
    simulateSafe = false,
    description =
        "Works with Outlook contacts through Microsoft Graph, one operation at a time: list, get,"
            + " create, update and delete. Text fields may use {{path}}; the contact id defaults to"
            + " {{payload.id}}, so the node chains after Microsoft Contacts In. The result is"
            + " written to the result path: the Graph contact for one item, {items, count} for a"
            + " list, {ok: true} for a delete. Anything Graph rejects goes to the error output with"
            + " the status, Graph's error code and its message, and so do a missing id, a create"
            + " with no name and an update with nothing to change. Throttled calls (429) are"
            + " repeated after the time Graph asks for; after 502, 503 or 504 only reads, deletes"
            + " and PUTs are repeated, never a send, create or change, which may have gone through."
            + " The operation really happens even in a preview, so this node is not safe to"
            + " simulate.")
public class MsContacts implements ProcessNode<MsContacts.Config> {

  static final List<String> OPERATIONS = List.of("list", "get", "create", "update", "delete");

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
              options = {"list", "get", "create", "update", "delete"},
              defaultValue = "\"list\"",
              help = "What to do. The fields below say which operations use them.")
          String operation,
      @Field(
              label = "Owner",
              kind = FieldKind.TEXT,
              defaultValue = "\"me\"",
              help = "Whose contacts: me, or a user id or address the account may use.")
          String owner,
      @Field(
              label = "Contact folder",
              kind = FieldKind.TEXT,
              showWhen = "operation=list|create",
              templates = true,
              help =
                  "A contact folder id. Leave empty for the main contacts. Used by list and"
                      + " create. May use {{path}}.")
          String folder,
      @Field(
              label = "Contact id",
              kind = FieldKind.TEXT,
              defaultValue = "\"{{payload.id}}\"",
              showWhen = "operation=get|update|delete",
              templates = true,
              help = "The contact to work on (get, update, delete). May use {{path}}.")
          String contactId,
      @Field(
              label = "Filter",
              kind = FieldKind.TEXT,
              showWhen = "operation=list",
              templates = true,
              help =
                  "An OData filter for list, for example startswith(displayName,'A') or"
                      + " companyName eq 'Contoso'. May use {{path}}.")
          String filter,
      @Field(
              label = "Most items",
              kind = FieldKind.NUMBER,
              defaultValue = "50",
              showWhen = "operation=list",
              help = "The most contacts list returns.")
          Integer top,
      @Field(
              label = "Given name",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              templates = true,
              help = "create, update. May use {{path}}.")
          String givenName,
      @Field(
              label = "Surname",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              templates = true,
              help = "create, update. May use {{path}}.")
          String surname,
      @Field(
              label = "Display name",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              templates = true,
              help =
                  "create, update. Leave empty on create to build it from the given name and"
                      + " surname. May use {{path}}.")
          String displayName,
      @Field(
              label = "Email addresses",
              kind = FieldKind.LIST,
              showWhen = "operation=create|update",
              templates = true,
              help =
                  "create, update: replace the contact's addresses with these. Each may use"
                      + " {{path}}.")
          List<String> emails,
      @Field(
              label = "Mobile phone",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              templates = true,
              help = "create, update. May use {{path}}.")
          String mobilePhone,
      @Field(
              label = "Business phones",
              kind = FieldKind.LIST,
              showWhen = "operation=create|update",
              templates = true,
              help = "create, update: replace the business phone numbers. Each may use {{path}}.")
          List<String> businessPhones,
      @Field(
              label = "Company",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              templates = true,
              help = "create, update. May use {{path}}.")
          String companyName,
      @Field(
              label = "Job title",
              kind = FieldKind.TEXT,
              showWhen = "operation=create|update",
              templates = true,
              help = "create, update. May use {{path}}.")
          String jobTitle,
      @Field(
              label = "Extra fields (JSON)",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=create|update",
              templates = true,
              help =
                  "Optional. A JSON object merged into the contact that is sent to Graph (create,"
                      + " update), for anything this node has no field for, for example"
                      + " {\"birthday\": \"1990-05-01\", \"categories\": [\"VIP\"]}. May use"
                      + " {{path}}.")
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
    String folder = Support.text(c.folder(), in);
    String collection =
        folder.isEmpty()
            ? u + "/contacts"
            : u + "/contactFolders/" + Support.enc(folder) + "/contacts";
    switch (op) {
      case "list" -> {
        int top = Support.top(c.top(), 50);
        return Support.items(
            g.list(
                collection,
                Support.query(
                    "$top",
                    String.valueOf(Math.min(top, 100)),
                    "$filter",
                    Support.text(c.filter(), in)),
                top));
      }
      case "get" -> {
        return g.get(u + "/contacts/" + id(c, in), null);
      }
      case "create" -> {
        ObjectNode body = contact(c, in);
        if (body.isEmpty()) {
          throw new NodeError("There is no name or other detail to create a contact from");
        }
        return g.post(collection, body);
      }
      case "update" -> {
        ObjectNode body = contact(c, in);
        if (body.isEmpty()) {
          throw new NodeError("There is nothing to update");
        }
        return g.patch(u + "/contacts/" + id(c, in), body);
      }
      case "delete" -> {
        g.delete(u + "/contacts/" + id(c, in));
        return Support.ok();
      }
      default -> throw new NodeError("Unknown operation: " + op);
    }
  }

  private static String id(Config c, Message in) throws NodeError {
    return Support.enc(Support.required(c.contactId(), in, "contact id"));
  }

  private static ObjectNode contact(Config c, Message in) throws NodeError {
    ObjectNode o = GraphClient.object();
    put(o, "givenName", c.givenName(), in);
    put(o, "surname", c.surname(), in);
    put(o, "displayName", c.displayName(), in);
    put(o, "mobilePhone", c.mobilePhone(), in);
    put(o, "companyName", c.companyName(), in);
    put(o, "jobTitle", c.jobTitle(), in);
    if (c.emails() != null && !c.emails().isEmpty()) {
      ArrayNode a = o.putArray("emailAddresses");
      for (String e : c.emails()) {
        String t = Support.text(e, in);
        if (!t.isEmpty()) {
          a.addObject().put("address", t);
        }
      }
    }
    if (c.businessPhones() != null && !c.businessPhones().isEmpty()) {
      ArrayNode a = o.putArray("businessPhones");
      for (String p : c.businessPhones()) {
        String t = Support.text(p, in);
        if (!t.isEmpty()) {
          a.add(t);
        }
      }
    }
    return Support.merge(o, Support.jsonObject(c.extra(), in, "Extra fields"));
  }

  private static void put(ObjectNode o, String name, String template, Message in) throws NodeError {
    String t = Support.text(template, in);
    if (!t.isEmpty()) {
      o.put(name, t);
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
    for (String t :
        new String[] {
          c.owner(),
          c.folder(),
          c.contactId(),
          c.filter(),
          c.givenName(),
          c.surname(),
          c.displayName(),
          c.mobilePhone(),
          c.companyName(),
          c.jobTitle(),
          c.extra()
        }) {
      Support.checkTemplate("fields", t, problems);
    }
    if (c.top() != null && c.top() < 1) {
      problems.add(Problem.error("top", "Most items is at least 1."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
