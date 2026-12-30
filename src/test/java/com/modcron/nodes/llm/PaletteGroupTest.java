// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.NodeType;
import com.modcron.node.ServiceType;
import com.modcron.nodes.llm.completion.AgentTool;
import com.modcron.nodes.llm.completion.LlmCompletion;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Every LLM node, the Agent Tool trigger included, is in the AI palette group. */
class PaletteGroupTest {
  /** The node types the plugin's own list names, so a new one is checked too (the tests have a list of their own). */
  static List<Class<?>> types() throws Exception {
    Path classes = Path.of(LlmCompletion.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    List<Class<?>> types = new ArrayList<>();
    for (String name : Files.readAllLines(classes.resolve("META-INF/modcron/node-types"))) {
      // the list has the package that names the group too, and the service types, which are in none
      if (name.isBlank() || name.endsWith(".package-info")) continue;
      Class<?> type = Class.forName(name);
      if (type.getAnnotation(ServiceType.class) == null) types.add(type);
    }
    return types;
  }

  @Test
  void everyLlmNodeIsInTheAiGroup() throws Exception {
    List<Class<?>> types = types();
    assertThat(types).contains(LlmCompletion.class, AgentTool.class);
    for (Class<?> type : types) {
      NodeType t = type.getAnnotation(NodeType.class);
      assertThat(t).as(type.getName()).isNotNull();
      assertThat(t.category()).as(t.id()).isEqualTo("ai");
    }
  }
}
