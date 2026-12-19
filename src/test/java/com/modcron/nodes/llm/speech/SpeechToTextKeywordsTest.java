// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService;
import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The words to get right of Speech to Text (config field {@code keywords}), sent as each provider takes them, against stand-ins. */
class SpeechToTextKeywordsTest {
  Stand s;

  @BeforeEach
  void up() throws Exception {
    s = new Stand();
  }

  @AfterEach
  void down() {
    s.close();
  }

  /** A new stand-in that has seen nothing; providers made from the old one are not used again. */
  void fresh() throws Exception {
    s.close();
    s = new Stand();
  }

  static Message audio(NodeHarness h) {
    return SpeechToTextTest.withAudio(h, "memo.ogg", "audio/ogg");
  }

  /** The values of every form field of this name, in order. */
  static List<String> fields(String body, String name) {
    Matcher m =
        Pattern.compile("name=\"" + Pattern.quote(name) + "\"\r\n\r\n(.*?)\r\n--", Pattern.DOTALL).matcher(body);
    java.util.ArrayList<String> all = new java.util.ArrayList<>();
    while (m.find()) {
      all.add(m.group(1));
    }
    return all;
  }

  /** The request as sent, its boundary made the same each time. */
  static String sameBoundary(FakeService.Seen seen) {
    String type = seen.header("Content-Type");
    String body = seen.text();
    int at = type.indexOf("boundary=");
    return at < 0 ? body : body.replace(type.substring(at + "boundary=".length()), "BOUNDARY");
  }

  /** Sends one recording through {@code type} with this config and returns what the stand-in saw. */
  FakeService.Seen sent(com.modcron.nodes.llm.provider.LlmProvider p, String path, String answer, Map<String, ?> config) {
    s.fake.on("POST", path, r -> Stand.json(answer));
    try (NodeHarness h = Stand.node(SpeechToText.class, p, config).start()) {
      h.send(audio(h));
      h.next("out");
    }
    return s.fake.seen().getLast();
  }

  String refused(com.modcron.nodes.llm.provider.LlmProvider p, Map<String, ?> config) {
    try (NodeHarness h = Stand.node(SpeechToText.class, p, config).start()) {
      h.send(audio(h));
      String what = h.nextError().error().what();
      assertThat(s.fake.seen()).as("nothing is sent when it is refused").isEmpty();
      return what;
    }
  }

  // ElevenLabs

  @Test
  void elevenLabsGetsEachKeywordAsAKeytermOnItsOwn() {
    FakeService.Seen seen =
        sent(
            s.elevenLabs(),
            "/v1/speech-to-text",
            "elevenlabs/speech-to-text.json",
            Map.of("keywords", "Modcron\n  Quillara Pro \n\nModcron\r\nAC-42\n"));
    assertThat(fields(seen.text(), "keyterms")).containsExactly("Modcron", "Quillara Pro", "AC-42");
  }

  @Test
  void keywordsMayUseAPathOfTheMessage() {
    s.fake.on("POST", "/v1/speech-to-text", r -> Stand.json("elevenlabs/speech-to-text.json"));
    try (NodeHarness h =
        Stand.node(SpeechToText.class, s.elevenLabs(), Map.of("keywords", "{{payload.name}}\nFixed")).start()) {
      h.send(h.message("{\"name\":\"Alder Creek\"}").withAttachment("a.ogg", "audio/ogg", new byte[] {1, 2}));
      h.next("out");
    }
    assertThat(fields(s.fake.seen().getFirst().text(), "keyterms")).containsExactly("Alder Creek", "Fixed");
  }

  @Test
  void elevenLabsTakesAThousandKeywordsOfFiftyCharactersAndFiveWords() throws Exception {
    String longest = "a".repeat(Keywords.ELEVENLABS_LONGEST);
    String most = IntStream.range(0, Keywords.ELEVENLABS_MOST - 1).mapToObj(i -> "k" + i).collect(Collectors.joining("\n"));
    FakeService.Seen seen =
        sent(
            s.elevenLabs(),
            "/v1/speech-to-text",
            "elevenlabs/speech-to-text.json",
            Map.of("keywords", most + "\n" + longest));
    assertThat(fields(seen.text(), "keyterms")).hasSize(Keywords.ELEVENLABS_MOST);
    fresh();
    seen = sent(s.elevenLabs(), "/v1/speech-to-text", "elevenlabs/speech-to-text.json", Map.of("keywords", "one two three four five"));
    assertThat(fields(seen.text(), "keyterms")).containsExactly("one two three four five");
  }

