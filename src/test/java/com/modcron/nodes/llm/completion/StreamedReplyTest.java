// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static com.modcron.nodes.llm.completion.LlmCompletionTest.recorded;
import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.nodes.llm.provider.LlmProvider;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** LLM Completion with Answer as: stream, in a real engine, against stand-ins. */
class StreamedReplyTest {
  static final Duration WAIT = Duration.ofSeconds(30);

  FakeService fake;

  @BeforeEach
  void up() throws Exception {
    fake = FakeService.start();
  }

  @AfterEach
  void down() {
    fake.close();
  }

  LlmProvider service(String preset, String style, String path) {
    return new LlmProvider(preset, style, fake.base() + path, "sk-test", "us-east-1", "AKIAEXAMPLE", "secret", null, null);
  }

  JsonNode sent() {
    return JsonMapper.shared().readTree(fake.seen().getFirst().text());
  }

  static Answer sse(String body) {
    return Answer.status(200, body).header("Content-Type", "text/event-stream");
  }

  @Test
  void openAiTextGoesOutOnTheStreamAndTheResultFollowsTheEndOnOut() throws Exception {
    fake.on("POST", "/v1/chat/completions", s -> sse(recorded("openai/stream.sse")));
    StreamRig.Run r = StreamRig.run(service("openai", null, "/v1"), Map.of(), 3, true, WAIT);
    assertThat(r.collected().path("head").asString()).isEqualTo("Hello there");
    assertThat(r.collected().path("type").asString()).isEqualTo("text/plain; charset=utf-8");
    JsonNode reply = r.result().path("reply");
    assertThat(reply.path("content").asString()).isEqualTo("Hello there");
    assertThat(reply.path("stopReason").asString()).isEqualTo("stop");
    assertThat(reply.path("usage").path("totalTokens").asInt()).isEqualTo(11);
    assertThat(r.result().path("name").asString()).isEqualTo("Ada"); // the message, with the reply
    assertThat(r.ended().path("status").asString()).isEqualTo("ended");
    assertThat(r.indexOf(r.result())).isGreaterThan(r.indexOf(r.ended())); // after the end
    assertThat(sent().path("stream").asBoolean()).isTrue();
    assertThat(sent().path("stream_options").path("include_usage").asBoolean()).isTrue();
    assertThat(fake.seen().getFirst().header("Accept")).isEqualTo("text/event-stream");
    assertThat(fake.seen()).hasSize(1);
  }

  @Test
  void providerEventsPassEveryByteOnUnchanged() throws Exception {
    String answer = recorded("openai/stream.sse");
    fake.on("POST", "/v1/chat/completions", s -> sse(answer));
    StreamRig.Run r =
        StreamRig.run(service("openai", null, "/v1"), Map.of("streamCarries", "provider events"), 3, true, WAIT);
    assertThat(r.collected().path("head").asString()).isEqualTo(answer);
    assertThat(r.collected().path("type").asString()).isEqualTo("text/event-stream");
    assertThat(r.result().path("reply").path("content").asString()).isEqualTo("Hello there");
  }

  @Test
  void anthropicStreamsFromItsMessagesEndpoint() throws Exception {
    fake.on("POST", "/v1/messages", s -> sse(recorded("anthropic/stream.sse")));
    StreamRig.Run r = StreamRig.run(service("anthropic", null, "/v1"), Map.of("maxTokens", 50), 3, true, WAIT);
    assertThat(r.collected().path("head").asString()).isEqualTo("Hello!");
    assertThat(r.result().path("reply").path("stopReason").asString()).isEqualTo("end_turn");
    assertThat(sent().path("stream").asBoolean()).isTrue();
  }

  @Test
  void geminiStreamsFromStreamGenerateContent() throws Exception {
    fake.on("POST", "/v1beta/models/m-1:streamGenerateContent", s -> sse(recorded("gemini/stream.sse")));
    StreamRig.Run r = StreamRig.run(service("gemini", null, "/v1beta"), Map.of(), 3, true, WAIT);
    assertThat(r.result()).as(r.arrived().toString()).isNotNull();
    assertThat(r.collected().path("head").asString())
        .isEqualTo(r.result().path("reply").path("content").asString())
        .isNotEmpty();
    assertThat(fake.seen().getFirst().q("alt")).isEqualTo("sse");
  }

