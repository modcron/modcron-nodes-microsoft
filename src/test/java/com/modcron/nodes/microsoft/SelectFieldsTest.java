// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.FieldInfo;
import com.modcron.engine.configuration.Flow;
import com.modcron.engine.configuration.Node;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * A choice field is either a closed list (a SELECT: the draft check says when a value is none of
 * the options, with the option it was probably meant to be) or a field whose options are
 * suggestions (TEXT with options: any other value the node can use is fine).
 */
class SelectFieldsTest {
  private static Engine engine() {
    Engine engine = Engine.builder().classPathNodeTypes(false).nodeTypes(CatalogueTest.TYPES).build();
    engine.start();
    return engine;
  }

  private record Located(String where, FieldInfo field) {}

  private static List<Located> allFields() {
    Engine engine = engine();
    try {
      List<Located> all = new ArrayList<>();
      engine.monitor().nodeTypes().forEach(t -> collect(t.id(), t.fields(), all));
      engine.monitor().serviceTypes().forEach(t -> collect(t.id(), t.fields(), all));
      return all;
    } finally {
      engine.shutdown(Duration.ZERO);
    }
  }

  private static void collect(String where, List<FieldInfo> fields, List<Located> into) {
    for (FieldInfo f : fields) {
      into.add(new Located(where + "." + f.name(), f));
      if (f.fields() != null) collect(where + "." + f.name(), f.fields(), into);
    }
  }

  @Test
  void everySelectDefaultIsOneOfItsOptions() {
    List<Located> selects =
        allFields().stream()
            .filter(l -> l.field().kind().equals("select") && !l.field().options().isEmpty())
            .toList();
    assertThat(selects).hasSizeGreaterThan(20);
    for (Located l : selects) {
      var d = l.field().defaultValue();
      if (d == null || d.isNull() || (d.isString() && d.asString().isEmpty())) continue;
      assertThat(l.field().options()).as(l.where() + " default").contains(d.asString());
    }
  }

  /** The draft check's problems for one node of the given type and config. */
  private static List<com.modcron.engine.configuration.DraftProblem> check(
      String type, Map<String, Object> config) throws Exception {
    Engine engine = engine();
    try {
      var json = JsonMapper.builder().build().valueToTree(config);
      engine
          .configure()
          .putFlow(
              new Flow(
                  "f",
                  "default",
                  "f",
                  "",
                  List.of(new Node("n", null, "n", type, json, null, null)),
                  List.of(),
                  List.of()));
      return engine.configure().check().problems();
    } finally {
      engine.close();
    }
  }

  private static FieldInfo field(String where) {
    return allFields().stream().filter(l -> l.where().equals(where)).findFirst().orElseThrow().field();
  }

  @Test
  void aFieldWhoseOptionsAreSuggestionsIsTextAndAClosedListIsASelect() {
    for (String suggested : List.of("ms-graph.method", "ms-files.linkType")) {
      assertThat(field(suggested).kind()).as(suggested).isEqualTo("text");
      assertThat(field(suggested).options()).as(suggested).isNotEmpty();
    }
    for (String closed :
        List.of("ms-files.driveType", "ms-files.linkScope", "ms-calendar-in.firstRun", "ms-mail.operation")) {
      assertThat(field(closed).kind()).as(closed).isEqualTo("select");
    }
  }

  @Test
  void aMethodInOtherCaseStillPassesTheNodesOwnCheckAndOtherTypesAreRefusedByIt() {
    var ok =
        new MsGraph()
            .validate(
                com.modcron.node.Configs.build(
                    MsGraph.Config.class, Map.of("method", "get", "path", "/me")),
                null);
    assertThat(ok).noneMatch(p -> "method".equals(p.field()));
    var bad =
        new MsGraph()
            .validate(
                com.modcron.node.Configs.build(
                    MsGraph.Config.class, Map.of("method", "TRACE", "path", "/me")),
                null);
    assertThat(bad).filteredOn(p -> "method".equals(p.field())).hasSize(1);
  }

  @Test
  void aTypoInAClosedListGetsTheDraftChecksWarningNamingTheOption() throws Exception {
    var problems = check("ms-calendar-in", Map.of("firstRun", "from-nwo"));
    assertThat(problems)
        .filteredOn(p -> "firstRun".equals(p.field()))
        .anySatisfy(
            p -> {
              assertThat(p.severity().toString()).isEqualTo("WARNING");
              assertThat(p.message()).contains("from-now, emit-existing").contains("Did you mean 'from-now'");
            });
    var op = check("ms-mail", Map.of("operation", "lst"));
    assertThat(op)
        .filteredOn(p -> "operation".equals(p.field()))
        .anySatisfy(p -> assertThat(p.message()).contains("Did you mean 'list'"));
  }
}

