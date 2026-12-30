// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Attachment;
import com.modcron.node.Message;
import com.modcron.nodes.llm.provider.LlmProvider;
import com.modcron.testing.NodeHarness;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** OpenAI Realtime Speech against a stand-in of the Realtime API's WebSocket, with recorded events. */
class RealtimeSpeechTest {
  StandInSocket ws;

  /** The PCM the recorded deltas carry: samples 0 to 7, 16-bit little-endian. */
  static final byte[] PCM = {0, 0, 1, 0, 2, 0, 3, 0, 4, 0, 5, 0, 6, 0, 7, 0};

  static final List<String> SPEAK =
      Arrays.asList(Stand.recorded("openai-realtime/speak.jsonl").strip().split("\n"));

  @BeforeEach
  void up() throws Exception {
    ws = new StandInSocket();
  }

  @AfterEach
  void down() {
    ws.close();
  }

  LlmProvider openAi() {
    return new LlmProvider("openai", null, ws.base(), Stand.KEY, null, null, null, null, null);
  }

  NodeHarness.Builder node(Map<String, ?> config) {
    return Stand.node(RealtimeSpeech.class, openAi(), config);
  }

  /** Answers response.create with the recorded speech of "Hello there, general Kenobi." */
  void speaks() {
    ws.script =
        m -> m.contains("\"response.create\"")
            ? StandInSocket.Reply.of(SPEAK)
            : StandInSocket.Reply.none();
  }

  static JsonNode json(String s) {
    return JsonMapper.shared().readTree(s);
  }

  @Test
  void itSpeaksTheTextIntoAWavAttachmentAndTheTranscriptMatches() {
    speaks();
    try (NodeHarness h = node(Map.of()).start()) {
      h.send("{\"text\":\"Hello there, General Kenobi!\",\"id\":3}");
      Message out = h.next("out");
      Attachment a = out.attachments().get("speech.wav");
      byte[] wav = a.copyBytes();
      assertThat(a.contentType()).isEqualTo("audio/wav");
      assertThat(wav).hasSize(44 + PCM.length);
      assertThat(new String(wav, 0, 4)).isEqualTo("RIFF");
      ByteBuffer b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
      assertThat(b.getInt(24)).isEqualTo(24000);
      assertThat(b.getInt(40)).isEqualTo(PCM.length);
      assertThat(Arrays.copyOfRange(wav, 44, wav.length)).isEqualTo(PCM);
      JsonNode r = out.payload().path("speech");
      assertThat(r.path("transcript").asString()).isEqualTo("Hello there, general Kenobi.");
      assertThat(r.path("match").asDouble()).isEqualTo(1.0);
      assertThat(r.path("differences").asInt()).isZero();
      assertThat(r.path("model").asString()).isEqualTo("gpt-realtime-2.1-mini");
      assertThat(r.path("usage").path("total_tokens").asInt()).isEqualTo(95);
      assertThat(out.payload().path("id").asInt()).isEqualTo(3);
    }
    assertThat(ws.path).isEqualTo("/v1/realtime?model=gpt-realtime-2.1-mini");
    assertThat(ws.handshake.get("authorization")).isEqualTo("Bearer " + Stand.KEY);
    JsonNode update = json(ws.received.get(0));
    assertThat(update.path("type").asString()).isEqualTo("session.update");
    assertThat(update.path("session").path("audio").path("output").path("voice").asString()).isEqualTo("marin");
    assertThat(update.path("session").path("audio").path("output").path("format").path("type").asString())
        .isEqualTo("audio/pcm");
    JsonNode create = json(ws.received.get(1));
    assertThat(create.path("response").path("input").isEmpty()).isTrue();
    assertThat(create.path("response").path("instructions").asString())
        .startsWith("Say exactly the following text, word for word")
        .endsWith("\n\nHello there, General Kenobi!");
  }

