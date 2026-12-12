// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Context;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.engine.configuration.EngineSettings;
import com.modcron.nodes.llm.provider.LlmProvider;
import com.modcron.testing.NodeHarness;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Agent node against a stand-in model server that asks for tools in a scripted order, with a
 * stand-in for the hand-over to the tools (Node API 0.10 brings the real one).
 */
class AgentTest {
  static final JsonMapper JSON = JsonMapper.shared();

  FakeService fake;

  @BeforeEach
  void up() throws IOException {
    fake = FakeService.start();
  }

  @AfterEach
  void down() {
    fake.close();
    Agent.toolbox = Agent.ENGINE;
  }

  /** The stand-in model: the answers in order, one per call. */
  void script(String... answers) {
    AtomicInteger n = new AtomicInteger();
    fake.on(
        "POST",
        "/v1/chat/completions",
        s -> Answer.json(answers[Math.min(n.getAndIncrement(), answers.length - 1)].replace('\'', '"')));
  }

  static String call(String id, String tool, String args) {
    return "{'choices':[{'message':{'role':'assistant','content':null,'tool_calls':[{'id':'" + id
        + "','type':'function','function':{'name':'" + tool + "','arguments':'" + args.replace("'", "\\'")
        + "'}}]},'finish_reason':'tool_calls'}],'usage':{'prompt_tokens':10,'completion_tokens':5}}";
  }

  static String answer(String text) {
    return "{'model':'m-1','choices':[{'message':{'role':'assistant','content':'" + text
        + "'},'finish_reason':'stop'}],'usage':{'prompt_tokens':20,'completion_tokens':3}}";
  }

  /** A toolbox with get_weather, answering each call through {@code run}. */
  static Agent.Toolbox weather(AgentLoop.Tools run) {
    return new Agent.Toolbox() {
      @Override
      public List<ToolTalk.Tool> tools(NodeHost<Agent.Config> host, List<String> ids) {
        return List.of(AgentLoopTest.WEATHER);
      }

      @Override
      public AgentLoop.Tools runner(NodeHost<Agent.Config> host, Message in) {
        return run;
      }
    };
  }

  NodeHarness node(Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>();
    c.put("provider", "llm");
    c.put("model", "m-1");
    c.put("systemPrompt", "Use get_weather.");
    c.put("userPrompt", "{{payload.question}}");
    c.put("tools", List.of("node-weather"));
    c.putAll(config);
    LlmProvider p = new LlmProvider("custom", "openai", fake.base() + "/v1", "sk-test", null, null, null, null, null);
    return NodeHarness.of(Agent.class).config(c).service("llm", p).start();
  }

  JsonNode sent(int i) {
    return JSON.readTree(fake.seen().get(i).text());
  }

  @Test
  void aChatLooksSomethingUpAndAnswers() {
    script(call("c1", "get_weather", "{'city':'Hamburg'}"), answer("Rainy, 6 degrees."));
    List<ToolTalk.Use> handed = new ArrayList<>();
    Agent.toolbox =
        weather(
            (uses, left) -> {
              handed.addAll(uses);
              return List.of(new ToolTalk.Outcome(uses.getFirst(), "{\"temp\":6,\"sky\":\"rain\"}", false));
            });
    try (NodeHarness h = node(Map.of())) {
      h.send("{\"question\":\"Weather in Hamburg?\"}");
      JsonNode r = h.next("out").payload();
      assertThat(r.path("answer").asString()).isEqualTo("Rainy, 6 degrees.");
      assertThat(r.path("rounds").asInt()).isEqualTo(2);
      assertThat(r.at("/toolCalls/0/tool").asString()).isEqualTo("get_weather");
      assertThat(r.at("/toolCalls/0/arguments/city").asString()).isEqualTo("Hamburg");
      assertThat(r.at("/usage/totalTokens").asLong()).isEqualTo(38);
      assertThat(r.path("messages").size()).isEqualTo(4);
      assertThat(r.at("/messages/0/content").asString()).isEqualTo("Weather in Hamburg?");
      assertThat(h.context(Context.Level.NODE)).isEmpty();
    }
    assertThat(handed).hasSize(1);
    assertThat(sent(0).at("/tools/0/function/name").asString()).isEqualTo("get_weather");
    assertThat(sent(1).at("/messages/3/role").asString()).isEqualTo("tool");
    assertThat(sent(1).at("/messages/3/content").asString()).contains("rain");
    assertThat(fake.seen().get(0).header("Authorization")).isEqualTo("Bearer sk-test");
  }

  @Test
  void theNextTurnGoesOnFromTheMessagesOfTheLast() {
    script(answer("Still rainy."));
    Agent.toolbox = weather((uses, left) -> List.of());
    try (NodeHarness h = node(Map.of("messagesPath", "payload.messages"))) {
      h.send(
          "{\"question\":\"And now?\",\"messages\":[{\"role\":\"user\",\"content\":\"Weather?\"},"
              + "{\"role\":\"assistant\",\"content\":\"Rainy.\"}]}");
      JsonNode r = h.next("out").payload();
      assertThat(r.path("messages").size()).isEqualTo(4);
    }
    JsonNode m = sent(0).path("messages");
    assertThat(m.at("/1/content").asString()).isEqualTo("Weather?");
    assertThat(m.at("/3/content").asString()).isEqualTo("And now?");
  }

