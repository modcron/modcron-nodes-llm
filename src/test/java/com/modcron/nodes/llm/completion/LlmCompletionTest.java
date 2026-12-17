// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Message;
import com.modcron.nodes.llm.provider.LlmProvider;
import com.modcron.testing.NodeHarness;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** LLM Completion against stand-ins of each API style, answering with the providers' recorded shapes. */
class LlmCompletionTest {
  static final JsonMapper JSON = JsonMapper.shared();
  static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0, 0, 13};

  FakeService fake;

  @BeforeEach
  void up() throws IOException {
    fake = FakeService.start();
  }

  @AfterEach
  void down() {
    fake.close();
  }

  static String recorded(String path) {
    try (InputStream s = LlmCompletionTest.class.getResourceAsStream("/standin/" + path)) {
      return new String(s.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  LlmProvider service(String preset, String style, String path, String key) {
    return new LlmProvider(preset, style, fake.base() + path, key, "us-east-1", "AKIAEXAMPLE", "secret", null, null);
  }

  NodeHarness node(LlmProvider p, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>();
    c.put("provider", "llm");
    c.put("model", "m-1");
    c.put("userPrompt", "Hello {{payload.name}}");
    c.putAll(config);
    return NodeHarness.of(LlmCompletion.class).config(c).service("llm", p).start();
  }

  JsonNode sent(int i) {
    return JSON.readTree(fake.seen().get(i).text());
  }

  // ---------------------------------------------------------------- openai

  @Test
  void openAiTakesEachSettingInItsOwnFieldAndOtherParametersLast() {
    fake.on("POST", "/v1/chat/completions", s -> Answer.json(recorded("openai/chat.json")));
    Map<String, Object> c = new HashMap<>();
    c.put("systemPrompt", "Be brief");
    c.put("temperature", 0.3);
    c.put("topP", 0.9);
    c.put("topK", 40);
    c.put("maxTokens", 200);
    c.put("stopSequences", "END\nSTOP");
    c.put("seed", 7);
    c.put("reasoning", "low");
    c.put("thinkingBudget", 2000);
    c.put("otherParameters", JSON.readTree("{\"presence_penalty\":0.5,\"temperature\":0.1}"));
    try (NodeHarness h = node(service("custom", "openai", "/v1", "sk-test"), c)) {
      h.send("{\"name\":\"Ada\"}");
      JsonNode r = h.next("out").payload().path("reply");
      assertThat(r.path("content").asString()).isEqualTo("The image shows a wooden boardwalk.");
      assertThat(r.path("model").asString()).isEqualTo("gpt-4o-2024-08-06");
      assertThat(r.path("stopReason").asString()).isEqualTo("stop");
      assertThat(r.path("usage").path("totalTokens").asLong()).isEqualTo(1163);
    }
    JsonNode b = sent(0);
    assertThat(fake.seen().get(0).header("Authorization")).isEqualTo("Bearer sk-test");
    assertThat(b.path("messages").get(0).path("role").asString()).isEqualTo("system");
    assertThat(b.path("messages").get(1).path("content").asString()).isEqualTo("Hello Ada");
    assertThat(b.path("temperature").asDouble()).isEqualTo(0.1); // Other parameters win
    assertThat(b.path("top_p").asDouble()).isEqualTo(0.9);
    assertThat(b.has("top_k")).isFalse();
    assertThat(b.path("max_tokens").asInt()).isEqualTo(200); // a custom server: max_tokens
    assertThat(b.path("stop").toString()).isEqualTo("[\"END\",\"STOP\"]");
    assertThat(b.path("seed").asLong()).isEqualTo(7);
    assertThat(b.path("reasoning_effort").asString()).isEqualTo("low");
    assertThat(b.path("presence_penalty").asDouble()).isEqualTo(0.5);
    assertThat(b.has("stream")).isFalse();
  }

  @Test
  void openAiItselfGetsMaxCompletionTokensAndAStrictSchema() {
    fake.on("POST", "/v1/chat/completions", s -> Answer.json(
        "{\"model\":\"x\",\"choices\":[{\"message\":{\"content\":\"{\\\"a\\\":1}\"},\"finish_reason\":\"stop\"}]}"));
    try (NodeHarness h =
        node(
            service("openai", null, "/v1", "sk"),
            Map.of(
                "maxTokens", 50,
                "replyFormat", "json-schema",
                "jsonSchema", JSON.readTree("{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"number\"}}}")))) {
      h.send("{}");
      assertThat(h.next("out").payload().path("reply").path("content").path("a").asInt()).isEqualTo(1);
    }
    JsonNode b = sent(0);
    assertThat(b.path("max_completion_tokens").asInt()).isEqualTo(50);
    assertThat(b.path("response_format").path("type").asString()).isEqualTo("json_schema");
    assertThat(b.path("response_format").path("json_schema").path("strict").asBoolean()).isTrue();
  }

  // ---------------------------------------------------------------- anthropic

  @Test
  void anthropicGetsThinkingEffortAndSchemaAndNoSamplingFields() {
    fake.on("POST", "/v1/messages", s -> Answer.json(recorded("anthropic/message.json")));
    Map<String, Object> c = new HashMap<>();
    c.put("systemPrompt", "Be kind");
    c.put("temperature", 0.5);
    c.put("thinkingBudget", 2048);
    c.put("reasoning", "high");
    c.put("stopSequences", "###");
    try (NodeHarness h = node(service("anthropic", null, "/v1", "ak"), c)) {
      h.send("{\"name\":\"Bo\"}");
      JsonNode r = h.next("out").payload().path("reply");
      assertThat(r.path("content").asString()).isEqualTo("Hi! My name is Claude.");
      assertThat(r.path("thinking").asString()).isEqualTo("The user wants a greeting.");
      assertThat(r.path("usage").path("outputTokens").asLong()).isEqualTo(503);
    }
    JsonNode b = sent(0);
    assertThat(fake.seen().get(0).header("x-api-key")).isEqualTo("ak");
    assertThat(b.path("system").asString()).isEqualTo("Be kind");
    assertThat(b.path("max_tokens").asInt()).isEqualTo(4096 + 2048);
    assertThat(b.path("thinking").toString()).isEqualTo("{\"type\":\"enabled\",\"budget_tokens\":2048}");
    assertThat(b.path("output_config").path("effort").asString()).isEqualTo("high");
    assertThat(b.path("stop_sequences").get(0).asString()).isEqualTo("###");
    assertThat(b.has("temperature")).isFalse();
  }

  @Test
  void aRefusalGoesToTheErrorOutputInTheProvidersWords() {
    fake.on("POST", "/v1/messages", s -> Answer.json(
        "{\"model\":\"m\",\"content\":[],\"stop_reason\":\"refusal\",\"stop_details\":{\"type\":\"refusal\",\"explanation\":\"Not something I can help with.\"},\"usage\":{}}"));
    try (NodeHarness h = node(service("anthropic", null, "/v1", "ak"), Map.of())) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("The model refused: Not something I can help with.");
    }
  }

  // ---------------------------------------------------------------- gemini

  @Test
  void geminiPutsSamplingInGenerationConfigAndCountsThoughts() {
    fake.on("POST", "/v1beta/models/gemini-2.5-flash:generateContent", s -> Answer.json(recorded("gemini/generate.json")));
    Map<String, Object> c = new HashMap<>();
    c.put("model", "models/gemini-2.5-flash");
    c.put("systemPrompt", "Short");
    c.put("temperature", 0.2);
    c.put("topK", 20);
    c.put("maxTokens", 300);
    c.put("seed", 3);
    c.put("thinkingBudget", 1024);
    c.put("replyFormat", "json");
    c.put("otherParameters", JSON.readTree("{\"generationConfig\":{\"candidateCount\":1}}"));
    fake.override("POST", "/v1beta/models/gemini-2.5-flash:generateContent", s -> Answer.json(
        recorded("gemini/generate.json").replace("AI learns patterns from data.", "[1,2]")));
    try (NodeHarness h = node(service("gemini", null, "/v1beta", "gk"), c)) {
      h.send("{}");
      JsonNode r = h.next("out").payload().path("reply");
      assertThat(r.path("content").toString()).isEqualTo("[1,2]");
      assertThat(r.path("thinking").asString()).isEqualTo("Thinking about it...");
      assertThat(r.path("usage").path("outputTokens").asLong()).isEqualTo(32);
      assertThat(r.path("usage").path("reasoningTokens").asLong()).isEqualTo(25);
    }
    JsonNode b = sent(0);
    assertThat(fake.seen().get(0).header("x-goog-api-key")).isEqualTo("gk");
    assertThat(b.path("systemInstruction").path("parts").get(0).path("text").asString()).isEqualTo("Short");
    JsonNode g = b.path("generationConfig");
    assertThat(g.path("temperature").asDouble()).isEqualTo(0.2);
    assertThat(g.path("topK").asInt()).isEqualTo(20);
    assertThat(g.path("maxOutputTokens").asInt()).isEqualTo(300);
    assertThat(g.path("seed").asInt()).isEqualTo(3);
    assertThat(g.path("responseMimeType").asString()).isEqualTo("application/json");
    assertThat(g.path("thinkingConfig").path("thinkingBudget").asInt()).isEqualTo(1024);
    assertThat(g.path("candidateCount").asInt()).isEqualTo(1); // merged, the rest kept
  }

  // ---------------------------------------------------------------- bedrock

  @Test
  void bedrockSignsAndPutsSettingsInInferenceConfig() {
    fake.on("POST", "/model/anthropic.claude-v2%3A1/converse", s -> Answer.json(recorded("bedrock/converse.json")));
    Map<String, Object> c = new HashMap<>();
    c.put("model", "anthropic.claude-v2:1");
    c.put("maxTokens", 100);
    c.put("temperature", 0.7);
    c.put("topK", 5);
    try (NodeHarness h = node(service("custom", "bedrock", "", null), c)) {
      h.send("{}");
      JsonNode r = h.next("out").payload().path("reply");
      assertThat(r.path("content").asString()).isEqualTo("Bonjour, je m'appelle Claude.");
      assertThat(r.path("usage").path("totalTokens").asLong()).isEqualTo(33);
    }
    assertThat(fake.seen().get(0).header("Authorization")).startsWith("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/");
    JsonNode b = sent(0);
    assertThat(b.path("inferenceConfig").path("maxTokens").asInt()).isEqualTo(100);
    assertThat(b.path("additionalModelRequestFields").path("top_k").asInt()).isEqualTo(5);
    assertThat(b.path("messages").get(0).path("content").get(0).path("text").asString()).isEqualTo("Hello ");
  }

  // ---------------------------------------------------------------- attachments

  @Test
  void anImageAttachmentIsSentAsBase64InEachStylesShape() {
    fake.on("POST", "/v1/chat/completions", s -> Answer.json(recorded("openai/chat.json")));
    fake.on("POST", "/v1/messages", s -> Answer.json(recorded("anthropic/message.json")));
    fake.on("POST", "/v1beta/models/m-1:generateContent", s -> Answer.json(recorded("gemini/generate.json")));
    fake.on("POST", "/model/m-1/converse", s -> Answer.json(recorded("bedrock/converse.json")));
    String b64 = Base64.getEncoder().encodeToString(PNG);
    for (LlmProvider p :
        List.of(
            service("custom", "openai", "/v1", "k"),
            service("anthropic", null, "/v1", "k"),
            service("gemini", null, "/v1beta", "k"),
            service("custom", "bedrock", "", null))) {
      try (NodeHarness h = node(p, Map.of("attachments", "all"))) {
        Message m = h.message("{}").withAttachment("photo", "application/octet-stream", PNG);
        h.send(m);
        h.next("out");
      }
    }
    assertThat(sent(0).path("messages").get(0).path("content").get(1).path("image_url").path("url").asString())
        .isEqualTo("data:image/png;base64," + b64);
    JsonNode a = sent(1).path("messages").get(0).path("content").get(0);
    assertThat(a.path("type").asString()).isEqualTo("image");
    assertThat(a.path("source").path("media_type").asString()).isEqualTo("image/png");
    assertThat(a.path("source").path("data").asString()).isEqualTo(b64);
    assertThat(sent(2).path("contents").get(0).path("parts").get(0).path("inlineData").path("data").asString())
        .isEqualTo(b64);
    JsonNode img = sent(3).path("messages").get(0).path("content").get(0).path("image");
    assertThat(img.path("format").asString()).isEqualTo("png");
    assertThat(img.path("source").path("bytes").asString()).isEqualTo(b64);
  }

  @Test
  void anAttachmentOfAnotherKindOrOverTheLimitIsRefusedInWordsBeforeAnyCall() {
    try (NodeHarness h = node(service("custom", "openai", "/v1", "k"), Map.of("attachments", "all", "mediaLimitMb", 1))) {
      h.send(h.message("{}").withAttachment("notes.txt", "text/plain", "hi".getBytes()));
      assertThat(h.nextError().error().what())
          .isEqualTo("notes.txt is text/plain: only PNG, JPEG, GIF and WebP images and PDFs can be sent");
      h.send(h.message("{}").withAttachment("big.png", "image/png", new byte[1024 * 1024 + 1]));
      assertThat(h.nextError().error().what()).contains("more than 1 MB with big.png");
      h.send(h.message("{}"));
      h.nextError(); // no stand-in answer scripted: refused by the fake, as a call
    }
    assertThat(fake.seen()).hasSize(1);
  }

  @Test
  void aNamedAttachmentThatIsMissingIsNamedInTheError() {
    try (NodeHarness h = node(service("custom", "openai", "/v1", "k"), Map.of("attachments", "named", "attachmentNames", "scan, photo"))) {
      h.send(h.message("{}").withAttachment("photo", "image/png", PNG));
      assertThat(h.nextError().error().what()).isEqualTo("The message has no attachment named 'scan'; it has photo");
    }
  }

  // ---------------------------------------------------------------- other parameters, errors

  @Test
  void otherParametersThatAreNotAnObjectAreRefusedInWords() {
    assertThatThrownBy(() -> Calls.other(JSON.readTree("[1]")))
        .hasMessage("Other parameters must be a JSON object, such as {\"presence_penalty\": 0.5}, not a list");
    assertThat(Checks.validate(config(Map.of("otherParameters", JSON.readTree("\"x\"")))))
        .anyMatch(p -> p.field().equals("otherParameters"));
  }

  @Test
  void theProvidersErrorWordsAreShownAndTheKeyNever() {
    fake.on("POST", "/v1/chat/completions", s -> Answer.status(400,
        "{\"error\":{\"message\":\"Unsupported parameter: 'max_tokens' (key sk-hidden)\",\"type\":\"invalid_request_error\"}}"));
    try (NodeHarness h = node(service("custom", "openai", "/v1", "sk-hidden"), Map.of())) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("Unsupported parameter: 'max_tokens'").doesNotContain("sk-hidden");
    }
  }

  @Test
  void aServerErrorIsNeverSentAgain() {
    fake.on("POST", "/v1/chat/completions", s -> Answer.status(503, "{\"error\":{\"message\":\"overloaded\"}}"));
    try (NodeHarness h = node(service("custom", "openai", "/v1", "k"), Map.of())) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("overloaded").contains("may or may not have been carried out");
    }
    assertThat(fake.seen()).hasSize(1);
  }

  @Test
  void anAnswerThatCannotBeReadSaysTheCallWasCarriedOut() {
    fake.on("POST", "/v1/chat/completions", s -> Answer.json("{\"choices\":[]}"));
    try (NodeHarness h = node(service("custom", "openai", "/v1", "k"), Map.of())) {
      h.send("{}");
      assertThat(h.nextError().error().what())
          .startsWith("The answer has no choices")
          .contains("was carried out, so it may have been charged");
    }
  }

  @Test
  void anAnswerLargerThanTheShareIsReadAloneOnceSentNeverDropped() {
    String big = "x".repeat(3 * 1024 * 1024);
    fake.on("POST", "/v1/chat/completions", s -> Answer.json(
        "{\"model\":\"m\",\"choices\":[{\"message\":{\"content\":\"" + big + "\"},\"finish_reason\":\"stop\"}]}"));
    Map<String, Object> c = new HashMap<>();
    c.put("provider", "llm");
    c.put("model", "m");
    c.put("userPrompt", "hi");
    c.put("timeoutSeconds", 60);
    long start = System.nanoTime();
    try (NodeHarness h =
        NodeHarness.of(LlmCompletion.class)
            .config(c)
            .service("llm", service("custom", "openai", "/v1", "k"))
            .workMemory(2L * 1024 * 1024)
            .start()) {
      h.send("{}");
      // 3 MiB of reply, about 30 MiB to read, on a 2 MiB share: given alone, as nothing else holds
      assertThat(h.next("out").payload().path("reply").path("content").asString()).hasSize(big.length());
    }
    assertThat((System.nanoTime() - start) / 1_000_000_000L).isLessThan(20);
    assertThat(fake.seen()).hasSize(1);
  }

  @Test
  void elevenLabsIsRefusedForChat() {
    try (NodeHarness h = node(service("elevenlabs", null, "", "k"), Map.of())) {
      h.send("{}");
      assertThat(h.nextError().error().what()).startsWith("LLM Completion does not work with the LLM provider service 'llm' (ElevenLabs)");
    }
  }

  static LlmCompletion.Config config(Map<String, ?> over) {
    Map<String, Object> c = new HashMap<>();
    c.put("provider", "llm");
    c.put("model", "m");
    c.put("userPrompt", "hi");
    c.putAll(over);
    return JSON.convertValue(c, LlmCompletion.Config.class);
  }

  @Test
  void aNodeWithNoProviderGetsOneLineAboutItFromTheDraftCheck() {
    Throwable refused =
        org.assertj.core.api.Assertions.catchThrowable(
            () -> NodeHarness.of(LlmCompletion.class).config(Map.of("provider", "", "model", "m", "userPrompt", "hi")).start());
    String said = String.valueOf(refused == null ? null : refused.getMessage());
    // the server's own line only: the node adds no second "Choose … service" of its own
    assertThat(said.split("Choose an? ", -1)).as("said once: " + said).hasSize(2);
  }
}