  /**
   * Sent, a text with half a character failed with a vague cause, or past 16 KB left the session
   * silent until its time limit.
   */
  @Test
  void aTextWithHalfACharacterIsRefusedBeforeASessionIsOpened() {
    speaks();
    String half = "\\ud83d"; // as JSON: the first half of an emoji
    try (NodeHarness h = node(Map.of()).start()) {
      h.send("{\"text\":\"Hello " + half + "\"}");
      assertThat(h.nextError().error().what())
          .startsWith("Text has half a character at position 7 ")
          .contains("Nothing was sent");
      h.send("{\"text\":\"" + "x".repeat(20_000) + half + " more\"}");
      assertThat(h.nextError().error().what()).startsWith("Text has half a character at position 20001 ");
      h.send("{\"text\":\"\\ude00 Hello\"}");
      assertThat(h.nextError().error().what()).startsWith("Text has half a character at position 1 ");
    }
    try (NodeHarness h = node(Map.of("style", "{{payload.style}}")).start()) {
      h.send("{\"text\":\"Hello\",\"style\":\"slowly" + half + "\"}");
      assertThat(h.nextError().error().what()).startsWith("Style has half a character at position 7 ");
    }
    assertThat(ws.handshake).as("no session opened").isEmpty();
    try (NodeHarness h = node(Map.of()).start()) {
      h.send("{\"text\":\"Hello \\ud83d\\ude00\"}"); // the whole emoji
      h.next("out");
    }
  }

  @Test
  void rawPcmHasNoHeaderAndG711AsksForIt() {
    speaks();
    try (NodeHarness h = node(Map.of("format", "pcm", "voice", "cedar", "style", "slowly")).start()) {
      h.send("{\"text\":\"Hello there, general Kenobi.\"}");
      assertThat(h.next("out").attachments().get("speech.pcm").copyBytes()).isEqualTo(PCM);
    }
    assertThat(json(ws.received.get(1)).path("response").path("instructions").asString())
        .contains("Speak it this way: slowly.");
    ws.received.clear();
    try (NodeHarness h = node(Map.of("format", "pcmu")).start()) {
      h.send("{\"text\":\"Hello there, general Kenobi.\"}");
      assertThat(h.next("out").attachments().get("speech.pcmu").contentType()).isEqualTo("audio/basic");
    }
    JsonNode format = json(ws.received.get(0)).path("session").path("audio").path("output").path("format");
    assertThat(format.path("type").asString()).isEqualTo("audio/pcmu");
    assertThat(format.path("rate").asInt()).isEqualTo(8000);
  }

  @Test
  void speechThatMatchesTooLittleIsRefusedInWordsWithTheDifferences() {
    speaks();
    try (NodeHarness h = node(Map.of("minimumMatch", 0.9)).start()) {
      h.send("{\"text\":\"Hello there, general Grievous.\"}");
      String what = h.nextError().error().what();
      assertThat(what)
          .contains("matches the text only 0.75 (below 0.9)")
          .contains("'grievous' said as 'kenobi'")
          .contains("It said: \"Hello there, general Kenobi.\"")
          .contains("may have been charged");
    }
  }

  @Test
  void withoutRefuseBelowMatchTheMatchIsInTheResult() {
    speaks();
    try (NodeHarness h = node(Map.of()).start()) {
      h.send("{\"text\":\"Hello there, general Grievous.\"}");
      JsonNode r = h.next("out").payload().path("speech");
      assertThat(r.path("match").asDouble()).isEqualTo(0.75);
      assertThat(r.path("examples").get(0).asString()).isEqualTo("'grievous' said as 'kenobi'");
    }
  }

  @Test
  void anErrorEventIsSaidInOpenAisWords() {
    ws.script = m -> StandInSocket.Reply.of(List.of(Stand.recorded("openai-realtime/error.json").strip()));
    try (NodeHarness h = node(Map.of()).start()) {
      h.send("{\"text\":\"hi\"}");
      assertThat(h.nextError().error().what())
          .startsWith("OpenAI Realtime refused: Invalid value: 'nova'")
          .contains("(invalid_value)")
          .doesNotContain("carried out");
    }
  }

  @Test
  void aSessionLostAfterTheRequestIsNeverOpenedAgain() {
    ws.script =
        m -> m.contains("\"response.create\"")
            ? new StandInSocket.Reply(SPEAK.subList(0, 3), true, false)
            : StandInSocket.Reply.none();
    try (NodeHarness h = node(Map.of()).start()) {
      h.send("{\"text\":\"Hello there, general Kenobi.\"}");
      assertThat(h.nextError().error().what()).contains("may or may not have been carried out");
    }
    assertThat(ws.received.stream().filter(m -> m.contains("response.create"))).hasSize(1);
  }

