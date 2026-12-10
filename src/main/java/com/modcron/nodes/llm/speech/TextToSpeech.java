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
import com.modcron.node.ResultWriter;
import com.modcron.node.StreamInfo;
import com.modcron.node.WriterContext;
import com.modcron.nodes.llm.provider.ApiStyle;
import com.modcron.nodes.llm.provider.ModelLists;
import com.modcron.nodes.llm.provider.ProviderClient;
import com.modcron.nodes.llm.provider.WaitingMemory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Text to Speech: one provider call per message, the audio put on the message as an attachment.
 * The provider styles that speak: OpenAI's speech endpoint and the servers that copy it, Google
 * Gemini's TTS models, ElevenLabs.
 */
@NodeType(
    id = "text-to-speech",
    name = "Text to Speech",
    shortName = "TTS",
    category = "llm",
    icon = "speakerphone",
    simulateSafe = true,
    streamOutputs = {"audio"},
    description =
        "Turns text into spoken audio with one call to a provider for each message, and puts the"
            + " audio on the message as an attachment (the payload is kept; a short result object"
            + " goes to the result path: provider, model, voice, format, attachment, bytes)."
            + " Providers: OpenAI's /audio/speech and the servers that copy it (Groq, Mistral, local"
            + " servers), Google Gemini's TTS models, and ElevenLabs. OpenAI shuts down all its"
            + " speech models (tts-1, tts-1-hd, gpt-4o-mini-tts) on 6 January 2027; after that a"
            + " call to OpenAI itself is refused in words: use ElevenLabs, Gemini or a compatible"
            + " server instead. The voice list comes live from Gemini and ElevenLabs; OpenAI's"
            + " voices are listed here. Formats: mp3, wav, opus, aac, flac or pcm (16-bit, 24 kHz,"
            + " mono); Gemini makes wav or pcm, ElevenLabs mp3, wav, opus or pcm, and a format the"
            + " provider does not make is refused in words. With 'Stream the audio' on, the audio"
            + " goes out on the 'audio' stream output as it is made (OpenAI and compatible servers,"
            + " ElevenLabs, Gemini) and the message on 'out' carries the result without an"
            + " attachment; a refusal before the first byte goes to the error output, and a failure"
            + " once the stream has started ends the stream and is reported"
            + " in its 'ended' message. What the provider refuses goes to the"
            + " error output in its words. The call is never repeated once it may have reached the"
            + " provider (it costs money); a 429 is waited out and tried again. When simulated"
            + " nothing is sent: the result says what would be asked."
            + SpeechHelp.GEMINI_BETA
            + SpeechHelp.NOT_YET
            + SpeechHelp.NOT_TRIED)
public class TextToSpeech implements ProcessNode<TextToSpeech.Config> {

  static final String RESULT_PATH = "payload.speech";
  static final int DEFAULT_TIMEOUT = 120;
  static final EnumSet<ApiStyle> STYLES =
      EnumSet.of(ApiStyle.OPENAI, ApiStyle.GEMINI, ApiStyle.ELEVENLABS);