  @Test
  void usingAllRoundsLeavesByTheErrorOutputWithTheCallsSoFar() {
    script(call("c1", "get_weather", "{'city':'A'}"));
    Agent.toolbox =
        weather((uses, left) -> List.of(new ToolTalk.Outcome(uses.getFirst(), "sunny", false)));
    try (NodeHarness h = node(Map.of("maxRounds", 3))) {
      h.send("{\"question\":\"Go\"}");
      Message e = h.nextError();
      assertThat(e.error().what())
          .isEqualTo("The agent used all 3 rounds without an answer (it still asked for get_weather)");
      assertThat(e.error().details().path("toolCalls").size()).isEqualTo(2);
      assertThat(h.context(Context.Level.NODE)).isEmpty();
    }
  }

  @Test
  void aRunCutShortIsNotRunAgain() {
    // a crash while a tool is out, with the engine set to retry a crashed message: the retry finds
    // the run's mark and refuses, so the tool is not called a second time
    script(call("c1", "get_weather", "{'city':'A'}"), answer("never"));
    AtomicInteger handedOver = new AtomicInteger();
    Agent.toolbox =
        weather(
            (uses, left) -> {
              handedOver.incrementAndGet();
              throw new IllegalStateException("the hand-over broke");
            });
    Map<String, Object> c = new HashMap<>();
    c.put("provider", "llm");
    c.put("model", "m-1");
    c.put("userPrompt", "{{payload.question}}");
    c.put("tools", List.of("node-weather"));
    LlmProvider p = new LlmProvider("custom", "openai", fake.base() + "/v1", "k", null, null, null, null, null);
    try (NodeHarness h =
        NodeHarness.of(Agent.class)
            .config(c)
            .service("llm", p)
            .engineSettings(new EngineSettings(null, 1, null, null))
            .start()) {
      h.send("{\"question\":\"Go\"}");
      Message e = h.nextError();
      assertThat(e.error().what())
          .isEqualTo(
              "The agent was stopped while calling get_weather: it is not run again, since its tools may"
                  + " already have acted");
      assertThat(h.context(Context.Level.NODE)).isEmpty();
    }
    assertThat(handedOver.get()).isEqualTo(1);
    assertThat(fake.seen()).hasSize(1);
  }

  @Test
  void aSilentModelAfterSlowToolsEndsWithinTheRunsTimeLimit() throws Exception {
    // Time limit 3 s, a tool that takes 2 s, then a model that never answers
    AtomicInteger n = new AtomicInteger();
    fake.on(
        "POST",
        "/v1/chat/completions",
        s ->
            n.getAndIncrement() == 0
                ? Answer.json(call("c1", "get_weather", "{'city':'A'}").replace('\'', '"'))
                : Answer.silent());
    Agent.toolbox =
        new Agent.Toolbox() {
          @Override
          public List<ToolTalk.Tool> tools(NodeHost<Agent.Config> host, List<String> ids) {
            return List.of(AgentLoopTest.WEATHER);
          }

          @Override
          public AgentLoop.Tools runner(NodeHost<Agent.Config> host, Message in) {
            return (uses, left) -> {
              host.sleep(java.time.Duration.ofSeconds(2)); // the engine's wait, on the engine's clock
              return List.of(new ToolTalk.Outcome(uses.getFirst(), "sunny", false));
            };
          }
        };
    try (NodeHarness h = node(Map.of("timeLimitSeconds", 3))) {
      long began = System.nanoTime();
      h.send("{\"question\":\"Go\"}");
      Message e = h.nextError();
      long ms = (System.nanoTime() - began) / 1_000_000;
      assertThat(ms).as("ended after %d ms: %s", ms, e.error().what()).isLessThan(3_800);
    }
  }

  @Test
  void aPickedToolThatIsNotDeployedIsRefusedInWordsBeforeTheModelIsAsked() {
    script(answer("hi"));
    try (NodeHarness h = node(Map.of())) {
      h.send("{\"question\":\"Go\"}");
      assertThat(h.nextError().error().what())
          .isEqualTo("A picked Agent Tool (node-weather) is not deployed, or not open to this namespace");
    }
    assertThat(fake.seen()).isEmpty();
  }

  @Test
  void aJsonAnswerIsReadAsJson() throws NodeError {
    script(answer("{\\\"ok\\\":true}"));
    try (NodeHarness h = node(Map.of("tools", List.of(), "replyFormat", "json"))) {
      h.send("{\"question\":\"Go\"}");
      assertThat(h.next("out").payload().at("/answer/ok").asBoolean()).isTrue();
    }
    assertThat(sent(0).at("/response_format/type").asString()).isEqualTo("json_object");
    assertThat(sent(0).has("tools")).isFalse();
  }
}