  @Test
  void anOpenAiThatGoesSilentIsGivenUpInWords() {
    ws.script =
        m -> m.contains("\"response.create\"")
            ? new StandInSocket.Reply(SPEAK.subList(0, 2), false, true)
            : StandInSocket.Reply.none();
    try (NodeHarness h = node(Map.of("timeoutSeconds", 1)).start()) {
      h.send("{\"text\":\"hi\"}");
      assertThat(h.nextError().error().what())
          .contains("sent nothing for 1 seconds")
          .contains("may or may not have been carried out");
    }
  }

  @Test
  void aResponseThatTricklesOnPastTheLongestSpeechIsGivenUpInWords() {
    String delta = "{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"a\"}";
    List<String> slow = java.util.Collections.nCopies(40, delta);
    ws.script =
        m -> m.contains("\"response.create\"") ? StandInSocket.Reply.of(slow) : StandInSocket.Reply.none();
    ws.pace = Duration.ofMillis(100);
    try (NodeHarness h = node(Map.of("longestSeconds", 1, "timeoutSeconds", 1)).start()) {
      h.send("{\"text\":\"hi\"}");
      assertThat(h.nextError().error().what())
          .contains("did not finish the speech within 2 seconds")
          .contains("was carried out");
    }
  }

  @Test
  void aRefusedSignInIsSaidInWordsWithoutTheKey() {
    ws.refuseWith = 401;
    ws.refuseBody = "{\"error\":{\"message\":\"Incorrect API key provided: " + Stand.KEY + "\"}}";
    try (NodeHarness h = node(Map.of()).start()) {
      h.send("{\"text\":\"hi\"}");
      String what = h.nextError().error().what();
      assertThat(what).contains("refused the sign-in (401)").doesNotContain(Stand.KEY);
    }
  }

  @Test
  void speechLongerThanTheLongestIsRefusedInWords() {
    StringBuilder big = new StringBuilder("{\"type\":\"response.output_audio.delta\",\"delta\":\"");
    big.append("A".repeat(64_000)).append("\"}"); // 48,000 bytes: one second of pcm
    ws.script =
        m -> m.contains("\"response.create\"")
            ? StandInSocket.Reply.of(List.of(big.toString(), big.toString()))
            : StandInSocket.Reply.none();
    try (NodeHarness h = node(Map.of("longestSeconds", 1)).start()) {
      h.send("{\"text\":\"hi\"}");
      assertThat(h.nextError().error().what()).contains("longer than 1 seconds").contains("was carried out");
    }
  }

  @Test
  void simulatedNothingIsSent() {
    try (NodeHarness h = node(Map.of()).simulating(true).start()) {
      h.send("{\"text\":\"hi\"}");
      JsonNode r = h.next("out").payload().path("speech");
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("wouldCall").asString()).startsWith("ws://127.0.0.1:").endsWith("/v1/realtime?model=gpt-realtime-2.1-mini");
    }
    assertThat(ws.received).isEmpty();
    assertThat(ws.path).isNull();
  }

  @Test
  void aProviderThatIsNotOpenAiIsRefusedInWords() {
    LlmProvider gemini = new LlmProvider("gemini", null, ws.base(), Stand.KEY, null, null, null, null, null);
    try (NodeHarness h = Stand.node(RealtimeSpeech.class, gemini, Map.of()).start()) {
      h.send("{\"text\":\"hi\"}");
      assertThat(h.nextError().error().what()).contains("takes an OpenAI provider service");
    }
  }

  @Test
  void theMatchLeavesOutCasePunctuationAndAccents() {
    assertThat(Match.compare("Café, déjà vu!", "cafe deja vu").match()).isEqualTo(1.0);
    Match.Result r = Match.compare("one two three four", "one three four five");
    assertThat(r.differences()).isEqualTo(2);
    assertThat(r.examples()).containsExactly("'two' left out", "'five' added");
    assertThat(Match.compare("", "").match()).isEqualTo(1.0);
    assertThat(Match.compare("a b", "").match()).isEqualTo(0.0);
    String many = "word ".repeat(600);
    assertThat(Match.compare(many, many + "extra").differences()).isEqualTo(1); // counted, two rows
  }
}
