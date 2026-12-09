// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.node.Attachment;
import com.modcron.node.Choice;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.FormView;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Path;
import com.modcron.node.ProcessNode;
import com.modcron.node.Problem;
import com.modcron.nodes.llm.provider.ApiStyle;
import com.modcron.nodes.llm.provider.ProviderClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import tools.jackson.databind.node.ObjectNode;

/**
 * Speech to Text: one provider call per message, the transcript of an audio attachment written to
 * the result path. The audio is sent as it is read from the attachment, never copied.
 */
@NodeType(
    id = "speech-to-text",
    name = "Speech to Text",
    shortName = "STT",
    category = "llm",
    icon = "microphone",
    simulateSafe = true,
    description =
        "Transcribes an audio attachment with one call to a provider for each message, and writes"
            + " the transcript to the result path as an object: text, language (when the provider"
            + " says), durationSeconds (when it says), provider, model, attachment and, if asked,"
            + " raw (the provider's whole answer). The attachment is the one named, or the"
            + " message's only audio attachment; it is dropped from the message that goes on"
            + " unless Keep the audio is on. Providers: OpenAI's /audio/transcriptions and the"
            + " servers that copy it (Groq, Mistral, local servers), Google Gemini (the audio goes"
            + " inline with the request, at most 20 MB in all, so audio over about 14.9 MB is"
            + " refused in words), and ElevenLabs Scribe. OpenAI takes files up to 25 MB, and"
            + " shuts down whisper-1 and the gpt-4o transcribe models on 26 February 2027: use"
            + " gpt-transcribe. The audio is sent as it is read from the attachment, so it needs no"
            + " more working memory than the message already holds. What the provider refuses goes"
            + " to the error output in its words. The call is never repeated once it may have"
            + " reached the provider (it costs money); a 429 is waited out and tried again. When"
            + " simulated nothing is sent: the result says what would be asked."
            + SpeechHelp.GEMINI_BETA
            + SpeechHelp.NOT_YET
            + SpeechHelp.NOT_TRIED)
public class SpeechToText implements ProcessNode<SpeechToText.Config> {

  static final String RESULT_PATH = "payload.transcript";
  static final int DEFAULT_TIMEOUT = 300;
  static final EnumSet<ApiStyle> STYLES = TextToSpeech.STYLES;

