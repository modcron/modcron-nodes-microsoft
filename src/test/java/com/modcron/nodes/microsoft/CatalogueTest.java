// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.NodeTypeInfo;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What the configuration window and bots see of every node type of this plugin. */
class CatalogueTest {
  /** Every node type and service type of this plugin. */
  static final Class<?>[] TYPES = {
      MsMail.class,
      MsMailIn.class,
      MsCalendar.class,
      MsCalendarIn.class,
      MsContacts.class,
      MsContactsIn.class,
      MsUsers.class,
      MsFiles.class,
      MsFilesIn.class,
      MsExcel.class,
      MsTeams.class,
      MsTodo.class,
      MsTodoIn.class,
      MsPlanner.class,
      MsGraph.class,
      Microsoft365.class
  };

  @Test
  void everyNodeTypeIsDescribedAndEveryFieldHasHelp() {
    Engine engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(TYPES)
            .build();
    engine.start();
    List<NodeTypeInfo> types;
    try {
      var services = engine.monitor().serviceTypes();
      assertThat(services).hasSize(1);
      var oauth = services.getFirst().oauth();
      assertThat(oauth).isNotNull();
      assertThat(oauth.scopesField()).isEqualTo("scopes");
      assertThat(oauth.pkce()).isTrue();
      assertThat(
              oauth.resolve(
                  oauth.tokenUrl(),
                  tools.jackson.databind.json.JsonMapper.builder()
                      .build()
                      .readTree("{\"tenant\":\"contoso.com\"}")))
          .isEqualTo("https://login.microsoftonline.com/contoso.com/oauth2/v2.0/token");
      assertThat(
              services.getFirst().fields().stream()
                  .filter(f -> f.name().equals("clientSecret"))
                  .findFirst()
                  .orElseThrow()
                  .kind())
          .isEqualTo("secret");
      types = engine.monitor().nodeTypes();
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
    assertThat(types).hasSize(15);
    for (NodeTypeInfo t : types) {
      assertThat(t.description()).as(t.id()).isNotBlank();
      assertThat(t.icon()).as(t.id()).isNotBlank();
      assertThat(t.category()).as(t.id()).isEqualTo("microsoft-365");
      assertThat(t.fields()).as(t.id() + " fields").isNotEmpty();
      assertThat(t.fields())
          .as(t.id())
          .anyMatch(f -> f.name().equals("service") && "microsoft-365".equals(f.serviceType()));
      for (var f : t.fields()) {
        assertThat(f.help()).as(t.id() + "." + f.name()).isNotBlank();
        assertThat(f.label()).as(t.id() + "." + f.name()).isNotBlank();
      }
      for (var f : t.fields()) {
        if (f.showWhen() != null && !f.showWhen().isEmpty()) {
          var m = java.util.regex.Pattern.compile("([A-Za-z]+)(!?=)(.+)").matcher(f.showWhen());
          assertThat(m.matches())
              .as(t.id() + "." + f.name() + " showWhen " + f.showWhen())
              .isTrue();
          var other = t.fields().stream().filter(x -> x.name().equals(m.group(1))).findFirst();
          assertThat(other).as(t.id() + "." + f.name() + " names a field").isPresent();
          if (!other.get().options().isEmpty()) {
            for (String v : m.group(3).split("\\|")) {
              assertThat(other.get().options())
                  .as(t.id() + "." + f.name() + " value " + v)
                  .contains(v);
            }
          }
        }
      }
      if (t.kind().equals("processing")) {
        assertThat(t.description())
            .as(t.id())
            .contains("error output")
            .contains("not safe to simulate");
      } else {
        assertThat(t.description()).as(t.id()).contains("A trigger has no error output");
      }
    }
  }

  /**
   * An empty service is the server's check ("Choose a Microsoft 365 service." once): no node adds
   * a line of its own for the same field.
   */
  @Test
  void noNodeSaysAnEmptyServiceAgainInItsDraftCheck() throws Exception {
    for (Class<?> type : TYPES) {
      if (type == Microsoft365.class) {
        continue;
      }
      Class<?> config = null;
      for (Class<?> inner : type.getDeclaredClasses()) {
        if (inner.getSimpleName().equals("Config")) {
          config = inner;
        }
      }
      assertThat(config).as(type.getSimpleName() + " has a Config").isNotNull();
      var parts = config.getRecordComponents();
      Object[] args = new Object[parts.length];
      Class<?>[] types = new Class<?>[parts.length];
      for (int i = 0; i < parts.length; i++) {
        types[i] = parts[i].getType();
        args[i] =
            types[i] == boolean.class
                ? (Object) false
                : types[i] == int.class
                    ? (Object) 0
                    : types[i] == long.class
                        ? (Object) 0L
                        : types[i] == double.class ? (Object) 0.0 : null;
      }
      Object cfg = config.getDeclaredConstructor(types).newInstance(args);
      Object node = type.getDeclaredConstructor().newInstance();
      @SuppressWarnings("unchecked")
      List<com.modcron.node.Problem> problems =
          (List<com.modcron.node.Problem>)
              java.util.Arrays.stream(type.getMethods())
                  .filter(m -> m.getName().equals("validate") && m.getParameterCount() == 2)
                  .findFirst()
                  .orElseThrow()
                  .invoke(node, cfg, TestHost.draft(false, false, java.util.Set.of()));
      assertThat(problems)
          .as(type.getSimpleName())
          .noneMatch(p -> p.message().contains("Choose a Microsoft 365 service"))
          .noneMatch(p -> p.field().equals("service"));
    }
  }
}
