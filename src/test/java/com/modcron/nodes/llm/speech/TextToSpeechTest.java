// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Attachment;
import com.modcron.node.Choice;
import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Text to Speech against stand-ins of OpenAI, a compatible server, Mistral, Gemini and ElevenLabs. */
class TextToSpeechTest {
  Stand s;

  @BeforeEach
  void up() throws Exception {
    s = new Stand();
  }

  @AfterEach
  void down() {
    s.close();
  }

  static String text(Attachment a) {
    return new String(a.copyBytes(), StandardCharsets.UTF_8);
  }

  @Test
  void openAiSpeaksTheTextIntoAnAttachmentAndKeepsThePayload() {
    s.fake.on("POST", "/v1/audio/speech", r -> Stand.audio("ID3-mp3-bytes", "audio/mpeg"));
    try (NodeHarness h =
        Stand.node(
                TextToSpeech.class,
                s.openAi(),
                Map.of("model", "gpt-4o-mini-tts", "voice", "coral", "style", "calm"))
            .start()) {
      h.send("{\"text\":\"Hello there\",\"id\":7}");
      Message out = h.next("out");
      assertThat(text(out.attachments().get("speech.mp3"))).isEqualTo("ID3-mp3-bytes");
      assertThat(out.attachments().get("speech.mp3").contentType()).isEqualTo("audio/mpeg");
      assertThat(out.payload().path("id").asInt()).isEqualTo(7);
      JsonNode r = out.payload().path("speech");
      assertThat(r.path("model").asString()).isEqualTo("gpt-4o-mini-tts");
      assertThat(r.path("voice").asString()).isEqualTo("coral");
      assertThat(r.path("bytes").asLong()).isEqualTo(13);
      FakeService.Seen seen = s.fake.seen().getFirst();
      assertThat(seen.header("Authorization")).isEqualTo("Bearer " + Stand.KEY);
      JsonNode b = Stand.body(seen);
      assertThat(b.path("input").asString()).isEqualTo("Hello there");
      assertThat(b.path("voice").asString()).isEqualTo("coral");
      assertThat(b.path("response_format").asString()).isEqualTo("mp3");
      assertThat(b.path("instructions").asString()).isEqualTo("calm");
    }
  }

  @Test
  void anAnswerWithoutAnAudioTypeGetsTheFormatsType() {
    s.fake.on(
        "POST",
        "/v1/audio/speech",
        r -> Stand.audio("RIFF", "application/octet-stream"));
    try (NodeHarness h =
        Stand.node(
                TextToSpeech.class,
                s.compatible(),
                Map.of("model", "kokoro", "voice", "af_sky", "format", "wav", "fileName", "{{payload.id}}.wav"))
            .start()) {
      h.send("{\"text\":\"hi\",\"id\":\"greeting\"}");
      Attachment a = h.next("out").attachments().get("greeting.wav");
      assertThat(a.contentType()).isEqualTo("audio/wav");
      assertThat(text(a)).isEqualTo("RIFF");
    }
  }

  @Test
  void mistralNamesTheVoiceVoiceIdAndAnswersBase64() {
    s.fake.on("POST", "/v1/audio/speech", r -> Stand.json("mistral/speech.json"));
    try (NodeHarness h =
        Stand.node(
                TextToSpeech.class,
                s.mistral(),
                Map.of("model", "voxtral-tts", "voice", "v-123"))
            .start()) {
      h.send("{\"text\":\"bonjour\"}");
      Attachment a = h.next("out").attachments().get("speech.mp3");
      assertThat(a.copyBytes()).startsWith('I', 'D', '3');
      JsonNode b = Stand.body(s.fake.seen().getFirst());
      assertThat(b.path("voice_id").asString()).isEqualTo("v-123");
      assertThat(b.has("voice")).isFalse();
    }
  }

  @Test
  void anAnswerWithoutAudioSaysTheCallWasCarriedOut() {
    s.fake.on("POST", "/v1/audio/speech", r -> Answer.json("{\"something\":\"else\"}"));
    try (NodeHarness h =
        Stand.node(TextToSpeech.class, s.mistral(), Map.of("model", "voxtral-tts", "voice", "v")).start()) {
      h.send("{\"text\":\"bonjour\"}");
      assertThat(h.nextError().error().what())
          .contains("holds no audio")
          .contains("was carried out, so it may have been charged: check before sending it again");
    }
  }

  @Test
  void openAiOver4096CharactersIsRefusedInWordsAndNothingIsSent() {
    try (NodeHarness h =
        Stand.node(TextToSpeech.class, s.openAi(), Map.of("model", "gpt-4o-mini-tts")).start()) {
      h.send("{\"text\":\"" + "a".repeat(4097) + "\"}");
      Message err = h.nextError();
      assertThat(err.error().what()).contains("4097 characters").contains("at most 4096");
      assertThat(s.fake.seen()).isEmpty();
    }
  }

