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
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "ms-excel",
    name = "Microsoft Excel",
    category = "microsoft-365",
    icon = "table",
    simulateSafe = false,
    description =
        "Reads and writes Excel workbooks stored in OneDrive or SharePoint through Microsoft Graph,"
            + " one operation at a time: read a range, write a range, add a row to a table, and"
            + " list the worksheets and tables of a workbook. The workbook is a drive item named by"
            + " id or by a path from the drive's root, like in Microsoft Files. Values to write"
            + " come from a path in the message (a list of rows, each a list of cells) or from a"
            + " JSON text. Text fields may use {{path}}. The result is written to the result path:"
            + " Graph's range (address, values, text, formulas) for a read, the changed range for a"
            + " write, the new row for a table row, {items, count} for a list. Anything Graph"
            + " rejects (no such sheet, range or table, a locked file, a range that does not match"
            + " the values) goes to the error output with the status, Graph's error code and its"
            + " message, and so do a missing workbook, sheet, range or values. Throttled calls"
            + " (429) are repeated after the time Graph asks for; after 502, 503 or 504 only reads,"
            + " deletes and PUTs are repeated, never a send, create or change, which may have gone"
            + " through. Writes really happen even in a preview, so this node is not safe to"
            + " simulate.")
public class MsExcel implements ProcessNode<MsExcel.Config> {

