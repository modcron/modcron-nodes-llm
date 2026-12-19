// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.kit.CallFailed;
import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Multipart;
import com.modcron.node.Attachment;
import com.modcron.node.Choice;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.nodes.llm.provider.ModelLists;
import com.modcron.nodes.llm.provider.Preset;
import com.modcron.nodes.llm.provider.ProviderClient;
import com.modcron.nodes.llm.provider.StreamCall;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * OpenAI's audio endpoints, {@code /audio/speech} and {@code /audio/transcriptions}, and the servers
 * that copy them (Groq, Mistral, local servers). Mistral names the voice {@code voice_id} and
 * answers speech as JSON with base64 audio; both shapes are read.
 */
final class OpenAiAudio implements TextToSpeech.Speaker, SpeechToText.Transcriber {
  /** OpenAI's longest text for one speech call. */
  static final int MAX_TEXT = 4096;

  /** OpenAI's largest file to transcribe. */
  static final long MAX_UPLOAD = 25L * 1000 * 1000;

  /** OpenAI's built-in voices. */
  static final List<String> VOICES =
      List.of(
          "alloy", "ash", "ballad", "cedar", "coral", "echo", "fable", "marin", "nova", "onyx",
          "sage", "shimmer", "verse");

  static final String RETIRED_TTS =
      "OpenAI shut down its text-to-speech models (tts-1, tts-1-hd and gpt-4o-mini-tts) on"
          + " 6 January 2027 and offers no replacement on this endpoint. Choose an ElevenLabs or"
          + " Google Gemini provider service, or an OpenAI-compatible server that still speaks.";

  static final String RETIRED_STT =
      "OpenAI shut down whisper-1 and its gpt-4o transcribe models on 26 February 2027: choose"
          + " gpt-transcribe as the model, or another provider (Gemini, ElevenLabs, Groq).";

  private static final Pattern SPEECH_MODEL =
      Pattern.compile("(?i).*(tts|speech|orpheus|playai|voice).*");
  private static final Pattern TRANSCRIPTION_MODEL =
      Pattern.compile("(?i).*(transcri|whisper|voxtral|stt|asr).*");
  private static final Pattern GONE =
      Pattern.compile(
          "(?i).*(deprecat|retired|shut ?down|no longer (available|supported)|does not exist|"
              + "not found|model_not_found|decommission).*");

  private final ProviderClient c;

  OpenAiAudio(ProviderClient c) {
    this.c = c;
  }

  private boolean openAi() {
    return c.endpoint().preset() == Preset.OPENAI;
  }

  private boolean mistral() {
    return c.endpoint().preset() == Preset.MISTRAL;
  }

  // Text to speech

  @Override
  public Plan plan(TextToSpeech.Ask ask) throws NodeError {
    if (ask.model() == null) {
      throw new NodeError(
          "Choose a speech model for '"
              + c.endpoint().service()
              + "'"
              + (openAi() ? ". " + RETIRED_TTS : ": OpenAI-compatible servers have no default"));
    }
    if (openAi() && ask.text().length() > MAX_TEXT) {
      throw new NodeError(
          "The text has "
              + ask.text().length()
              + " characters; OpenAI speaks at most "
              + MAX_TEXT
              + " in one call. Split it first (for example with Split), or shorten it");
    }
    String voice = ask.voice();
    if (voice == null) {
      if (!openAi()) {
        throw new NodeError(
            "Choose a voice: '" + c.endpoint().service() + "' has no default voice here");
      }
      voice = "alloy";
    }
    if (ask.stream() && mistral()) {
      throw new NodeError("Mistral's speech is not streamed here yet: turn off Stream the audio");
    }
    return new Plan("/audio/speech", ask.model(), voice);
  }

  @Override
  public Attachment speak(TextToSpeech.Ask ask, Plan plan, NodeHost<?> host) throws NodeError {
    ObjectNode body = speechBody(ask, plan);
    KitRequest r = c.post(plan.path(), body).asAttachment().timeout(ask.timeout());
    String base64;
    try (KitAnswer a = c.send(r)) {
      if (!a.contentType().toLowerCase(Locale.ROOT).contains("json")) {
        return Attach.answer(a, ask.fileName(), Audio.contentType(ask.format()), host);
      }
      // Mistral: {"audio_data": "<base64>"}
      JsonNode data = a.json().path("audio_data");
      if (!data.isString()) {
        throw new NodeError(
            "The answer from " + c.endpoint().service() + " holds no audio (no audio_data)");
      }
      base64 = data.asString();
    } catch (CallFailed f) {
      throw retired(f, plan.model(), RETIRED_TTS);
    }
    // the answer's memory is given back: holding none, the audio may wait for room
    return Attach.bytes(decode(base64), ask.fileName(), Audio.contentType(ask.format()), host, ask.timeout());
  }