  @Test
  void elevenLabsRefusesTooManyKeywordsInWords() {
    String many = IntStream.range(0, Keywords.ELEVENLABS_MOST + 1).mapToObj(i -> "k" + i).collect(Collectors.joining("\n"));
    assertThat(refused(s.elevenLabs(), Map.of("keywords", many)))
        .contains("1001 words to get right")
        .contains("at most 1000")
        .contains("Remove 1");
  }

  @Test
  void elevenLabsRefusesALongKeywordNamingItAndTheLimit() {
    String term = "x".repeat(51);
    assertThat(refused(s.elevenLabs(), Map.of("keywords", "fine\n" + term)))
        .contains("'" + term + "'")
        .contains("51 characters")
        .contains("at most 50 in one word or phrase");
  }

  @Test
  void elevenLabsCountsCharactersNotBytes() {
    // 50 characters of 3 bytes each are allowed
    FakeService.Seen seen =
        sent(
            s.elevenLabs(),
            "/v1/speech-to-text",
            "elevenlabs/speech-to-text.json",
            Map.of("keywords", "\u4e2d".repeat(Keywords.ELEVENLABS_LONGEST)));
    assertThat(fields(seen.text(), "keyterms")).hasSize(1);
  }

  @Test
  void elevenLabsRefusesAKeywordOfSixWordsNamingItAndTheLimit() {
    assertThat(refused(s.elevenLabs(), Map.of("keywords", "one two three four five six")))
        .contains("'one two three four five six'")
        .contains("6 words")
        .contains("at most 5 in one phrase");
  }

  @Test
  void elevenLabsRefusesTheCharactersItDoesNotTakeNamingTheKeyword() {
    for (char c : Keywords.ELEVENLABS_REFUSES.toCharArray()) {
      String term = "bad" + c + "term";
      assertThat(refused(s.elevenLabs(), Map.of("keywords", term)))
          .contains("'" + term + "'")
          .contains("holds '" + c + "'")
          .contains("not allowed: < > { } [ ] \\");
    }
  }

  @Test
  void aRefusalIsMadeWhenSimulatingToo() {
    try (NodeHarness h =
        Stand.node(SpeechToText.class, s.elevenLabs(), Map.of("keywords", "a{b")).simulating(true).start()) {
      h.send(audio(h));
      assertThat(h.nextError().error().what()).contains("'a{b'");
    }
    assertThat(s.fake.seen()).isEmpty();
  }

  // Mistral

  @Test
  void mistralGetsEachKeywordAsAContextBiasEntryAndTheSamePrompt() {
    FakeService.Seen seen =
        sent(
            s.mistral(),
            "/v1/audio/transcriptions",
            "openai/transcription.json",
            Map.of("keywords", "Northwind\nAlder Creek Design", "prompt", "A support call."));
    String body = seen.text();
    assertThat(fields(body, "context_bias")).containsExactly("Northwind", "Alder Creek Design");
    assertThat(fields(body, "prompt")).containsExactly("A support call.");
    assertThat(body).doesNotContain("keywords[]").doesNotContain("Spellings");
  }

  @Test
  void mistralTakesLongListsAndOddCharactersAsItStatesNoLimitOfCount() {
    String many = IntStream.range(0, 1500).mapToObj(i -> "term, " + i + " <x>").collect(Collectors.joining("\n"));
    FakeService.Seen seen =
        sent(s.mistral(), "/v1/audio/transcriptions", "openai/transcription.json", Map.of("keywords", many));
    assertThat(fields(seen.text(), "context_bias")).hasSize(1500).contains("term, 7 <x>");
  }

  @Test
  void mistralsRefusalOfTheWordsIsPassedOnNamingTheField() {
    s.fake.on(
        "POST",
        "/v1/audio/transcriptions",
        r -> FakeService.Answer.status(
                400, "{\"type\":\"invalid_request_prompt_too_long\",\"message\":\"Prompt has 40000 tokens, at most 32768\"}")
            .header("Content-Type", "application/json"));
    try (NodeHarness h = Stand.node(SpeechToText.class, s.mistral(), Map.of("keywords", "a\nb")).start()) {
      h.send(audio(h));
      assertThat(h.nextError().error().what())
          .contains("words to get right")
          .contains("context_bias")
          .contains("2 entries")
          .contains("at most 32768");
    }
    assertThat(s.fake.seen()).hasSize(1);
  }

  // OpenAI

  @Test
  void openAiGptTranscribeGetsTheKeywordsAsItsListAndTheSamePrompt() {
    FakeService.Seen seen =
        sent(
            s.openAi(),
            "/v1/audio/transcriptions",
            "openai/transcription.json",
            Map.of("keywords", "premium plan\nAC-42", "prompt", "A support call."));
    String body = seen.text();
    assertThat(body).contains("name=\"model\"\r\n\r\ngpt-transcribe");
    assertThat(fields(body, "keywords[]")).containsExactly("premium plan", "AC-42");
    assertThat(fields(body, "prompt")).containsExactly("A support call.");
    assertThat(body).doesNotContain("Spellings").doesNotContain("context_bias");
  }