  public record Config(
      @Field(
              label = "Provider",
              kind = FieldKind.SERVICE,
              serviceType = "llm-provider",
              required = true,
              help = SpeechHelp.PROVIDER)
          String provider,
      @Field(
              label = "Attachment",
              kind = FieldKind.TEXT,
              templates = true,
              help =
                  "The name of the attachment to transcribe. May use {{path}}. Empty: the"
                      + " message's only audio attachment (recognised by its type, or by an"
                      + " extension such as .mp3, .wav, .m4a, .ogg, .webm or .flac).")
          String attachment,
      @Field(
              label = "Model",
              kind = FieldKind.SELECT,
              optionsFrom = "models",
              optionsDependOn = {"provider"},
              help =
                  "The model, listed live from the provider. Empty: gpt-transcribe for OpenAI,"
                      + " whisper-large-v3-turbo for Groq, voxtral-mini-latest for Mistral,"
                      + " gemini-3.8-flash for Gemini, scribe_v3 for ElevenLabs; other compatible"
                      + " servers need one.")
          String model,
      @Field(
              label = "Language",
              kind = FieldKind.TEXT,
              help =
                  "Optional. The language spoken, as an ISO 639-1 code such as 'en' or 'de'."
                      + " Empty: the provider works it out.")
          String language,
      @Field(
              label = "Prompt",
              kind = FieldKind.MULTILINE,
              templates = true,
              help =
                  "Optional. For OpenAI and compatible servers, text that guides the transcript"
                      + " (names, spellings, the previous part). For Gemini, the instruction"
                      + " itself; empty asks for a verbatim transcript. ElevenLabs takes none. May"
                      + " use {{path}}.")
          String prompt,
      @Field(
              label = "Keep the raw answer",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help =
                  "Also write the provider's whole answer (word timings, segments where it gives"
                      + " them) as 'raw' in the result.")
          Boolean keepRaw,
      @Field(
              label = "Keep the audio",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help =
                  "Keep the transcribed attachment on the message that goes on. Off: it is"
                      + " dropped once transcribed, so a large recording does not travel on with"
                      + " its transcript.")
          Boolean keepAudio,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"" + RESULT_PATH + "\"",
              help = SpeechHelp.RESULT_PATH)
          String resultPath,
      @Field(
              label = "Time limit (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "" + DEFAULT_TIMEOUT,
              help = SpeechHelp.TIME_LIMIT)
          Integer timeoutSeconds) {}

  /** What to transcribe, whatever the provider. */
  record Hear(
      Attachment audio,
      String type,
      String model,
      String language,
      String prompt,
      boolean keepRaw,
      Duration timeout) {}

  /** A provider that transcribes. */
  interface Transcriber {
    /** What a call will be: the path under the base, and the model as sent. */
    record Call(String path, String model) {}

    /** Works out the call, refusing in words what this provider cannot take; sends nothing. */
    Call plan(Hear hear) throws NodeError;

    /** Makes the call: {text, language?, durationSeconds?, raw?}. */
    ObjectNode transcribe(Hear hear, Call plan) throws NodeError;

    /** The models offered for transcription, for the form. */
    List<Choice> transcriptionModels() throws NodeError;
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    Attachment audio = pick(in, c.attachment());
    String type = Audio.typeOf(audio);
    if (type == null) {
      type = "application/octet-stream";
    }
    Duration timeout = Duration.ofSeconds(c.timeoutSeconds() == null ? DEFAULT_TIMEOUT : c.timeoutSeconds());
    String prompt = TextToSpeech.blank(c.prompt()) ? null : Path.render(c.prompt(), in).strip();
    try (ProviderClient client = ProviderClient.open(host, c.provider(), b -> b.timeout(timeout))) {
      client.requireStyle(STYLES, "Speech to Text");
      Hear hear =
          new Hear(
              audio,
              type,
              TextToSpeech.trimmed(c.model()),
              TextToSpeech.trimmed(c.language()),
              TextToSpeech.blank(prompt) ? null : prompt,
              Boolean.TRUE.equals(c.keepRaw()),
              timeout);
      Transcriber t = transcriber(client);
      Transcriber.Call plan = t.plan(hear);
      ObjectNode result;
      if (host.simulating()) {
        result = host.json().objectNode();
        result.put("simulated", true);
        result.put("wouldCall", "POST " + client.base() + plan.path());
        result.put("bytes", audio.size());
        host.log().info("Simulated: nothing sent; a real run would ask " + client.base() + plan.path());
      } else {
        try {
          result = t.transcribe(hear, plan);
        } catch (NodeError | RuntimeException e) {
          throw Unread.after(client.endpoint().service(), e);
        }
      }
      result.put("provider", client.endpoint().service());
      result.put("model", plan.model());
      result.put("attachment", audio.name());
      Message out = Boolean.TRUE.equals(c.keepAudio()) ? in : in.withoutAttachment(audio.name());
      return Outputs.to("out", TextToSpeech.write(out, resultOr(c.resultPath()), result));
    }
  }

  private static String resultOr(String p) {
    return TextToSpeech.blank(p) ? RESULT_PATH : p;
  }

  static Transcriber transcriber(ProviderClient c) {
    return switch (c.style()) {
      case GEMINI -> new GeminiAudio(c);
      case ELEVENLABS -> new ElevenLabsAudio(c);
      default -> new OpenAiAudio(c);
    };
  }

  /** The attachment named, or the message's only audio attachment; refused in words otherwise. */
  static Attachment pick(Message in, String nameTemplate) throws NodeError {
    Map<String, Attachment> all = in.attachments();
    if (!TextToSpeech.blank(nameTemplate)) {
      String name = Path.render(nameTemplate, in).strip();
      Attachment a = all.get(name);
      if (a == null) {
        throw new NodeError(
            "The message has no attachment named '"
                + name
                + "'"
                + (all.isEmpty() ? ": it has none" : "; it has " + names(all.keySet())));
      }
      return a;
    }
    List<Attachment> audio =
        all.values().stream().filter(a -> Audio.typeOf(a) != null).toList();
    if (audio.size() == 1) {
      return audio.getFirst();
    }
    if (audio.isEmpty()) {
      throw new NodeError(
          all.isEmpty()
              ? "The message has no attachment to transcribe"
              : "The message has no audio attachment (it has "
                  + names(all.keySet())
                  + "): name the one to transcribe in Attachment");
    }
    throw new NodeError(
        "The message has several audio attachments ("
            + names(audio.stream().map(Attachment::name).toList())
            + "): name the one to transcribe in Attachment");
  }

  private static String names(java.util.Collection<String> names) {
    return names.stream().sorted().map(n -> "'" + n + "'").collect(Collectors.joining(", "));
  }

  @Override
  public List<Choice> options(String source, Config config, FormView form) throws NodeError {
    if (!"models".equals(source)) {
      return List.of();
    }
    try (ProviderClient c = ProviderClient.forForm(form, config.provider())) {
      c.requireStyle(STYLES, "Speech to Text");
      return transcriber(c).transcriptionModels();
    }
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    TextToSpeech.checkResultPath(c.resultPath(), problems);
    if (c.timeoutSeconds() != null && (c.timeoutSeconds() < 1 || c.timeoutSeconds() > 3600)) {
      problems.add(Problem.error("timeoutSeconds", "The time limit is 1 to 3600 seconds."));
    }
    return problems;
  }
}
