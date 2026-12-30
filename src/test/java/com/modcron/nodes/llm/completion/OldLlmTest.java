// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import com.modcron.node.ServiceType;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.nodes.llm.provider.LlmProvider;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Flows saved with the standard nodes' LLM node ({@code llm}) and its service ({@code
 * llm-endpoint}), in their saved shape, deploy and answer in a real engine against a stand-in.
 */
class OldLlmTest {
  static final String OPENAI_ANSWER =
      "{\"model\":\"gpt-4o-mini\",\"choices\":[{\"message\":{\"content\":\"Hi Ada\"},\"finish_reason\":\"stop\"}],"
          + "\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":2,\"total_tokens\":9}}";
  static final String CLAUDE_ANSWER =
      "{\"model\":\"claude-x\",\"content\":[{\"type\":\"text\",\"text\":\"Hi Ada\"}],\"stop_reason\":\"end_turn\","
          + "\"usage\":{\"input_tokens\":7,\"output_tokens\":2}}";

  /** At start, sends one message {name: Ada}. */
  @NodeType(id = "old-llm-test-go", name = "Go", category = "triggers")
  public static class Go implements TriggerNode<Go.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual().start(() -> host.emit("out", host.newMessage(host.json().objectNode().put("name", "Ada"))));
    }
  }

  /** Puts an error's words in the payload, for the sink, which keeps payloads only. */
  @NodeType(id = "old-llm-test-words", name = "Words", category = "general")
  public static class Words implements ProcessNode<Words.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("refused", in.error().what())));
    }
  }

  /** The LLM node's settings exactly as the standard nodes saved them. */
  static Map<String, Object> savedConfig() {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("endpoint", "old-llm");
    c.put("model", "gpt-4o-mini");
    c.put("systemPrompt", "Be brief.");
    c.put("userPrompt", "Say hi to {{payload.name}}");
    c.put("temperature", 0.2);
    c.put("maxTokens", 100);
    c.put("jsonOutput", false);
    c.put("resultPath", "payload.reply");
    c.put("keepRaw", false);
    c.put("timeoutSeconds", 30);
    c.put("retries", 2);
    c.put("tokenField", "max_tokens");
    return c;
  }

  /** Deploys Go -> llm (saved settings) -> sink, its error to Words -> sink; what arrived. */
  static List<SmallServer.Arrived> run(LlmEndpointOld service, Map<String, Object> config) throws Exception {
    try (SmallServer server =
        SmallServer.start(LlmOld.class, LlmEndpointOld.class, LlmCompletion.class, Go.class, Words.class)) {
      server.service("old-llm", service);
      server.node("go", "old-llm-test-go", Map.of());
      server.node("llm", "llm", config);
      server.node("words", "old-llm-test-words", Map.of());
      server.wire("go", "out", "llm").toSink("llm", "out");
      server.wire("llm", "error", "words").toSink("words", "out");
      server.deploy();
      server.awaitArrived(1, Duration.ofSeconds(60));
      return server.arrived();
    }
  }

  static JsonNode body(FakeService.Seen s) {
    return JsonMapper.shared().readTree(s.text());
  }

  @Test
  void aSavedOpenAiStyleFlowDeploysAndAnswersAsBefore() throws Exception {
    try (FakeService fake = FakeService.start()) {
      fake.keepBodies(64 * 1024);
      fake.on("POST", "/v1/chat/completions", s -> Answer.json(OPENAI_ANSWER));
      // saved without the /v1 part, as the standard service asked
      List<SmallServer.Arrived> arrived = run(new LlmEndpointOld("openai", fake.base(), "sk-fake"), savedConfig());

      assertThat(arrived).hasSize(1);
      JsonNode reply = arrived.get(0).payload().path("reply");
      assertThat(reply.path("content").asString()).isEqualTo("Hi Ada");
      assertThat(reply.path("model").asString()).isEqualTo("gpt-4o-mini");
      assertThat(reply.path("usage").path("totalTokens").asInt()).isEqualTo(9);
      assertThat(arrived.get(0).payload().path("name").asString()).isEqualTo("Ada");

      FakeService.Seen seen = fake.seen().getFirst();
      assertThat(seen.path()).isEqualTo("/v1/chat/completions");
      assertThat(seen.header("Authorization")).isEqualTo("Bearer sk-fake");
      JsonNode sent = body(seen);
      assertThat(sent.path("model").asString()).isEqualTo("gpt-4o-mini");
      assertThat(sent.path("temperature").asDouble()).isEqualTo(0.2);
      assertThat(sent.path("max_tokens").asInt()).isEqualTo(100);
      assertThat(sent.has("max_completion_tokens")).isFalse();
      assertThat(sent.path("messages").get(0).path("content").asString()).isEqualTo("Be brief.");
      assertThat(sent.path("messages").get(1).path("content").asString()).isEqualTo("Say hi to Ada");
    }
  }

  @Test
  void aSavedClaudeStyleFlowKeepsItsTokenDefaultAndTemperature() throws Exception {
    try (FakeService fake = FakeService.start()) {
      fake.keepBodies(64 * 1024);
      fake.on("POST", "/v1/messages", s -> Answer.json(CLAUDE_ANSWER));
      Map<String, Object> c = savedConfig();
      c.put("model", "claude-x");
      c.remove("maxTokens");
      List<SmallServer.Arrived> arrived = run(new LlmEndpointOld("claude", fake.base() + "/", "ak-fake"), c);

      assertThat(arrived.get(0).payload().path("reply").path("content").asString()).isEqualTo("Hi Ada");
      FakeService.Seen seen = fake.seen().getFirst();
      assertThat(seen.path()).isEqualTo("/v1/messages");
      assertThat(seen.header("x-api-key")).isEqualTo("ak-fake");
      JsonNode sent = body(seen);
      assertThat(sent.path("max_tokens").asInt()).isEqualTo(LlmOld.CLAUDE_MAX_TOKENS);
      assertThat(sent.path("temperature").asDouble()).isEqualTo(0.2);
    }
  }

  @Test
  void aClaudeServiceWithoutAKeyIsRefusedWithNothingSent() throws Exception {
    try (FakeService fake = FakeService.start()) {
      fake.on("POST", "/v1/messages", s -> Answer.json(CLAUDE_ANSWER));
      List<SmallServer.Arrived> arrived = run(new LlmEndpointOld("claude", fake.base(), null), savedConfig());

      assertThat(arrived.get(0).payload().path("refused").asString())
          .startsWith("Nothing was sent")
          .contains("claude style needs an API key");
      assertThat(fake.seen()).isEmpty();
    }
  }

  @Test
  void jsonOutputBecomesTheReplyFormat() {
    LlmOld.Config plain = config(false, null);
    LlmOld.Config json = config(true, null);
    LlmOld.Config schema = config(true, JsonMapper.shared().readTree("{\"type\":\"object\"}"));
    assertThat(LlmOld.asCompletion(plain, false).replyFormat()).isEqualTo("text");
    assertThat(LlmOld.asCompletion(json, false).replyFormat()).isEqualTo("json");
    assertThat(LlmOld.asCompletion(schema, false).replyFormat()).isEqualTo("json-schema");
    assertThat(LlmOld.asCompletion(schema, false).jsonSchema()).isNotNull();
    assertThat(LlmOld.asCompletion(plain, false).attachments()).isEqualTo("none");
    assertThat(LlmOld.asCompletion(plain, false).timeoutSeconds()).isEqualTo(60);
  }

  @Test
  void theDraftCheckNamesTheOldFields() {
    LlmOld.Config noEndpoint =
        new LlmOld.Config(null, "m", null, "hi", null, null, null, null, null, null, null, null, 11, null);
    List<Problem> p = new LlmOld().validate(noEndpoint, null);
    assertThat(p).extracting(Problem::field).contains("endpoint", "retries").doesNotContain("provider");
  }

  static LlmOld.Config config(boolean jsonOutput, JsonNode schema) {
    return new LlmOld.Config(
        "old-llm", "m", null, "hi", null, null, null, jsonOutput, schema, null, null, null, null, null);
  }

  /** Both were offered for new flows, beside the types that replace them. */
  @Test
  void theOldTypesAreNotOfferedForNewFlowsAndNameWhatReplacesThem() {
    NodeType node = LlmOld.class.getAnnotation(NodeType.class);
    assertThat(node.palette()).isFalse();
    assertThat(node.replacedBy()).isEqualTo(LlmCompletion.class.getAnnotation(NodeType.class).id());
    ServiceType service = LlmEndpointOld.class.getAnnotation(ServiceType.class);
    assertThat(service.palette()).isFalse();
    assertThat(service.replacedBy()).isEqualTo(LlmProvider.class.getAnnotation(ServiceType.class).id());
  }
}
