// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Multipart;
import com.modcron.node.Attachment;
import com.modcron.node.Choice;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.nodes.llm.provider.ModelLists;
import com.modcron.nodes.llm.provider.ProviderClient;
import com.modcron.nodes.llm.provider.StreamCall;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * ElevenLabs: text to speech ({@code POST /v1/text-to-speech/{voice}}) and Scribe speech to text
 * ({@code POST /v1/speech-to-text}), signed in with the xi-api-key header the provider service
 * sends.
 */
final class ElevenLabsAudio implements TextToSpeech.Speaker, SpeechToText.Transcriber {
  static final String DEFAULT_STT_MODEL = "scribe_v3";

  /** Scribe's models for files (the realtime ones work over a WebSocket, not here). */
  static final List<String> STT_MODELS = List.of("scribe_v3", "scribe_v2");

  private static final Pattern VOICE_ID = Pattern.compile("[A-Za-z0-9_-]{1,100}");

  private final ProviderClient c;

  ElevenLabsAudio(ProviderClient c) {
    this.c = c;
  }

  /** ElevenLabs' output format for a format of the form; null for one it does not make. */
  static String outputFormat(String format) {
    return switch (format) {
      case Audio.MP3 -> "mp3_44100_128";
      case Audio.WAV -> "wav_24000";
      case Audio.OPUS -> "opus_48000_64";
      case Audio.PCM -> "pcm_24000";
      default -> null;
    };
  }

  // Text to speech

  @Override
  public Plan plan(TextToSpeech.Ask ask) throws NodeError {
    if (outputFormat(ask.format()) == null) {
      throw new NodeError(
          "ElevenLabs makes mp3, wav, opus or pcm audio, not "
              + ask.format()
              + ": choose one of those as the format");
    }
    String voice = ask.voice();
    if (voice == null) {
      throw new NodeError("Choose a voice: ElevenLabs needs one (its voice id)");
    }
    if (!VOICE_ID.matcher(voice).matches()) {
      throw new NodeError(
          "'" + voice + "' is not an ElevenLabs voice id (letters, digits, '-' and '_' only)");
    }
    if (ask.speed() != null && (ask.speed() < 0.7 || ask.speed() > 1.2)) {
      throw new NodeError("ElevenLabs takes a speed of 0.7 to 1.2, not " + ask.speed());
    }
    return new Plan(
        "/v1/text-to-speech/" + voice,
        ask.model() == null ? "(the account's default)" : ask.model(),
        voice);
  }

  @Override
  public Attachment speak(TextToSpeech.Ask ask, Plan plan, NodeHost<?> host) throws NodeError {
    KitRequest r =
        KitRequest.post(plan.path())
            .query("output_format", outputFormat(ask.format()))
            .json(speechBody(ask))
            .asAttachment()
            .timeout(ask.timeout());
    try (KitAnswer a = c.http().send(r)) {
      return Attach.answer(a, ask.fileName(), Audio.contentType(ask.format()), host);
    }
  }

  private static ObjectNode speechBody(TextToSpeech.Ask ask) {
    ObjectNode body = JsonNodeFactory.instance.objectNode();
    body.put("text", ask.text());
    if (ask.model() != null) {
      body.put("model_id", ask.model());
    }
    if (ask.language() != null) {
      body.put("language_code", ask.language());
    }
    if (ask.speed() != null) {
      body.putObject("voice_settings").put("speed", ask.speed());
    }
    return body;
  }

  @Override
  public AudioStream openStream(TextToSpeech.Ask ask, Plan plan, NodeHost<?> host)
      throws NodeError {
    byte[] body = speechBody(ask).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    String path = plan.path() + "/stream?output_format=" + outputFormat(ask.format());
    return Streams.copying(
        StreamCall.open(host, c, path, body, "application/json", "audio/*", ask.timeout()));
  }

  @Override
  public List<Choice> models() throws NodeError {
    return ModelLists.models(c, m -> m.path("can_do_text_to_speech").asBoolean(false));
  }

  @Override
  public List<Choice> voices() throws NodeError {
    return ModelLists.pages(
        c,
        "/v2/voices",
        Map.of("page_size", "100"),
        "voices",
        "next_page_token",
        a -> a.path("has_more").asBoolean(false) ? a.path("next_page_token").asString(null) : null,
        null,
        v -> {
          String id = v.path("voice_id").asString(null);
          return id == null ? null : new Choice(id, v.path("name").asString(null), null);
        });
  }

  // Speech to text

  @Override
  public Call plan(SpeechToText.Hear hear) throws NodeError {
    Keywords.checkElevenLabs(hear.keywords());
    return new Call("/v1/speech-to-text", hear.model() == null ? DEFAULT_STT_MODEL : hear.model());
  }

  @Override
  public ObjectNode transcribe(SpeechToText.Hear hear, Call plan) throws NodeError {
    Attachment audio = hear.audio();
    Multipart form =
        Multipart.form()
            .field("model_id", plan.model())
            .field("language_code", hear.language());
    for (String keyterm : hear.keywords()) {
      form.field("keyterms", keyterm);
    }
    // each word's timestamps only when the raw answer is kept: they take 25 times the text
    form.field("timestamps_granularity", hear.keepRaw() ? "word" : "none")
        .file(
            "file",
            OpenAiAudio.fileName(audio, hear.type()),
            hear.type(),
            audio.size(),
            audio::openStream);
    KitRequest r = c.post(plan.path(), form).timeout(hear.timeout());
    try (KitAnswer a = c.send(r)) {
      JsonNode j = a.json();
      if (!j.path("text").isString()) {
        throw new NodeError("ElevenLabs' answer holds no transcript (no text)");
      }
      ObjectNode out = JsonNodeFactory.instance.objectNode();
      out.put("text", j.path("text").asString());
      if (j.path("language_code").isString()) {
        out.put("language", j.path("language_code").asString());
      }
      if (j.path("audio_duration_secs").isNumber()) {
        out.put("durationSeconds", j.path("audio_duration_secs").asDouble());
      }
      if (hear.keepRaw()) {
        out.set("raw", j);
      }
      return out;
    }
  }

  @Override
  public long answerPerSecond(SpeechToText.Hear hear) {
    return hear.keepRaw() ? SpeechToText.WORDS_PER_SECOND : SpeechToText.TEXT_PER_SECOND;
  }

  @Override
  public List<Choice> transcriptionModels() {
    return STT_MODELS.stream().map(Choice::of).toList();
  }
}