  /** An answer of these bytes (the kit's answers are text). */
  static Answer bytes(byte[] body, String type) {
    Answer a = Answer.status(200, "");
    return new Answer(a.status(), Map.of("Content-Type", type), body, a.generatedBytes(),
        a.generatedPrefix(), a.generatedSuffix(), a.kind(), a.delay(), a.sized());
  }

  @Test
  void bedrockStreamsAwsEventStreamSigned() throws Exception {
    java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
    all.writeBytes(EventStreamTest.event("messageStart", "{\"role\":\"assistant\"}"));
    all.writeBytes(EventStreamTest.event("contentBlockDelta", "{\"contentBlockIndex\":0,\"delta\":{\"text\":\"Bon\"}}"));
    all.writeBytes(EventStreamTest.event("contentBlockDelta", "{\"contentBlockIndex\":0,\"delta\":{\"text\":\"jour\"}}"));
    all.writeBytes(EventStreamTest.event("messageStop", "{\"stopReason\":\"end_turn\"}"));
    all.writeBytes(EventStreamTest.event("metadata", "{\"usage\":{\"inputTokens\":5,\"outputTokens\":2,\"totalTokens\":7}}"));
    byte[] answer = all.toByteArray();
    fake.on(
        "POST",
        "/model/m-1/converse-stream",
        s -> bytes(answer, EventStream.TYPE));
    StreamRig.Run r = StreamRig.run(
            new LlmProvider("custom", "bedrock", fake.base(), null, "us-east-1", "AKIAEXAMPLE", "secret", null, null),
            Map.of(), 3, true, WAIT);
    assertThat(r.collected().path("head").asString()).as(r.arrived().toString()).isEqualTo("Bonjour");
    assertThat(r.result().path("reply").path("usage").path("totalTokens").asInt()).isEqualTo(7);
    assertThat(fake.seen().getFirst().header("Authorization")).startsWith("AWS4-HMAC-SHA256");
    assertThat(fake.seen().getFirst().header("Accept")).isEqualTo(EventStream.TYPE);
  }

  @Test
  void aRefusalBeforeTheStreamGoesToTheErrorOutputAndNothingIsStreamed() throws Exception {
    fake.on(
        "POST",
        "/v1/chat/completions",
        s -> Answer.status(401, "{\"error\":{\"message\":\"Incorrect API key provided\"}}")
            .header("Content-Type", "application/json"));
    StreamRig.Run r = StreamRig.run(service("openai", null, "/v1"), Map.of(), 1, true, WAIT);
    assertThat(r.error().path("refused").asString()).contains("Incorrect API key provided").doesNotContain("sk-test");
    assertThat(r.collected()).isNull();
    assertThat(r.ended()).isNull();
    assertThat(r.result()).isNull();
  }

  @Test
  void streamOnWithNothingOnReplyIsRefusedAtTheDraftCheck() throws Exception {
    StreamRig.Run r = StreamRig.run(service("openai", null, "/v1"), Map.of(), 0, false, WAIT);
    assertThat(r.refused()).contains("nothing is connected to the 'reply' stream output").contains("answer as message");
    assertThat(fake.seen()).isEmpty();
  }

  @Test
  void aStreamThatBreaksOffFailsAndTheMessageGoesToTheErrorOutputSayingItMayBeCharged() throws Exception {
    String half =
        "data: {\"model\":\"m-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hel\"}}]}\n\n"
            + "data: {\"model\":\"m-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"lo\"";
    fake.on("POST", "/v1/chat/completions", s -> sse(half));
    StreamRig.Run r = StreamRig.run(service("openai", null, "/v1"), Map.of(), 2, true, WAIT);
    assertThat(r.ended()).as(r.arrived().toString()).isNotNull();
    assertThat(r.ended().path("status").asString()).isEqualTo("failed");
    assertThat(r.error().path("refused").asString()).contains("may have been charged").doesNotContain("try again");
    assertThat(r.result()).isNull();
  }

  @Test
  void aJsonReplyThatIsNotJsonIsStreamedThenGoesToTheErrorOutputInWords() throws Exception {
    fake.on("POST", "/v1/chat/completions", s -> sse(recorded("openai/stream.sse")));
    StreamRig.Run r =
        StreamRig.run(service("openai", null, "/v1"), Map.of("replyFormat", "json"), 3, true, WAIT);
    assertThat(r.collected().path("head").asString()).isEqualTo("Hello there");
    assertThat(r.ended().path("status").asString()).isEqualTo("ended");
    assertThat(r.error().path("refused").asString()).contains("not valid JSON").contains("may have been charged");
    assertThat(r.result()).isNull();
  }
}