  private ObjectNode speechBody(TextToSpeech.Ask ask, Plan plan) {
    ObjectNode body = JsonNodeFactory.instance.objectNode();
    body.put("model", plan.model());
    body.put("input", ask.text());
    body.put(mistral() ? "voice_id" : "voice", plan.voice());
    body.put("response_format", ask.format());
    if (ask.style() != null) {
      body.put("instructions", ask.style());
    }
    if (ask.speed() != null) {
      body.put("speed", ask.speed());
    }
    return body;
  }

  @Override
  public AudioStream openStream(TextToSpeech.Ask ask, Plan plan, NodeHost<?> host)
      throws NodeError {
    byte[] body = speechBody(ask, plan).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    StreamCall call;
    try {
      call = StreamCall.open(host, c, plan.path(), body, "application/json", "audio/*", ask.timeout());
    } catch (CallFailed f) {
      throw retired(f, plan.model(), RETIRED_TTS);
    }
    return Streams.copying(call);
  }

  @Override
  public List<Choice> models() throws NodeError {
    return filtered(SPEECH_MODEL);
  }

  @Override
  public List<Choice> voices() throws NodeError {
    if (!openAi()) {
      throw new NodeError(
          "'" + c.endpoint().service() + "' lists no voices: type the voice its documentation names");
    }
    return VOICES.stream().map(Choice::of).toList();
  }

  // Speech to text

  @Override
  public SpeechToText.Transcriber.Call plan(SpeechToText.Hear hear) throws NodeError {
    String model = hear.model();
    if (model == null) {
      model =
          switch (c.endpoint().preset()) {
            case OPENAI -> "gpt-transcribe";
            case GROQ -> "whisper-large-v3-turbo";
            case MISTRAL -> "voxtral-mini-latest";
            default ->
                throw new NodeError(
                    "Choose a transcription model for '"
                        + c.endpoint().service()
                        + "': OpenAI-compatible servers have no default");
          };
    }
    if (openAi() && hear.audio().size() > MAX_UPLOAD) {
      throw new NodeError(
          "The attachment '"
              + hear.audio().name()
              + "' is "
              + Audio.size(hear.audio().size())
              + "; OpenAI transcribes files up to 25 MB. Split or compress the audio first, or"
              + " use ElevenLabs, which takes larger files");
    }
    keywordsFor(hear, model);
    return new SpeechToText.Transcriber.Call("/audio/transcriptions", model);
  }

  /**
   * OpenAI's gpt-transcribe takes the words to get right as a list of their own, and the languages
   * as a list in place of the single language (the two are never sent together).
   */
  private boolean takesKeywordList(String model) {
    return openAi() && model.startsWith("gpt-transcribe");
  }

  /**
   * How the keywords go: Mistral and gpt-transcribe get a list of their own (checked here); other
   * models get them in the prompt, which Whisper-style models limit to 224 tokens. Refuses in
   * words, sending nothing.
   *
   * @return the prompt to send
   */
  private String keywordsFor(SpeechToText.Hear hear, String model) throws NodeError {
    if (hear.keywords().isEmpty() || mistral()) {
      return hear.prompt();
    }
    if (takesKeywordList(model)) {
      Keywords.checkOpenAi(hear.keywords());
      return hear.prompt();
    }
    boolean limited = !openAi() || model.toLowerCase(Locale.ROOT).startsWith("whisper");
    return Keywords.intoPrompt(hear.prompt(), hear.keywords(), openAi() ? "OpenAI" : c.endpoint().service(), limited);
  }