  @Test
  void openAiRefusesAKeywordWithTheCharactersItRefusesTheRequestFor() {
    assertThat(refused(s.openAi(), Map.of("keywords", "fine\na<b")))
        .contains("'a<b'")
        .contains("holds '<'")
        .contains("OpenAI does not take");
  }

  @Test
  void openAiModelsWithoutAListGetTheKeywordsInThePromptAfterItsOwnText() {
    FakeService.Seen seen =
        sent(
            s.openAi(),
            "/v1/audio/transcriptions",
            "openai/transcription.json",
            Map.of("model", "whisper-1", "keywords", "Modcron\nQuillara", "prompt", "A support call."));
    String body = seen.text();
    assertThat(fields(body, "prompt")).containsExactly("A support call. Spellings: Modcron, Quillara.");
    assertThat(body).doesNotContain("keywords[]");
  }

  @Test
  void keywordsAloneMakeThePromptWhenThereIsNone() {
    FakeService.Seen seen =
        sent(
            s.openAi(),
            "/v1/audio/transcriptions",
            "openai/transcription.json",
            Map.of("model", "gpt-4o-transcribe", "keywords", "Modcron"));
    assertThat(fields(seen.text(), "prompt")).containsExactly("Spellings: Modcron.");
  }

  @Test
  void openAiWhisperRefusesAPromptOverItsTokensNamingTheLimit() {
    String many = IntStream.range(0, 200).mapToObj(i -> "name" + i).collect(Collectors.joining("\n"));
    assertThat(refused(s.openAi(), Map.of("model", "whisper-1", "keywords", many)))
        .contains("OpenAI takes a prompt of at most 224 tokens")
        .contains("the words to get right go into it");
  }

  // Groq and compatible servers

  @Test
  void groqGetsTheKeywordsInThePrompt() {
    FakeService.Seen seen =
        sent(
            s.provider("groq", null, "/openai/v1"),
            "/openai/v1/audio/transcriptions",
            "openai/transcription.json",
            Map.of("keywords", "Modcron\nAC-42", "prompt", "Names."));
    assertThat(fields(seen.text(), "prompt")).containsExactly("Names. Spellings: Modcron, AC-42.");
    assertThat(seen.text()).doesNotContain("keywords[]").doesNotContain("context_bias");
  }

  @Test
  void aCompatibleServerGetsThemInThePromptAndRefusesWhatItsPromptCannotTake() throws Exception {
    FakeService.Seen seen =
        sent(
            s.compatible(),
            "/v1/audio/transcriptions",
            "openai/transcription.json",
            Map.of("model", "whisper", "keywords", "Modcron"));
    assertThat(fields(seen.text(), "prompt")).containsExactly("Spellings: Modcron.");
    fresh();
    String many = IntStream.range(0, 200).mapToObj(i -> "name" + i).collect(Collectors.joining("\n"));
    assertThat(refused(s.compatible(), Map.of("model", "whisper", "keywords", many)))
        .contains("at most 224 tokens")
        .contains("Shorten the words to get right or the prompt");
  }

  // Gemini

  @Test
  void geminiGetsTheKeywordsInTheInstruction() {
    FakeService.Seen seen =
        sent(
            s.gemini(),
            "/v1beta/interactions",
            "gemini/interaction-text.json",
            Map.of("keywords", "Modcron\nAlder Creek", "language", "en"));
    String instruction = Stand.body(seen).path("input").get(0).path("text").asString();
    assertThat(instruction)
        .startsWith(GeminiAudio.TRANSCRIBE)
        .contains("These words may occur: Modcron, Alder Creek.")
        .contains("'en'");
  }

  @Test
  void geminiPutsTheKeywordsAfterTheInstructionTheUserWrote() {
    FakeService.Seen seen =
        sent(
            s.gemini(),
            "/v1beta/interactions",
            "gemini/interaction-text.json",
            Map.of("keywords", "Modcron", "prompt", "Transcribe, with speakers."));
    assertThat(Stand.body(seen).path("input").get(0).path("text").asString())
        .isEqualTo("Transcribe, with speakers. These words may occur: Modcron.");
  }

  // A field left empty, and flows saved before the field existed

