// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitRequest;
import com.modcron.node.Attachment;
import com.modcron.node.Choice;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.nodes.llm.provider.ModelLists;
import com.modcron.nodes.llm.provider.ProviderClient;
import com.modcron.nodes.llm.provider.Sse;
import com.modcron.nodes.llm.provider.StreamCall;
import java.io.InputStream;
import java.io.OutputStream;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Google Gemini's speech, through its Interactions API ({@code POST /interactions}, under the
 * {@code v1beta} base): its TTS models speak, its other models transcribe audio sent inline. One
 * API key, as for the LLM nodes.
 */
final class GeminiAudio implements TextToSpeech.Speaker, SpeechToText.Transcriber {
  /** The revision of the Interactions API these requests are written for. */
  static final String API_REVISION = "2026-05-20";

  static final String DEFAULT_TTS_MODEL = "gemini-3.8-flash-lite-tts";
  static final String DEFAULT_VOICE = "Kore";
  static final String DEFAULT_STT_MODEL = "gemini-3.8-flash";

  /** Gemini's largest request with inline audio, prompt and all. */
  static final long MAX_REQUEST = 20L * 1000 * 1000;

  static final String TRANSCRIBE =
      "Generate a verbatim transcript of the speech in this audio. Answer with the transcript"
          + " only: no headings, timestamps or comments.";

  private static final JsonNodeFactory F = JsonNodeFactory.instance;
  private static final JsonMapper JSON = JsonMapper.shared();

  private final ProviderClient c;

  GeminiAudio(ProviderClient c) {
    this.c = c;
  }

  // Text to speech

  @Override
  public Plan plan(TextToSpeech.Ask ask) throws NodeError {
    if (!ask.format().equals(Audio.WAV) && !ask.format().equals(Audio.PCM)) {
      throw new NodeError(
          "Gemini makes wav or pcm audio, not " + ask.format() + ": choose wav or pcm as the format");
    }
    return new Plan(
        "/interactions",
        ask.model() == null ? DEFAULT_TTS_MODEL : ask.model(),
        ask.voice() == null ? DEFAULT_VOICE : ask.voice());
  }

  @Override
  public Attachment speak(TextToSpeech.Ask ask, Plan plan, NodeHost<?> host) throws NodeError {
    KitRequest r =
        c.post(plan.path(), speechBody(ask, plan, false))
            .header("Api-Revision", API_REVISION)
            .asAttachment()
            .timeout(ask.timeout());
    String data;
    try (KitAnswer a = c.send(r)) {
      data = audioOf(a.json());
    }
    if (data == null) {
      throw new NodeError("Gemini's answer holds no audio: is '" + plan.model() + "' a TTS model?");
    }
    byte[] audio = OpenAiAudio.decode(data);
    return Attach.bytes(audio, ask.fileName(), Audio.contentType(ask.format()), host, ask.timeout());
  }

  /**
   * Streams the speech: server-sent step.delta events carrying base64 pcm, written out as they
   * come; for wav, after a header whose lengths are left open (the total is not known yet).
   */
  @Override
  public AudioStream openStream(TextToSpeech.Ask ask, Plan plan, NodeHost<?> host)
      throws NodeError {
    byte[] body =
        speechBody(ask, plan, true).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    StreamCall call =
        StreamCall.open(
            host, c, plan.path(), body, "application/json", "text/event-stream", ask.timeout());
    boolean wav = ask.format().equals(Audio.WAV);
    return new AudioStream() {
      @Override
      public void writeTo(OutputStream out, java.time.Duration idle, com.modcron.node.NodeMemory memory)
          throws Exception {
        // The event buffers are counted in the writer's own memory, which is its until it ends.
        try (com.modcron.node.MemoryLease lease =
                com.modcron.nodes.llm.provider.WaitingMemory.lease(memory.reserve(Sse.STEP, idle), idle.dividedBy(2), memory);
            InputStream in = call.body(idle)) {
          if (wav) {
            byte[] header = new byte[44];
            RealtimeSpeech.wavHeader(header, 0xFFFFFFFFL - 36, 24000);
            out.write(header);
          }
          new Sse(in, lease)
              .read(
                  (event, data) -> {
                    JsonNode ev;
                    try {
                      ev = JSON.readTree(data);
                    } catch (RuntimeException notJson) {
                      return true; // a keep-alive or a line that is not an event
                    }
                    String type = ev.path("event_type").asString("");
                    if (type.equals("error")) {
                      throw new NodeError(
                          "Gemini ended the stream: "
                              + ev.path("error").path("message").asString(ev.toString()));
                    }
                    JsonNode delta = ev.path("delta");
                    if (type.equals("step.delta")
                        && "audio".equals(delta.path("type").asString(""))
                        && delta.path("data").isString()) {
                      out.write(OpenAiAudio.decode(delta.path("data").asString()));
                    }
                    return !type.equals("interaction.completed");
                  });
        }
      }

      @Override
      public void close() {
        call.close();
      }
    };
  }

  /** The Interactions request for speech; all of Gemini's request building is in this class. */
  private static ObjectNode speechBody(TextToSpeech.Ask ask, Plan plan, boolean stream) {
    ObjectNode body = F.objectNode();
    body.put("model", plan.model());
    ObjectNode text = F.objectNode().put("type", "text").put("text", ask.text());
    if (ask.style() != null) {
      text.putArray("annotations")
          .addObject()
          .put("type", "speech_metadata")
          .put("style", ask.style());
    }
    ObjectNode turn = body.putArray("input").addObject().put("type", "user_input");
    turn.putArray("content").add(text);
    ObjectNode format = body.putObject("response_format").put("type", "audio");
    if (stream || ask.format().equals(Audio.PCM)) {
      format.put("mime_type", "audio/l16").put("sample_rate", 24000);
    } else {
      format.put("mime_type", "audio/wav");
    }
    body.putObject("generation_config")
        .putArray("speech_config")
        .addObject()
        .put("voice", plan.voice());
    if (stream) {
      body.put("stream", true);
    }
    return body;
  }