  @Override
  public ObjectNode transcribe(SpeechToText.Hear hear, SpeechToText.Transcriber.Call plan)
      throws NodeError {
    Attachment audio = hear.audio();
    Multipart form =
        Multipart.form()
            .file("file", fileName(audio, hear.type()), hear.type(), audio.size(), audio::openStream)
            .field("model", plan.model())
            .field(takesKeywordList(plan.model()) ? "languages[]" : "language", hear.language())
            .field("prompt", keywordsFor(hear, plan.model()))
            .field("response_format", "json");
    for (String keyword : hear.keywords()) {
      if (mistral()) {
        form.field("context_bias", keyword);
      } else if (takesKeywordList(plan.model())) {
        form.field("keywords[]", keyword);
      }
    }
    KitRequest r = c.post(plan.path(), form).timeout(hear.timeout());
    try (KitAnswer a = c.send(r)) {
      JsonNode j = a.json();
      JsonNode text = j.path("text");
      if (!text.isString()) {
        throw new NodeError(
            "The answer from " + c.endpoint().service() + " holds no transcript (no text)");
      }
      ObjectNode out = JsonNodeFactory.instance.objectNode();
      out.put("text", text.asString());
      if (j.path("language").isString()) {
        out.put("language", j.path("language").asString());
      }
      if (j.path("duration").isNumber()) {
        out.put("durationSeconds", j.path("duration").asDouble());
      }
      if (hear.keepRaw()) {
        out.set("raw", j);
      }
      return out;
    } catch (CallFailed f) {
      throw refusedWords(f, hear, plan.model());
    }
  }

  /**
   * Mistral's 400 when words to get right were sent, said with the field named (the audio and the
   * words together may be too long for the model), its own words kept; otherwise as {@link
   * #retired}.
   */
  private NodeError refusedWords(CallFailed f, SpeechToText.Hear hear, String model) {
    if (mistral()
        && !hear.keywords().isEmpty()
        && f.kind() == CallFailed.Kind.REFUSED
        && f.status() == 400) {
      String said = f.getMessage() == null ? "" : f.getMessage().replace('\n', ' ');
      return new NodeError(
          "Mistral refused the request with the words to get right sent as context_bias ("
              + hear.keywords().size()
              + " entries); nothing was transcribed. Shorten the words to get right or the"
              + " recording. Mistral said: "
              + said,
          f);
    }
    return retired(f, model, RETIRED_STT);
  }

  @Override
  public List<Choice> transcriptionModels() throws NodeError {
    return filtered(TRANSCRIPTION_MODEL);
  }

  /**
   * The provider's models that look like speech (or transcription) models by their names; all of
   * them when none does, since a compatible server may name its models anyhow.
   */
  private List<Choice> filtered(Pattern p) throws NodeError {
    List<Choice> all = ModelLists.models(c, null);
    List<Choice> some = all.stream().filter(m -> p.matcher(m.value()).matches()).toList();
    return some.isEmpty() ? all : some;
  }

  /**
   * OpenAI's refusal of a model it has shut down, in plain words; any other failure as it came.
   * Only for OpenAI itself: a compatible server's refusal is its own.
   */
  private NodeError retired(CallFailed f, String model, String words) {
    if (!openAi()
        || f.kind() != CallFailed.Kind.REFUSED
        || !(f.status() == 400 || f.status() == 404 || f.status() == 410)) {
      return f;
    }
    String said = f.getMessage() == null ? "" : f.getMessage().replace('\n', ' ');
    String answer = f.answer() == null ? "" : f.answer().replace('\n', ' ');
    if (!(said.contains(model) || answer.contains(model))
        || !(GONE.matcher(said).matches() || GONE.matcher(answer).matches())) {
      return f;
    }
    return new NodeError(
        "OpenAI no longer offers the model '" + model + "'. " + words + " (OpenAI said: " + said + ")",
        f);
  }

  /** A file name with an extension, which OpenAI needs to tell the format. */
  static String fileName(Attachment a, String type) {
    String name = a.name() == null || a.name().isBlank() ? "audio" : a.name();
    if (name.lastIndexOf('.') > 0) {
      return name;
    }
    String ext =
        switch (type) {
          case "audio/mpeg" -> "mp3";
          case "audio/wav", "audio/x-wav", "audio/wave" -> "wav";
          case "audio/ogg", "audio/opus" -> "ogg";
          case "audio/flac", "audio/x-flac" -> "flac";
          case "audio/mp4", "audio/m4a", "audio/x-m4a" -> "m4a";
          case "audio/webm", "video/webm" -> "webm";
          case "video/mp4" -> "mp4";
          default -> null;
        };
    return ext == null ? name : name + "." + ext;
  }

  static byte[] decode(String base64) throws NodeError {
    try {
      return Base64.getMimeDecoder().decode(base64);
    } catch (IllegalArgumentException e) {
      throw new NodeError("The audio in the answer is not valid base64: " + e.getMessage(), e);
    }
  }
}