  /** The same request goes out when the field is missing (an old flow), empty or only blanks. */
  private void sameRequestWithoutKeywords(
      java.util.function.Supplier<com.modcron.nodes.llm.provider.LlmProvider> p,
      String path,
      String answer,
      Map<String, Object> base)
      throws Exception {
    String[] seen = new String[3];
    String[] fieldValues = {null, "", "  \n \r\n\t"};
    for (int i = 0; i < fieldValues.length; i++) {
      fresh();
      Map<String, Object> config = new HashMap<>(base);
      if (fieldValues[i] != null) {
        config.put("keywords", fieldValues[i]);
      }
      seen[i] = sameBoundary(sent(p.get(), path, answer, config));
    }
    assertThat(seen[1]).isEqualTo(seen[0]);
    assertThat(seen[2]).isEqualTo(seen[0]);
    assertThat(seen[0])
        .doesNotContain("keyterms")
        .doesNotContain("context_bias")
        .doesNotContain("keywords[]")
        .doesNotContain("Spellings")
        .doesNotContain("may occur");
  }

  @Test
  void anOldConfigWithoutTheFieldMakesTheSameRequestAsBefore() throws Exception {
    Map<String, Object> base = Map.of("prompt", "Names: Modcron", "language", "en");
    sameRequestWithoutKeywords(() -> s.openAi(), "/v1/audio/transcriptions", "openai/transcription.json", base);
    sameRequestWithoutKeywords(() -> s.mistral(), "/v1/audio/transcriptions", "openai/transcription.json", base);
    sameRequestWithoutKeywords(
        () -> s.provider("groq", null, "/openai/v1"), "/openai/v1/audio/transcriptions", "openai/transcription.json", base);
    sameRequestWithoutKeywords(() -> s.gemini(), "/v1beta/interactions", "gemini/interaction-text.json", base);
    sameRequestWithoutKeywords(() -> s.elevenLabs(), "/v1/speech-to-text", "elevenlabs/speech-to-text.json", base);
  }

  @Test
  void theRequestsOfAnOldConfigAreExactlyWhatTheyWereBeforeTheField() {
    FakeService.Seen seen =
        sent(
            s.openAi(),
            "/v1/audio/transcriptions",
            "openai/transcription.json",
            Map.of("language", "en", "prompt", "Names: Modcron"));
    assertThat(sameBoundary(seen))
        .contains("name=\"prompt\"\r\n\r\nNames: Modcron\r\n")
        .contains("name=\"model\"\r\n\r\ngpt-transcribe\r\n")
        .contains("name=\"languages[]\"\r\n\r\nen\r\n")
        .contains("name=\"response_format\"\r\n\r\njson\r\n");
    assertThat(fields(seen.text(), "prompt")).hasSize(1);
  }

  @Test
  void theKeywordsFieldIsMultilineWithTemplatesAndOptional() throws Exception {
    var a =
        SpeechToText.Config.class
            .getRecordComponents()[java.util.Arrays.stream(SpeechToText.Config.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName)
                .toList()
                .indexOf("keywords")]
            .getAnnotation(com.modcron.node.Field.class);
    assertThat(a.label()).isEqualTo("Words to get right");
    assertThat(a.kind()).isEqualTo(com.modcron.node.FieldKind.MULTILINE);
    assertThat(a.templates()).isTrue();
    assertThat(a.required()).isFalse();
    assertThat(a.help()).contains("one per line").contains("{{path}}").contains("Empty: nothing changes").contains("224 tokens");
  }

  // The words count against the working memory held before sending

  @Test
  void theWordsAreCountedInTheMemoryHeldBeforeSendingAndRefusedInWordsWithoutRoom() {
    String big = "a".repeat(12_000_000);
    try (NodeHarness h = Stand.node(SpeechToText.class, s.mistral(), Map.of("keywords", big)).smallestServer().start()) {
      h.send(audio(h));
      assertThat(h.nextError().error().what()).startsWith("Nothing was sent: the words to get right");
    }
    assertThat(s.fake.seen()).isEmpty();
  }

  @Test
  void theWordsShareOfTheMemoryHeldForTheAnswerIsCountedToo() {
    long share = 16L << 20;
    int n = 1_000_000;
    while (com.modcron.node.MemoryEstimate.text(n) <= share) {
      n += 1_000_000;
    }
    int hi = n;
    int lo = n - 1_000_000;
    while (hi - lo > 1) { // the longest single word whose text alone still fits the share
      int mid = (lo + hi) >>> 1;
      if (com.modcron.node.MemoryEstimate.text(mid) <= share) {
        lo = mid;
      } else {
        hi = mid;
      }
    }
    String fits = "a".repeat(lo);
    try (NodeHarness h = Stand.node(SpeechToText.class, s.mistral(), Map.of("keywords", fits)).smallestServer().start()) {
      h.send(audio(h));
      // the words fit the share alone (requireRoom lets them by), but with the answer's own
      // memory held beside them they do not: refused in words naming the recording's transcript
      assertThat(h.nextError().error().what()).startsWith("Nothing was sent: the transcript of a recording");
    }
    assertThat(s.fake.seen()).isEmpty();
  }
}