  /** The base64 audio of an interaction: the last audio content of its model output. */
  static String audioOf(JsonNode interaction) {
    String found = null;
    for (JsonNode step : interaction.path("steps")) {
      if (!"model_output".equals(step.path("type").asString(""))) {
        continue;
      }
      for (JsonNode content : step.path("content")) {
        if ("audio".equals(content.path("type").asString("")) && content.path("data").isString()) {
          found = content.path("data").asString();
        }
      }
    }
    if (found == null && interaction.path("output_audio").path("data").isString()) {
      found = interaction.path("output_audio").path("data").asString();
    }
    return found;
  }

  @Override
  public List<Choice> models() throws NodeError {
    return ModelLists.models(c, m -> m.path("name").asString("").contains("tts"));
  }

  @Override
  public List<Choice> voices() throws NodeError {
    return ModelLists.pages(
        c,
        "/voices",
        Map.of("page_size", "1000"),
        "voices",
        "page_token",
        a -> a.path("next_page_token").asString(null),
        null,
        v -> {
          String id = v.path("id").asString(null);
          return id == null ? null : new Choice(id, v.path("display_name").asString(null), null);
        });
  }

  // Speech to text

  @Override
  public Call plan(SpeechToText.Hear hear) throws NodeError {
    long length = body(hear, hear.model() == null ? DEFAULT_STT_MODEL : hear.model()).length();
    if (length > MAX_REQUEST) {
      throw new NodeError(
          "The attachment '"
              + hear.audio().name()
              + "' is "
              + Audio.size(hear.audio().size())
              + "; Gemini takes audio inline up to 20 MB per request, base64 and all (about"
              + " 14.9 MB of audio). Split or compress it first, or use ElevenLabs or OpenAI");
    }
    return new Call("/interactions", hear.model() == null ? DEFAULT_STT_MODEL : hear.model());
  }

  /** The request: the instruction, then the audio as base64, streamed from the attachment. */
  private static Base64Body body(SpeechToText.Hear hear, String model) {
    String instruction = hear.prompt() != null ? hear.prompt() : TRANSCRIBE;
    if (!hear.keywords().isEmpty()) {
      instruction += " " + Keywords.sentence("These words may occur: ", hear.keywords());
    }
    if (hear.language() != null) {
      instruction += " The speech is in the language with the code '" + hear.language() + "'.";
    }
    String mark = "AUDIO-" + UUID.randomUUID();
    ObjectNode b = F.objectNode();
    b.put("model", model);
    ArrayNode input = b.putArray("input");
    input.addObject().put("type", "text").put("text", instruction);
    input.addObject().put("type", "audio").put("mime_type", mimeType(hear.type())).put("data", mark);
    String json = b.toString();
    int at = json.indexOf(mark);
    Attachment a = hear.audio();
    return new Base64Body(
        json.substring(0, at), a::openStream, a.size(), json.substring(at + mark.length()));
  }

  /** The audio type as Gemini names it. */
  static String mimeType(String type) {
    return switch (type) {
      case "audio/mp4", "audio/x-m4a" -> "audio/m4a";
      case "audio/x-wav", "audio/wave" -> "audio/wav";
      default -> type;
    };
  }

  @Override
  public ObjectNode transcribe(SpeechToText.Hear hear, Call plan) throws NodeError {
    Base64Body body = body(hear, plan.model());
    KitRequest r =
        c.post(plan.path(), body::open, body.length(), "application/json")
            .header("Api-Revision", API_REVISION)
            .timeout(hear.timeout());
    try (KitAnswer a = c.send(r)) {
      JsonNode j = a.json();
      String text = textOf(j);
      if (text == null) {
        throw new NodeError("Gemini's answer holds no text: nothing was transcribed");
      }
      ObjectNode out = F.objectNode();
      out.put("text", text.strip());
      if (hear.keepRaw()) {
        out.set("raw", j);
      }
      return out;
    }
  }

  /** The text of an interaction's model output, its pieces joined. */
  static String textOf(JsonNode interaction) {
    StringBuilder sb = new StringBuilder();
    boolean any = false;
    for (JsonNode step : interaction.path("steps")) {
      if (!"model_output".equals(step.path("type").asString(""))) {
        continue;
      }
      for (JsonNode content : step.path("content")) {
        if ("text".equals(content.path("type").asString("")) && content.path("text").isString()) {
          sb.append(content.path("text").asString());
          any = true;
        }
      }
    }
    if (!any && interaction.path("output_text").isString()) {
      return interaction.path("output_text").asString();
    }
    return any ? sb.toString() : null;
  }

  @Override
  public List<Choice> transcriptionModels() throws NodeError {
    return ModelLists.models(
        c,
        m -> {
          String name = m.path("name").asString("");
          boolean generates = false;
          for (JsonNode g : m.path("supportedGenerationMethods")) {
            generates |= "generateContent".equals(g.asString(""));
          }
          return generates && !name.matches(".*(tts|image|embedding|live|veo|imagen).*");
        });
  }
}
