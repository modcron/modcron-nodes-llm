// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Choice;
import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Speech to Text against stand-ins of OpenAI, Groq, Gemini and ElevenLabs. */
class SpeechToTextTest {
  Stand s;

  @BeforeEach
  void up() throws Exception {
    s = new Stand();
  }

  @AfterEach
  void down() {
    s.close();
  }

  /** A message carrying audio (text standing in for its bytes). */
  static Message withAudio(NodeHarness h, String name, String type, byte[] bytes) {
    return h.message("{\"id\":1}").withAttachment(name, type, bytes);
  }

  static Message withAudio(NodeHarness h, String name, String type) {
    return withAudio(h, name, type, "OggS-audio".getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void openAiTranscribesTheOnlyAudioAttachmentWithGptTranscribe() {
    s.fake.on("POST", "/v1/audio/transcriptions", r -> Stand.json("openai/transcription.json"));
    try (NodeHarness h =
        Stand.node(SpeechToText.class, s.openAi(), Map.of("language", "en", "prompt", "Names: Modcron")).start()) {
      h.send(withAudio(h, "memo.ogg", "audio/ogg").withAttachment("notes.txt", "text/plain", new byte[] {1}));
      Message out = h.next("out");
      JsonNode t = out.payload().path("transcript");
      assertThat(t.path("text").asString()).startsWith("Imagine the wildest idea");
      assertThat(t.path("model").asString()).isEqualTo("gpt-transcribe");
      assertThat(t.path("attachment").asString()).isEqualTo("memo.ogg");
      assertThat(t.has("raw")).isFalse();
      assertThat(out.payload().path("id").asInt()).isEqualTo(1);
      FakeService.Seen seen = s.fake.seen().getFirst();
      assertThat(seen.header("Authorization")).isEqualTo("Bearer " + Stand.KEY);
      assertThat(seen.header("Content-Type")).startsWith("multipart/form-data; boundary=");
      String body = seen.text();
      assertThat(body)
          .contains("name=\"file\"; filename=\"memo.ogg\"")
          .contains("Content-Type: audio/ogg")
          .contains("OggS-audio")
          .contains("name=\"model\"\r\n\r\ngpt-transcribe")
          .contains("name=\"languages[]\"\r\n\r\nen")
          .doesNotContain("name=\"language\"")
          .contains("name=\"prompt\"\r\n\r\nNames: Modcron");
    }
  }

  @Test
  void gptTranscribeGetsTheLanguageAsItsListAndOlderModelsAndOtherServersKeepTheSingleField() throws Exception {
    s.fake.on("POST", "/v1/audio/transcriptions", r -> Stand.json("openai/transcription.json"));
    try (NodeHarness h = Stand.node(SpeechToText.class, s.openAi(), Map.of("language", "de")).start()) {
      h.send(withAudio(h, "a.ogg", "audio/ogg"));
      h.next("out");
    }
    String body = s.fake.seen().getLast().text();
    assertThat(body).contains("name=\"languages[]\"\r\n\r\nde").doesNotContain("name=\"language\"");
    for (String model : new String[] {"whisper-1", "gpt-4o-transcribe"}) {
      try (NodeHarness h =
          Stand.node(SpeechToText.class, s.openAi(), Map.of("language", "de", "model", model)).start()) {
        h.send(withAudio(h, "a.ogg", "audio/ogg"));
        h.next("out");
      }
      body = s.fake.seen().getLast().text();
      assertThat(body).as(model).contains("name=\"language\"\r\n\r\nde").doesNotContain("languages[]");
    }
    try (NodeHarness h = Stand.node(SpeechToText.class, s.compatible(), Map.of("language", "de", "model", "m")).start()) {
      h.send(withAudio(h, "a.ogg", "audio/ogg"));
      h.next("out");
    }
    assertThat(s.fake.seen().getLast().text()).contains("name=\"language\"\r\n\r\nde").doesNotContain("languages[]");
    try (NodeHarness h = Stand.node(SpeechToText.class, s.openAi(), Map.of()).start()) {
      h.send(withAudio(h, "a.ogg", "audio/ogg"));
      h.next("out");
    }
    assertThat(s.fake.seen().getLast().text()).doesNotContain("language");
  }

  @Test
  void theRecordingIsDroppedFromTheMessageUnlessKeepTheAudioIsOn() {
    s.fake.on("POST", "/v1/audio/transcriptions", r -> Stand.json("openai/transcription.json"));
    try (NodeHarness h = Stand.node(SpeechToText.class, s.openAi(), Map.of()).start()) {
      h.send(withAudio(h, "memo.ogg", "audio/ogg").withAttachment("notes.txt", "text/plain", new byte[] {1}));
      assertThat(h.next("out").attachments()).containsOnlyKeys("notes.txt");
    }
    try (NodeHarness h = Stand.node(SpeechToText.class, s.openAi(), Map.of("keepAudio", true)).start()) {
      h.send(withAudio(h, "memo.ogg", "audio/ogg"));
      assertThat(h.next("out").attachments()).containsOnlyKeys("memo.ogg");
    }
  }

  @Test
  void groqGetsItsOwnDefaultModelAndTheRawAnswerIsKeptWhenAsked() {
    s.fake.on("POST", "/openai/v1/audio/transcriptions", r -> Stand.json("openai/transcription.json"));
    try (NodeHarness h =
        Stand.node(
                SpeechToText.class,
                s.provider("groq", null, "/openai/v1"),
                Map.of("keepRaw", true, "resultPath", "payload.heard"))
            .start()) {
      h.send(withAudio(h, "a.mp3", "audio/mpeg"));
      JsonNode t = h.next("out").payload().path("heard");
      assertThat(t.path("model").asString()).isEqualTo("whisper-large-v3-turbo");
      assertThat(t.path("raw").path("usage").path("total_tokens").asInt()).isEqualTo(59);
    }
  }

  @Test
  void aNamedAttachmentThatIsMissingIsSaidInWords() {
    try (NodeHarness h =
        Stand.node(SpeechToText.class, s.openAi(), Map.of("attachment", "{{payload.file}}")).start()) {
      h.send(h.message("{\"file\":\"call.wav\"}").withAttachment("other.wav", "audio/wav", new byte[] {1}));
      assertThat(h.nextError().error().what())
          .contains("no attachment named 'call.wav'")
          .contains("'other.wav'");
    }
  }

  @Test
  void severalOrNoAudioAttachmentsAreSaidInWords() {
    try (NodeHarness h = Stand.node(SpeechToText.class, s.openAi(), Map.of()).start()) {
      h.send(withAudio(h, "a.mp3", "audio/mpeg").withAttachment("b.wav", "audio/wav", new byte[] {1}));
      assertThat(h.nextError().error().what()).contains("several audio attachments ('a.mp3', 'b.wav')");
      h.send(h.message("{}").withAttachment("x.pdf", "application/pdf", new byte[] {1}));
      assertThat(h.nextError().error().what()).contains("no audio attachment (it has 'x.pdf')");
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("no attachment to transcribe");
    }
    assertThat(s.fake.seen()).isEmpty();
  }

  @Test
  void anAttachmentWithoutAnAudioTypeIsRecognisedByItsExtension() {
    s.fake.on("POST", "/v1/audio/transcriptions", r -> Stand.json("openai/transcription.json"));
    try (NodeHarness h = Stand.node(SpeechToText.class, s.openAi(), Map.of()).start()) {
      h.send(withAudio(h, "voice.m4a", "application/octet-stream"));
      h.next("out");
      assertThat(s.fake.seen().getFirst().text()).contains("Content-Type: audio/mp4");
    }
  }

  @Test
  void openAiOver25MbIsRefusedInWordsBeforeSending() {
    try (NodeHarness h = Stand.node(SpeechToText.class, s.openAi(), Map.of()).start()) {
      h.send(withAudio(h, "long.mp3", "audio/mpeg", new byte[25_000_001]));
      assertThat(h.nextError().error().what()).contains("25.0 MB").contains("up to 25 MB");
    }
    assertThat(s.fake.seen()).isEmpty();
  }

  @Test
  void aTranscriptionModelOpenAiHasShutDownIsSaidInPlainWords() {
    s.fake.on(
        "POST",
        "/v1/audio/transcriptions",
        r -> Answer.status(
                400,
                "{\"error\":{\"message\":\"The model `whisper-1` has been deprecated and is no longer"
                    + " available.\",\"type\":\"invalid_request_error\",\"code\":\"model_not_found\"}}")
            .header("Content-Type", "application/json"));
    try (NodeHarness h =
        Stand.node(SpeechToText.class, s.openAi(), Map.of("model", "whisper-1")).start()) {
      h.send(withAudio(h, "a.mp3", "audio/mpeg"));
      assertThat(h.nextError().error().what())
          .contains("OpenAI no longer offers the model 'whisper-1'")
          .contains("gpt-transcribe");
    }
  }

  @Test
  void geminiGetsTheInstructionAndTheAudioAsBase64Inline() {
    s.fake.on("POST", "/v1beta/interactions", r -> Stand.json("gemini/interaction-text.json"));
    byte[] audio = new byte[10_000];
    new Random(7).nextBytes(audio);
    try (NodeHarness h =
        Stand.node(SpeechToText.class, s.gemini(), Map.of("language", "en")).start()) {
      h.send(withAudio(h, "memo.m4a", "audio/mp4", audio));
      JsonNode t = h.next("out").payload().path("transcript");
      assertThat(t.path("text").asString()).isEqualTo("Hello, this is a test of the transcript.");
      assertThat(t.path("model").asString()).isEqualTo(GeminiAudio.DEFAULT_STT_MODEL);
      FakeService.Seen seen = s.fake.seen().getFirst();
      assertThat(seen.header("x-goog-api-key")).isEqualTo(Stand.KEY);
      assertThat(seen.header("Api-Revision")).isEqualTo(GeminiAudio.API_REVISION);
      JsonNode b = Stand.body(seen);
      JsonNode input = b.path("input");
      assertThat(input.get(0).path("text").asString()).contains("verbatim transcript").contains("'en'");
      assertThat(input.get(1).path("mime_type").asString()).isEqualTo("audio/m4a");
      assertThat(Base64.getDecoder().decode(input.get(1).path("data").asString())).isEqualTo(audio);
    }
  }

  @Test
  void anAnswerThatIsNotUnderstoodSaysTheCallWasCarriedOut() {
    s.fake.on("POST", "/v1beta/interactions", r -> Answer.status(200, "<html>oops</html>").header("Content-Type", "text/html"));
    try (NodeHarness h = Stand.node(SpeechToText.class, s.gemini(), Map.of()).start()) {
      h.send(withAudio(h, "a.wav", "audio/wav"));
      assertThat(h.nextError().error().what()).contains("was carried out").contains("check before sending it again");
    }
  }

  @Test
  void geminiRefusesAudioOverItsInlineLimitInWordsBeforeSending() {
    try (NodeHarness h = Stand.node(SpeechToText.class, s.gemini(), Map.of()).start()) {
      h.send(withAudio(h, "long.wav", "audio/wav", new byte[15_000_000]));
      assertThat(h.nextError().error().what())
          .contains("15.0 MB")
          .contains("up to 20 MB per request")
          .contains("ElevenLabs");
    }
    assertThat(s.fake.seen()).isEmpty();
  }

  @Test
  void elevenLabsScribeTranscribesWithItsModelAndSaysLanguageAndLength() {
    s.fake.on("POST", "/v1/speech-to-text", r -> Stand.json("elevenlabs/speech-to-text.json"));
    try (NodeHarness h = Stand.node(SpeechToText.class, s.elevenLabs(), Map.of()).start()) {
      h.send(withAudio(h, "hello.wav", "audio/wav"));
      JsonNode t = h.next("out").payload().path("transcript");
      assertThat(t.path("text").asString()).isEqualTo("Hello world!");
      assertThat(t.path("language").asString()).isEqualTo("eng");
      assertThat(t.path("durationSeconds").asDouble()).isEqualTo(1.3);
      assertThat(t.path("model").asString()).isEqualTo("scribe_v3");
      FakeService.Seen seen = s.fake.seen().getFirst();
      assertThat(seen.header("xi-api-key")).isEqualTo(Stand.KEY);
      assertThat(seen.text()).contains("name=\"model_id\"\r\n\r\nscribe_v3").contains("filename=\"hello.wav\"");
      // without the raw answer, no word timestamps are asked for: the answer is the text
      assertThat(seen.text()).contains("name=\"timestamps_granularity\"\r\n\r\nnone");
    }
  }

  @Test
  void elevenLabsAsksForWordTimestampsOnlyWhenTheRawAnswerIsKept() {
    s.fake.on("POST", "/v1/speech-to-text", r -> Stand.json("elevenlabs/speech-to-text.json"));
    try (NodeHarness h = Stand.node(SpeechToText.class, s.elevenLabs(), Map.of("keepRaw", true)).start()) {
      h.send(withAudio(h, "hello.wav", "audio/wav"));
      h.next("out");
      assertThat(s.fake.seen().getFirst().text()).contains("name=\"timestamps_granularity\"\r\n\r\nword");
    }
  }

  @Test
  void aRecordingWhoseTimestampedTranscriptCouldNotBeReadIsRefusedBeforeSending() {
    // 4 MB could be 2000 s of speech: each word's timestamps could take 2 MB, 20 MB to read,
    // more than the smallest server's 16 MiB
    try (NodeHarness h =
        Stand.node(SpeechToText.class, s.elevenLabs(), Map.of("keepRaw", true)).smallestServer().start()) {
      h.send(withAudio(h, "long.mp3", "audio/mpeg", new byte[4_000_000]));
      String w = h.nextError().error().what();
      assertThat(w).startsWith("Nothing was sent").contains("Turn off 'Keep the raw answer'");
      assertThat(s.fake.seen()).isEmpty();
    }
  }

  @Test
  void theAnswerHeldBeforeTheUploadCoversTheLargestTranscriptTheRecordingCanBring() {
    // the bound: at 16 kbit/s a 24 MB recording is 12 000 s; 40 bytes a second of text
    long bound = SpeechToText.answerBound(24_000_000, SpeechToText.TEXT_PER_SECOND);
    assertThat(bound).isEqualTo(12_000L * 40 + 16 * 1024);
    assertThat(SpeechToText.toRead(bound)).isLessThan(16L << 20); // fits the smallest server's share
    assertThat(SpeechToText.toRead(SpeechToText.answerBound(24_000_000, SpeechToText.WORDS_PER_SECOND)))
        .isGreaterThan(16L << 20); // timestamped: refused before sending there
  }

  @Test
  void aTranscriptionIsNeverSentAgainWhenTheConnectionDrops() {
    s.fake.on("POST", "/v1/speech-to-text", r -> Answer.dropped());
    try (NodeHarness h = Stand.node(SpeechToText.class, s.elevenLabs(), Map.of()).start()) {
      h.send(withAudio(h, "hello.wav", "audio/wav"));
      assertThat(h.nextError().error().what()).contains("may or may not have been carried out");
    }
    assertThat(s.fake.seen()).hasSize(1);
  }

  @Test
  void simulatedNothingIsSent() {
    try (NodeHarness h =
        Stand.node(SpeechToText.class, s.elevenLabs(), Map.of()).simulating(true).start()) {
      h.send(withAudio(h, "hello.wav", "audio/wav"));
      JsonNode t = h.next("out").payload().path("transcript");
      assertThat(t.path("simulated").asBoolean()).isTrue();
      assertThat(t.path("wouldCall").asString()).endsWith("/v1/speech-to-text");
    }
    assertThat(s.fake.seen()).isEmpty();
  }

  @Test
  void theFormListsTranscriptionModels() {
    s.fake.on("GET", "/v1/models", r -> Stand.json("openai/models.json"));
    try (NodeHarness h = Stand.node(SpeechToText.class, s.openAi(), Map.of()).start()) {
      assertThat(h.options("model")).extracting(Choice::value).containsExactly("gpt-transcribe", "whisper-1");
    }
    try (NodeHarness h = Stand.node(SpeechToText.class, s.elevenLabs(), Map.of()).start()) {
      assertThat(h.options("model")).extracting(Choice::value).containsExactly("scribe_v3", "scribe_v2");
    }
  }

  @Test
  void theBase64BodyStreamsTheSameBytesAsEncodingAtOnce() throws Exception {
    for (int n : new int[] {0, 1, 2, 3, 12_287, 12_288, 12_289, 100_000}) {
      byte[] raw = new byte[n];
      new Random(n).nextBytes(raw);
      Base64Body b = new Base64Body("{\"d\":\"", () -> new ByteArrayInputStream(raw), n, "\"}");
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      try (var in = b.open()) {
        in.transferTo(out);
      }
      String expected = "{\"d\":\"" + Base64.getEncoder().encodeToString(raw) + "\"}";
      assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo(expected);
      assertThat(b.length()).isEqualTo(expected.length());
    }
  }
}