  @Test
  void aModelOpenAiHasShutDownIsSaidInPlainWordsWithWhereToGo() {
    s.fake.on(
        "POST",
        "/v1/audio/speech",
        r -> Answer.status(404, Stand.recorded("openai/model-shut-down.json"))
            .header("Content-Type", "application/json"));
    try (NodeHarness h =
        Stand.node(TextToSpeech.class, s.openAi(), Map.of("model", "tts-1")).start()) {
      h.send("{\"text\":\"hello\"}");
      String what = h.nextError().error().what();
      assertThat(what)
          .contains("OpenAI no longer offers the model 'tts-1'")
          .contains("6 January 2027")
          .contains("ElevenLabs")
          .contains("Gemini")
          .doesNotContain(Stand.KEY);
      assertThat(s.fake.seen()).hasSize(1); // never sent again
    }
  }

  @Test
  void aCompatibleServersRefusalIsItsOwnNotOpenAisShutDown() {
    s.fake.on(
        "POST",
        "/v1/audio/speech",
        r -> Answer.status(404, "{\"error\":{\"message\":\"model tts-1 not found\"}}")
            .header("Content-Type", "application/json"));
    try (NodeHarness h =
        Stand.node(TextToSpeech.class, s.compatible(), Map.of("model", "tts-1", "voice", "x")).start()) {
      h.send("{\"text\":\"hello\"}");
      String what = h.nextError().error().what();
      assertThat(what).contains("model tts-1 not found").doesNotContain("6 January");
    }
  }

  @Test
  void aSpeakCallIsNeverSentAgainWhenTheConnectionDrops() {
    s.fake.on("POST", "/v1/audio/speech", r -> Answer.dropped());
    try (NodeHarness h =
        Stand.node(TextToSpeech.class, s.openAi(), Map.of("model", "gpt-4o-mini-tts")).start()) {
      h.send("{\"text\":\"hello\"}");
      assertThat(h.nextError().error().what()).contains("may or may not have been carried out");
      assertThat(s.fake.seen()).hasSize(1);
    }
  }

