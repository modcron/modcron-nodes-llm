// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.NodeType;
import com.modcron.nodes.llm.completion.Agent;
import com.modcron.nodes.llm.completion.AgentTool;
import com.modcron.nodes.llm.completion.LlmCompletion;
import com.modcron.nodes.llm.completion.LlmOld;
import com.modcron.nodes.llm.completion.ToolResult;
import com.modcron.nodes.llm.speech.RealtimeSpeech;
import com.modcron.nodes.llm.speech.SpeechToText;
import com.modcron.nodes.llm.speech.TextToSpeech;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Every LLM node, the Agent Tool trigger included, is in the AI palette group. */
class PaletteGroupTest {
  @Test
  void everyLlmNodeIsInTheAiGroup() {
    List<Class<?>> types =
        List.of(
            LlmCompletion.class,
            LlmOld.class,
            Agent.class,
            AgentTool.class,
            ToolResult.class,
            TextToSpeech.class,
            SpeechToText.class,
            RealtimeSpeech.class);
    assertThat(types).hasSize(8);
    for (Class<?> type : types) {
      NodeType t = type.getAnnotation(NodeType.class);
      assertThat(t.category()).as(t.id()).isEqualTo("ai");
    }
  }
}