  static final List<String> OPERATIONS =
      List.of("read-range", "write-range", "add-table-row", "list-worksheets", "list-tables");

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
                "read-range",
                "write-range",
                "add-table-row",
                "list-worksheets",
                "list-tables"
              },
              defaultValue = "\"read-range\"",
              help = "What to do. The fields below say which operations use them.")
          String operation,
      @Field(
              label = "Drive",
              kind = FieldKind.SELECT,
              options = {"me", "user", "site", "group", "drive"},
              defaultValue = "\"me\"",
              help =
                  "Whose drive holds the workbook: me, a user's, a SharePoint site's, a group's, or"
                      + " a drive id.")
          String driveType,
      @Field(
              label = "Drive owner",
              kind = FieldKind.TEXT,
              showWhen = "driveType!=me",
              templates = true,
              help =
                  "The user, site, group or drive id, for the Drive types other than me. May use"
                      + " {{path}}.")
          String driveOwner,
      @Field(
              label = "Workbook id",
              kind = FieldKind.TEXT,
              defaultValue = "\"{{payload.id}}\"",
              templates = true,
              help = "The drive item id of the .xlsx file. May use {{path}}. A workbook path wins.")
          String itemId,
      @Field(
              label = "Workbook path",
              kind = FieldKind.TEXT,
              templates = true,
              help =
                  "A path from the drive's root, for example /Documents/budget.xlsx. May use"
                      + " {{path}}.")
          String itemPath,
      @Field(
              label = "Worksheet",
              kind = FieldKind.TEXT,
              defaultValue = "\"Sheet1\"",
              showWhen = "operation=read-range|write-range",
              templates = true,
              help =
                  "The worksheet's name or id. Used by read-range and write-range. May use"
                      + " {{path}}.")
          String worksheet,
      @Field(
              label = "Range",
              kind = FieldKind.TEXT,
              showWhen = "operation=read-range|write-range",
              templates = true,
              help =
                  "The cells, for example A1:C10. Leave empty on read-range for the used range. On"
                      + " write-range it is the top left cell or the whole range; the values must"
                      + " fit it exactly. May use {{path}}.")
          String range,
      @Field(
              label = "Table",
              kind = FieldKind.TEXT,
              showWhen = "operation=add-table-row",
              templates = true,
              help = "add-table-row: the table's name or id. May use {{path}}.")
          String table,
      @Field(
              label = "Values path",
              kind = FieldKind.PATH,
              showWhen = "operation=write-range|add-table-row",
              help =
                  "write-range and add-table-row: where the values are in the message. For a range"
                      + " a list of rows, each a list of cells; for a table row a list of cells (or"
                      + " a list of such rows).")
          String valuesPath,
      @Field(
              label = "Values (JSON)",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=write-range|add-table-row",
              templates = true,
              help =
                  "write-range and add-table-row: the values as JSON text, used if there is no"
                      + " values path. May use {{path}}, for example [[\"{{payload.name}}\", 3]].")
          String values,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = Help.RESULT_PATH)
          String resultPath) {}

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String op = c.operation() == null ? "read-range" : c.operation();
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
    DriveRef drive = new DriveRef(c.driveType(), c.driveOwner());
    String item = drive.item(in, c.itemId(), c.itemPath());
    if (item.endsWith("/root")) {
      throw new NodeError("There is no workbook id or path");
    }
    String book = DriveRef.sub(item, "/workbook");
    switch (op) {
      case "list-worksheets" -> {
        return Support.items(g.list(book + "/worksheets", null, 1000));
      }
      case "list-tables" -> {
        return Support.items(g.list(book + "/tables", null, 1000));
      }
      case "read-range" -> {
        String sheet = Support.required(c.worksheet(), in, "worksheet");
        String range = Support.text(c.range(), in);
        String path =
            book
                + "/worksheets/"
                + Support.enc(sheet)
                + (range.isEmpty() ? "/usedRange" : "/range(address='" + rangeText(range) + "')");
        return g.get(path, null);
      }
      case "write-range" -> {
        String sheet = Support.required(c.worksheet(), in, "worksheet");
        String range = Support.required(c.range(), in, "range");
        JsonNode values = values(c, in);
        if (!values.isArray() || values.isEmpty() || !values.get(0).isArray()) {
          throw new NodeError("The values must be a list of rows, each a list of cells");
        }
        ObjectNode body = GraphClient.object();
        body.set("values", values);
        return g.patch(
            book
                + "/worksheets/"
                + Support.enc(sheet)
                + "/range(address='"
                + rangeText(range)
                + "')",
            body);
      }
      case "add-table-row" -> {
        String table = Support.required(c.table(), in, "table");
        JsonNode values = values(c, in);
        if (!values.isArray() || values.isEmpty()) {
          throw new NodeError("The values must be a list of cells, or a list of rows");
        }
        ArrayNode rows =
            values.get(0).isArray()
                ? (ArrayNode) values
                : GraphClient.JSON.createArrayNode().add(values);
        ObjectNode body = GraphClient.object();
        body.set("values", rows);
        return g.post(book + "/tables/" + Support.enc(table) + "/rows/add", body);
      }
      default -> throw new NodeError("Unknown operation: " + op);
    }
  }

  private static JsonNode values(Config c, Message in) throws NodeError {
    if (!Support.blank(c.valuesPath())) {
      JsonNode v;
      try {
        v = Path.parse(c.valuesPath()).read(in);
      } catch (IllegalArgumentException e) {
        throw new NodeError("Bad values path: " + e.getMessage(), e);
      }
      if (v == null || v.isNull()) {
        throw new NodeError("There are no values at " + c.valuesPath());
      }
      return v;
    }
    String text = Support.text(c.values(), in);
    if (text.isEmpty()) {
      throw new NodeError("There are no values to write");
    }
    try {
      return GraphClient.JSON.readTree(text);
    } catch (tools.jackson.core.JacksonException e) {
      throw new NodeError("The values are not valid JSON: " + e.getOriginalMessage(), e);
    }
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
          c.driveOwner(), c.itemId(), c.itemPath(), c.worksheet(), c.range(), c.table(), c.values()
        }) {
      Support.checkTemplate("fields", t, problems);
    }
    if (c.driveType() != null && !DriveRef.TYPES.contains(c.driveType())) {
      problems.add(Problem.error("driveType", "Choose me, user, site, group or drive."));
    }
    if (c.driveType() != null && !c.driveType().equals("me") && Support.blank(c.driveOwner())) {
      problems.add(Problem.error("driveOwner", "This drive needs an owner id."));
    }
    if (List.of("read-range", "write-range").contains(op) && Support.blank(c.worksheet())) {
      problems.add(Problem.error("worksheet", "This operation needs a worksheet."));
    }
    if (op.equals("write-range") && Support.blank(c.range())) {
      problems.add(Problem.error("range", "Write-range needs a range."));
    }
    if (op.equals("add-table-row") && Support.blank(c.table())) {
      problems.add(Problem.error("table", "Add-table-row needs a table."));
    }
    if (List.of("write-range", "add-table-row").contains(op)
        && Support.blank(c.valuesPath())
        && Support.blank(c.values())) {
      problems.add(Problem.error("values", "Give a values path or the values as JSON."));
    }
    if (!Support.blank(c.valuesPath())) {
      Paths.checkPath("valuesPath", c.valuesPath(), problems);
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }

  /**
   * A range address for {@code range(address='...')}: a quote doubled (OData), then encoded as a
   * path component except for the characters of A1 notation ({@code : $ !}), which Graph expects as
   * they are.
   */
  static String rangeText(String range) {
    return Support.enc(range.replace("'", "''"))
        .replace("%3A", ":")
        .replace("%24", "$")
        .replace("%21", "!");
  }
}