  @Test
  void simulatedNothingIsSentAndTheResultSaysWhatWouldBeAsked() {
    try (NodeHarness h =
        Stand.node(TextToSpeech.class, s.openAi(), Map.of("model", "gpt-4o-mini-tts"))
            .simulating(true)
            .start()) {
      h.send("{\"text\":\"hello\"}");
      Message out = h.next("out");
      JsonNode r = out.payload().path("speech");
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("wouldCall").asString()).endsWith("/v1/audio/speech");
      assertThat(out.attachments()).isEmpty();
      assertThat(s.fake.seen()).isEmpty();
    }
  }

  @Test
  void geminiSpeaksThroughTheInteractionsApiWithStyleAndVoice() {
    s.fake.on("POST", "/v1beta/interactions", r -> Stand.json("gemini/interaction-audio.json"));
    try (NodeHarness h =
        Stand.node(
                TextToSpeech.class,
                s.gemini(),
                Map.of("format", "wav", "voice", "Puck", "style", "cheerful"))
            .start()) {
      h.send("{\"text\":\"Have a wonderful day!\"}");
      Message out = h.next("out");
      Attachment a = out.attachments().get("speech.wav");
      assertThat(a.copyBytes()).startsWith('R', 'I', 'F', 'F');
      assertThat(a.contentType()).isEqualTo("audio/wav");
      FakeService.Seen seen = s.fake.seen().getFirst();
      assertThat(seen.header("x-goog-api-key")).isEqualTo(Stand.KEY);
      assertThat(seen.header("Api-Revision")).isEqualTo(GeminiAudio.API_REVISION);
      JsonNode b = Stand.body(seen);
      assertThat(b.path("model").asString()).isEqualTo(GeminiAudio.DEFAULT_TTS_MODEL);
      JsonNode text = b.path("input").get(0).path("content").get(0);
      assertThat(text.path("text").asString()).isEqualTo("Have a wonderful day!");
      assertThat(text.path("annotations").get(0).path("style").asString()).isEqualTo("cheerful");
      assertThat(b.path("generation_config").path("speech_config").get(0).path("voice").asString())
          .isEqualTo("Puck");
      assertThat(b.path("response_format").path("mime_type").asString()).isEqualTo("audio/wav");
    }
  }

  @Test
  void geminiRefusesMp3InWordsBeforeSending() {
    try (NodeHarness h = Stand.node(TextToSpeech.class, s.gemini(), Map.of()).start()) {
      h.send("{\"text\":\"hi\"}");
      assertThat(h.nextError().error().what()).contains("Gemini makes wav or pcm audio, not mp3");
      assertThat(s.fake.seen()).isEmpty();
    }
  }

  @Test
  void elevenLabsSpeaksWithTheVoiceInThePathAndTheFormatInTheQuery() {
    s.fake.on(
        "POST",
        "/v1/text-to-speech/21m00Tcm4TlvDq8ikWAM",
        r -> Stand.audio("ID3-eleven", "audio/mpeg"));
    try (NodeHarness h =
        Stand.node(
                TextToSpeech.class,
                s.elevenLabs(),
                Map.of("voice", "21m00Tcm4TlvDq8ikWAM", "model", "eleven_v4", "language", "de", "speed", 1.1))
            .start()) {
      h.send("{\"text\":\"Guten Tag\"}");
      assertThat(text(h.next("out").attachments().get("speech.mp3"))).isEqualTo("ID3-eleven");
      FakeService.Seen seen = s.fake.seen().getFirst();
      assertThat(seen.header("xi-api-key")).isEqualTo(Stand.KEY);
      assertThat(seen.header("Authorization")).isNull();
      assertThat(seen.q("output_format")).isEqualTo("mp3_44100_128");
      JsonNode b = Stand.body(seen);
      assertThat(b.path("text").asString()).isEqualTo("Guten Tag");
      assertThat(b.path("model_id").asString()).isEqualTo("eleven_v4");
      assertThat(b.path("language_code").asString()).isEqualTo("de");
      assertThat(b.path("voice_settings").path("speed").asDouble()).isEqualTo(1.1);
    }
  }

  @Test
  void elevenLabsRefusalIsInItsOwnWords() {
    s.fake.on(
        "POST",
        "/v1/text-to-speech/nope",
        r -> Answer.status(422, Stand.recorded("elevenlabs/error-422.json"))
            .header("Content-Type", "application/json"));
    try (NodeHarness h =
        Stand.node(TextToSpeech.class, s.elevenLabs(), Map.of("voice", "nope")).start()) {
      h.send("{\"text\":\"hi\"}");
      assertThat(h.nextError().error().what()).contains("A voice with the voice_id nope was not found");
    }
  }

  @Test
  void elevenLabsNeedsAVoiceAndAPlainVoiceId() {
    try (NodeHarness h = Stand.node(TextToSpeech.class, s.elevenLabs(), Map.of()).start()) {
      h.send("{\"text\":\"hi\"}");
      assertThat(h.nextError().error().what()).contains("ElevenLabs needs one");
    }
    try (NodeHarness h =
        Stand.node(TextToSpeech.class, s.elevenLabs(), Map.of("voice", "../v1/user")).start()) {
      h.send("{\"text\":\"hi\"}");
      assertThat(h.nextError().error().what()).contains("is not an ElevenLabs voice id");
    }
    assertThat(s.fake.seen()).isEmpty();
  }

  @Test
  void anthropicIsRefusedInWords() {
    try (NodeHarness h =
        Stand.node(TextToSpeech.class, s.anthropic(), Map.of("model", "x")).start()) {
      h.send("{\"text\":\"hi\"}");
      assertThat(h.nextError().error().what())
          .contains("Text to Speech does not work with")
          .contains("Anthropic");
    }
  }

  @Test
  void emptyTextIsRefusedInWords() {
    try (NodeHarness h =
        Stand.node(TextToSpeech.class, s.openAi(), Map.of("model", "m")).start()) {
      h.send("{\"other\":1}");
      assertThat(h.nextError().error().what()).contains("no text to speak");
    }
  }

  @Test
  void theFormListsElevenLabsVoicesAcrossPagesAndOnlyItsSpeechModels() {
    s.fake.on(
        "GET",
        "/v2/voices",
        r -> Stand.json(r.q("next_page_token") == null ? "elevenlabs/voices-page1.json" : "elevenlabs/voices-page2.json"));
    s.fake.on("GET", "/v1/models", r -> Stand.json("elevenlabs/models.json"));
    try (NodeHarness h = Stand.node(TextToSpeech.class, s.elevenLabs(), Map.of()).start()) {
      List<Choice> voices = h.options("voice");
      assertThat(voices).extracting(Choice::value)
          .containsExactly("21m00Tcm4TlvDq8ikWAM", "AZnzlk1XvdvUeBnXmlld", "EXAVITQu4vr4xnSDxMaL");
      assertThat(voices.getFirst().label()).isEqualTo("Rachel");
      assertThat(h.options("model")).extracting(Choice::value)
          .containsExactly("eleven_v4", "eleven_flash_v2_5");
    }
    assertThat(s.fake.seen("GET", "/v2/voices").get(0).q("page_size")).isEqualTo("100");
    assertThat(s.fake.seen("GET", "/v2/voices").get(1).q("next_page_token")).isEqualTo("tok-2");
  }

  @Test
  void theFormListsGeminiVoicesAndOpenAiVoices() {
    s.fake.on(
        "GET",
        "/v1beta/voices",
        r -> Stand.json(r.q("page_token") == null ? "gemini/voices-page1.json" : "gemini/voices-page2.json"));
    try (NodeHarness h = Stand.node(TextToSpeech.class, s.gemini(), Map.of()).start()) {
      assertThat(h.options("voice")).extracting(Choice::value).containsExactly("Kore", "Puck", "voice_7f3a");
    }
    try (NodeHarness h = Stand.node(TextToSpeech.class, s.openAi(), Map.of()).start()) {
      assertThat(h.options("voice")).extracting(Choice::value).contains("alloy", "marin", "cedar");
    }
  }

  @Test
  void decodingBase64FromTheAnswerKeepsTheBytes() throws Exception {
    byte[] raw = {0, 1, 2, (byte) 255};
    assertThat(OpenAiAudio.decode(Base64.getEncoder().encodeToString(raw))).isEqualTo(raw);
  }
}