  public record Config(
      @Field(
              label = "Provider",
              kind = FieldKind.SERVICE,
              serviceType = "llm-provider",
              required = true,
              help = SpeechHelp.PROVIDER)
          String provider,
      @Field(
              label = "Text",
              kind = FieldKind.MULTILINE,
              required = true,
              templates = true,
              defaultValue = "\"{{payload.text}}\"",
              help =
                  "The text to speak. May use {{path}}. OpenAI takes at most 4096 characters;"
                      + " ElevenLabs and Gemini have limits of their own per model, and say so.")
          String text,
      @Field(
              label = "Model",
              kind = FieldKind.SELECT,
              optionsFrom = "models",
              optionsDependOn = {"provider"},
              help =
                  "The speech model, listed live from the provider. Empty: gemini-3.8-flash-lite-tts"
                      + " for Gemini, the account's default (eleven_multilingual_v2) for ElevenLabs;"
                      + " OpenAI and compatible servers need one (for Groq, for example,"
                      + " canopylabs/orpheus-v1-english).")
          String model,
      @Field(
              label = "Voice",
              kind = FieldKind.SELECT,
              optionsFrom = "voices",
              optionsDependOn = {"provider"},
              options = {
                "alloy", "ash", "ballad", "cedar", "coral", "echo", "fable", "marin", "nova", "onyx",
                "sage", "shimmer", "verse"
              },
              help =
                  "The voice. Gemini and ElevenLabs list theirs live (for ElevenLabs this is the"
                      + " voice id); OpenAI's built-in voices are listed when no live list can be"
                      + " had. Empty: alloy for OpenAI, Kore for Gemini; ElevenLabs needs one.")
          String voice,
      @Field(
              label = "Format",
              kind = FieldKind.SELECT,
              options = {"mp3", "wav", "opus", "aac", "flac", "pcm"},
              defaultValue = "\"mp3\"",
              help =
                  "The audio format. pcm is raw 16-bit audio at 24 kHz, mono, with no header."
                      + " Gemini makes wav or pcm only; ElevenLabs mp3, wav, opus or pcm.")
          String format,
      @Field(
              label = "Style",
              kind = FieldKind.MULTILINE,
              templates = true,
              help =
                  "Optional. How to speak, in words, for example 'cheerful and quick'. OpenAI's"
                      + " gpt-4o-mini-tts and compatible servers take it as instructions, Gemini as"
                      + " the speech style; ElevenLabs takes none (it is not sent). May use"
                      + " {{path}}.")
          String style,
      @Field(
              label = "Speed",
              kind = FieldKind.NUMBER,
              help =
                  "Optional. 1 is normal. OpenAI takes 0.25 to 4, ElevenLabs 0.7 to 1.2; Gemini"
                      + " takes none (ask in Style instead). Empty: the provider's default.")
          Double speed,
      @Field(
              label = "Language",
              kind = FieldKind.TEXT,
              help =
                  "Optional, ElevenLabs only: an ISO 639-1 code such as 'de' to enforce the"
                      + " language. The others work it out from the text.")
          String language,
      @Field(
              label = "File name",
              kind = FieldKind.TEXT,
              templates = true,
              help =
                  "The attachment's name. May use {{path}}. Empty: speech.<format>, for example"
                      + " speech.mp3. An attachment of that name already on the message is"
                      + " replaced.")
          String fileName,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"" + RESULT_PATH + "\"",
              help = SpeechHelp.RESULT_PATH)
          String resultPath,
      @Field(
              label = "Stream the audio",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help =
                  "Send the audio out on the 'audio' stream output as the provider makes it,"
                      + " instead of as an attachment once it is all there: for playing it while it"
                      + " is spoken, or for long texts. Gemini streams pcm (or wav with an open"
                      + " length); its events are read in the server's working memory. Connect"
                      + " 'audio' when this is on (the draft check refuses it otherwise): the call is"
                      + " made when the message is handled, and if the stream cannot be opened after"
                      + " all, the call is cut and the message goes to the error output in words"
                      + " (the call may still be charged).")
          Boolean stream,
      @Field(
              label = "Time limit (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "" + DEFAULT_TIMEOUT,
              help = SpeechHelp.TIME_LIMIT)
          Integer timeoutSeconds) {}

  /** What to ask, whatever the provider. */
  record Ask(
      String text,
      String model,
      String voice,
      String format,
      String style,
      Double speed,
      String language,
      String fileName,
      Duration timeout,
      boolean stream) {}

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String text = Path.render(c.text() == null ? "" : c.text(), in);
    if (text.isBlank()) {
      throw new NodeError("There is no text to speak: the Text field gave nothing for this message");
    }
    String format = blank(c.format()) ? Audio.MP3 : c.format().strip().toLowerCase(Locale.ROOT);
    String name =
        blank(c.fileName()) ? "speech." + format : Path.render(c.fileName(), in).strip();
    if (name.isEmpty()) {
      name = "speech." + format;
    }
    String style = blank(c.style()) ? null : Path.render(c.style(), in).strip();
    Duration timeout = Duration.ofSeconds(c.timeoutSeconds() == null ? DEFAULT_TIMEOUT : c.timeoutSeconds());
    // Once a call is sent, its answer's memory waits up to the time limit for room: the speech is
    // made, and is not dropped only because another node holds the memory at that moment.
    try (ProviderClient client =
        ProviderClient.open(
            host, c.provider(), b -> b.timeout(timeout).memory(new WaitingMemory(host.memory(), timeout)))) {
      client.requireStyle(STYLES, "Text to Speech");
      Ask ask =
          new Ask(
              text,
              trimmed(c.model()),
              trimmed(c.voice()),
              format,
              blank(style) ? null : style,
              c.speed(),
              trimmed(c.language()),
              name,
              timeout,
              Boolean.TRUE.equals(c.stream()));
      Speaker speaker = speaker(client);
      Speaker.Plan plan = speaker.plan(ask);
      ObjectNode result = JsonNodeFactory.instance.objectNode();
      result.put("provider", client.endpoint().service());
      result.put("model", plan.model());
      result.put("voice", plan.voice());
      result.put("format", format);
      result.put("attachment", name);
      if (host.simulating()) {
        result.put("simulated", true);
        result.put("wouldCall", "POST " + client.base() + plan.path());
        result.put("characters", text.length());
        host.log().info("Simulated: nothing sent; a real run would ask " + client.base() + plan.path());
        return Outputs.to("out", write(in, c.resultPath(), result));
      }
      if (Boolean.TRUE.equals(c.stream())) {
        result.put("streamed", true);
        StreamInfo info = new StreamInfo(name, Audio.contentType(format), -1);
        if (!audioWired(host)) { // only where the host lists stream outputs
          throw new NodeError(
              "Stream the audio is on but nothing is connected to the 'audio' stream output:"
                  + " connect it, or turn Stream the audio off (nothing was sent)");
        }
        AudioStream call = speaker.openStream(ask, plan, host);
        // the result goes on 'out' once the audio has ended, with the bytes streamed
        return Outputs.none()
            .andStream(
                "audio",
                in,
                info,
                handOver(call, timeout, in, c.resultPath(), result, client.endpoint().service()));
      }
      Attachment audio;
      try {
        audio = speaker.speak(ask, plan, host);
      } catch (com.modcron.kit.CallFailed f) {
        if (f.kind() == com.modcron.kit.CallFailed.Kind.TOO_LARGE) {
          // what was done and paid for, in words: the speech was made, and is not kept
          throw new NodeError(
              client.endpoint().service()
                  + " made the speech and sent it, but it is larger than this node keeps: "
                  + f.getMessage()
                  + ". It was not kept. The call was carried out, so it may have been charged:"
                  + " shorten the text, or turn on Stream the audio to take speech of any length.",
              f);
        }
        throw Unread.after(client.endpoint().service(), f);
      } catch (NodeError | RuntimeException e) {
        throw Unread.after(client.endpoint().service(), e);
      }
      result.put("bytes", audio.size());
      result.put("contentType", audio.contentType());
      Message out = in.withoutAttachment(name).withAttachment(audio);
      return Outputs.to("out", write(out, c.resultPath(), result));
    }
  }

  /** Whether the 'audio' stream output is connected (one the host does not list counts as yes). */
  static boolean audioWired(NodeHost<?> host) {
    return host.streamOutputs().stream()
        .filter(o -> o.name().equals("audio"))
        .findFirst()
        .map(com.modcron.node.OutputInfo::wired)
        .orElse(true);
  }

  /**
   * The writer of an opened call: it takes the call over, writes the audio (what it holds counted
   * in its own working memory) and returns the result, sent on 'out' after the stream's end with the
   * bytes streamed. If the stream is not opened after all, the call is cut.
   */
  static ResultWriter handOver(
      AudioStream call,
      Duration idle,
      Message message,
      String resultPath,
      ObjectNode result,
      String service) {
    return new ResultWriter() {
      @Override
      public Outputs write(java.io.OutputStream out, WriterContext ctx) throws Exception {
        long[] bytes = {0};
        java.io.OutputStream counting =
            new java.io.FilterOutputStream(out) {
              @Override
              public void write(byte[] b, int off, int len) throws java.io.IOException {
                out.write(b, off, len);
                bytes[0] += len;
              }

              @Override
              public void write(int b) throws java.io.IOException {
                out.write(b);
                bytes[0]++;
              }
            };
        try (call) {
          call.writeTo(counting, idle, ctx.memory());
        } catch (com.modcron.node.StreamFailed readersGone) {
          throw readersGone; // the stream was taken down: its words are the engine's
        } catch (NodeError | RuntimeException | java.io.IOException e) {
          throw Unread.of(service, e);
        }
        ObjectNode r = result.deepCopy();
        r.put("bytes", bytes[0]);
        return Outputs.to("out", TextToSpeech.write(message, resultPath, r));
      }

      @Override
      public Outputs refused(String why, WriterContext ctx) {
        call.close();
        String words = Unread.of(service, new NodeError("The audio was not streamed: " + why)).getMessage();
        if (why != null && why.startsWith("nothing is connected")) {
          return Outputs.error(message, words);
        }
        ctx.log().warn(words); // the engine sends the message to the error output in its words
        return Outputs.none();
      }
    };
  }

  static Speaker speaker(ProviderClient c) {
    return switch (c.style()) {
      case GEMINI -> new GeminiAudio(c);
      case ELEVENLABS -> new ElevenLabsAudio(c);
      default -> new OpenAiAudio(c);
    };
  }

  @Override
  public List<Choice> options(String source, Config config, FormView form) throws NodeError {
    try (ProviderClient c = ProviderClient.forForm(form, config.provider())) {
      c.requireStyle(STYLES, "Text to Speech");
      return switch (source) {
        case "models" -> speaker(c).models();
        case "voices" -> speaker(c).voices();
        default -> List.of();
      };
    }
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    checkResultPath(c.resultPath(), problems);
    if (c.speed() != null && (c.speed() < 0.25 || c.speed() > 4)) {
      problems.add(Problem.error("speed", "Speed is 0.25 to 4 (ElevenLabs: 0.7 to 1.2)."));
    }
    if (c.timeoutSeconds() != null && (c.timeoutSeconds() < 1 || c.timeoutSeconds() > 3600)) {
      problems.add(Problem.error("timeoutSeconds", "The time limit is 1 to 3600 seconds."));
    }
    if (Boolean.TRUE.equals(c.stream()) && !draft.outputWired("audio")) {
      problems.add(
          Problem.error(
              "stream",
              "Stream the audio is on but nothing is connected to the 'audio' stream output:"
                  + " connect it, or turn Stream the audio off."));
    }
    return problems;
  }

  /** A provider that speaks. */
  interface Speaker {
    /** What a call will be: the path under the base, and the model and voice as sent. */
    record Plan(String path, String model, String voice) {}

    /** Works out the call, refusing in words what this provider cannot do; sends nothing. */
    Plan plan(Ask ask) throws NodeError;

    /** Makes the call: the audio as an attachment named {@code ask.fileName()}. */
    Attachment speak(Ask ask, Plan plan, NodeHost<?> host) throws NodeError;

    /**
     * Makes the call in the handler and waits for its status and headers (a refusal is an error
     * here, for the error output); the audio is read later by {@link AudioStream#writeTo}.
     */
    default AudioStream openStream(Ask ask, Plan plan, NodeHost<?> host) throws NodeError {
      throw new NodeError("This provider's speech cannot be streamed here: turn off Stream the audio");
    }

    /** The models offered for speech, for the form. */
    List<Choice> models() throws NodeError;

    /** The voices, for the form. */
    List<Choice> voices() throws NodeError;
  }

  static Message write(Message in, String resultPath, ObjectNode result) throws NodeError {
    try {
      return Path.parse(blank(resultPath) ? RESULT_PATH : resultPath.strip()).write(in, result);
    } catch (IllegalArgumentException e) {
      throw new NodeError("The result path cannot be written: " + e.getMessage(), e);
    }
  }

  static void checkResultPath(String resultPath, List<Problem> problems) {
    if (blank(resultPath)) {
      return;
    }
    if (!Path.isValid(resultPath.strip())) {
      problems.add(Problem.error("resultPath", "Not a valid path."));
    } else if (!Path.parse(resultPath.strip()).root().equals("payload")) {
      problems.add(Problem.error("resultPath", "The result can only be written under payload."));
    }
  }

  static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  static String trimmed(String s) {
    return blank(s) ? null : s.strip();
  }
}
