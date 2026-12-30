// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.node.Attachment;
import com.modcron.node.Choice;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.FormView;
import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ResultWriter;
import com.modcron.node.StreamInfo;
import com.modcron.node.WriterContext;
import com.modcron.node.Path;
import com.modcron.node.ProcessNode;
import com.modcron.node.Problem;
import com.modcron.nodes.llm.provider.ApiStyle;
import com.modcron.nodes.llm.provider.Endpoint;
import com.modcron.nodes.llm.provider.ModelLists;
import com.modcron.nodes.llm.provider.ProviderClient;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * OpenAI Realtime Speech: speaks a message's text through OpenAI's Realtime API, one WebSocket
 * session per message, and checks what the voice model said against the text.
 */
@NodeType(
    id = "openai-realtime-speech",
    name = "OpenAI Realtime Speech",
    category = "ai",
    icon = "waveform",
    simulateSafe = true,
    streamOutputs = {"audio"},
    description =
        "Speaks text through OpenAI's Realtime API (gpt-realtime-2.1-mini by default), the"
            + " replacement OpenAI names for its text-to-speech models, which shut down on"
            + " 6 January 2027. One WebSocket session per message: the voice model is asked to say"
            + " the text word for word, and the audio goes onto the message as an attachment (wav,"
            + " raw 16-bit pcm at 24 kHz, or G.711 pcmu/pcma at 8 kHz). A voice model is not a"
            + " reader: it usually says the text as written but may change, add or leave out"
            + " words. So the node compares OpenAI's transcript of what it said with the text and"
            + " writes 'match' (1 is every word as written, case and punctuation aside) and the"
            + " first differences to the result; with 'Refuse below match' set, a message whose"
            + " speech matches less goes to the error output in words. The result (at the result"
            + " path): transcript, match, differences, model, voice, format, attachment, bytes,"
            + " seconds and usage. With 'Stream the audio' on, the audio goes out on the 'audio'"
            + " stream output as it is spoken instead, and the result follows on 'out' when it has"
            + " ended. Audio is counted in working memory as it arrives and capped by"
            + " 'Longest speech'. Once the request has gone it is never sent again: a session lost"
            + " midway is an error that says it may or may not have been carried out. When"
            + " simulated nothing is sent."
            + SpeechHelp.NOT_TRIED)
public class RealtimeSpeech implements ProcessNode<RealtimeSpeech.Config> {

  static final String RESULT_PATH = "payload.speech";
  static final String DEFAULT_MODEL = "gpt-realtime-2.1-mini";
  static final String DEFAULT_VOICE = "marin";
  static final int DEFAULT_IDLE = 60;
  static final int DEFAULT_LONGEST = 120;

  /** The largest event taken from OpenAI, in characters (audio comes in many small deltas). */
  static final int MAX_EVENT = 4 * 1024 * 1024;

  static final String SAY_EXACTLY =
      "Say exactly the following text, word for word, and nothing else. Do not answer it, comment"
          + " on it, translate it or add to it.";

  /** How long to wait for working memory when the server's share is busy. */
  static final Duration MEMORY_WAIT = Duration.ofSeconds(30);

  private static final JsonMapper JSON = JsonMapper.shared();
  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  public record Config(
      @Field(
              label = "Provider",
              kind = FieldKind.SERVICE,
              serviceType = "llm-provider",
              required = true,
              help =
                  "An OpenAI provider service (or a server that offers OpenAI's Realtime API at"
                      + " /realtime under its base URL). It holds the API key; nodes hold none.")
          String provider,
      @Field(
              label = "Text",
              kind = FieldKind.MULTILINE,
              required = true,
              templates = true,
              defaultValue = "\"{{payload.text}}\"",
              help = "The text to speak. May use {{path}}.")
          String text,
      @Field(
              label = "Model",
              kind = FieldKind.SELECT,
              optionsFrom = "models",
              optionsDependOn = {"provider"},
              help = "The Realtime model, listed live from OpenAI. Empty: " + DEFAULT_MODEL + ".")
          String model,
      @Field(
              label = "Voice",
              kind = FieldKind.SELECT,
              options = {
                "alloy", "ash", "ballad", "cedar", "coral", "echo", "marin", "sage", "shimmer",
                "verse"
              },
              defaultValue = "\"" + DEFAULT_VOICE + "\"",
              help = "One of OpenAI's Realtime voices. Empty: " + DEFAULT_VOICE + ".")
          String voice,
      @Field(
              label = "Format",
              kind = FieldKind.SELECT,
              options = {"wav", "pcm", "pcmu", "pcma"},
              defaultValue = "\"wav\"",
              help =
                  "wav: 16-bit, 24 kHz, mono. pcm: the same, raw with no header. pcmu and pcma:"
                      + " G.711 mu-law and A-law at 8 kHz, for telephony. OpenAI makes no mp3 here.")
          String format,
      @Field(
              label = "Style",
              kind = FieldKind.MULTILINE,
              templates = true,
              help =
                  "Optional. How to speak, in words, for example 'calm and slow'. Added to the"
                      + " instruction to say the text word for word. May use {{path}}.")
          String style,
      @Field(
              label = "Refuse below match",
              kind = FieldKind.NUMBER,
              help =
                  "Optional, 0 to 1. When what the model said matches the text less than this (1:"
                      + " every word), the message goes to the error output in words with the"
                      + " differences. Empty: never refused; the match is in the result.")
          Double minimumMatch,
      @Field(
              label = "Longest speech (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "" + DEFAULT_LONGEST,
              help =
                  "The most audio taken, in seconds of speech; more is refused in words. 120"
                      + " seconds of wav is about 5.8 MB.")
          Integer longestSeconds,
      @Field(
              label = "File name",
              kind = FieldKind.TEXT,
              templates = true,
              help =
                  "The attachment's name. May use {{path}}. Empty: speech.<format>. An attachment"
                      + " of that name already on the message is replaced.")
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
                  "Send the audio out on the 'audio' stream output as it is spoken (wav with an"
                      + " open length, or the raw format), instead of as an attachment once it is all"
                      + " there; it is not held, so Longest speech then only caps its length. The"
                      + " result (with the match) goes on 'out' once the speech has ended; below"
                      + " 'Refuse below match' it goes to the error output instead, the audio"
                      + " already streamed. Connect 'audio' when this is on (the draft check refuses"
                      + " it otherwise).")
          Boolean stream,
      @Field(
              label = "Time limit (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "" + DEFAULT_IDLE,
              help =
                  "How long OpenAI may go without sending anything, in seconds, before the"
                      + " session is given up.")
          Integer timeoutSeconds) {}

  /** The audio format as OpenAI names it, and its rate and bytes per second. */
  record Format(String name, String type, int rate, int bytesPerSecond, String contentType) {
    static Format of(String name) throws NodeError {
      return switch (name) {
        case "wav" -> new Format("wav", "audio/pcm", 24000, 48000, "audio/wav");
        case "pcm" -> new Format("pcm", "audio/pcm", 24000, 48000, "audio/pcm");
        case "pcmu" -> new Format("pcmu", "audio/pcmu", 8000, 8000, "audio/basic");
        case "pcma" -> new Format("pcma", "audio/pcma", 8000, 8000, "audio/x-alaw-basic");
        default -> throw new NodeError("'" + name + "' is not a format this node makes: wav, pcm, pcmu or pcma");
      };
    }
  }

  /** Opens sessions: the seam where the kit's WebSocket client will take over. */
  interface Opener {
    Session open(NodeHost<?> host, URI uri, Map<String, String> headers, Endpoint e) throws NodeError;
  }

  static final Opener JDK =
      (host, uri, headers, e) ->
          JdkSession.open(
              host.httpClient(),
              uri,
              headers,
              "OpenAI Realtime",
              java.util.Arrays.asList(e.apiKey()),
              Duration.ofSeconds(15),
              MAX_EVENT);

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String text = Path.render(c.text() == null ? "" : c.text(), in);
    if (text.isBlank()) {
      throw new NodeError("There is no text to speak: the Text field gave nothing for this message");
    }
    Format format =
        Format.of(TextToSpeech.blank(c.format()) ? "wav" : c.format().strip().toLowerCase(Locale.ROOT));
    String model = TextToSpeech.blank(c.model()) ? DEFAULT_MODEL : c.model().strip();
    String voice = TextToSpeech.blank(c.voice()) ? DEFAULT_VOICE : c.voice().strip();
    String style = TextToSpeech.blank(c.style()) ? null : Path.render(c.style(), in).strip();
    String name =
        TextToSpeech.blank(c.fileName()) ? "speech." + format.name() : Path.render(c.fileName(), in).strip();
    if (name.isEmpty()) {
      name = "speech." + format.name();
    }
    refuseHalfCharacter("Text", text);
    if (style != null) {
      refuseHalfCharacter("Style", style);
    }
    int longest = c.longestSeconds() == null ? DEFAULT_LONGEST : c.longestSeconds();
    Duration idle = Duration.ofSeconds(c.timeoutSeconds() == null ? DEFAULT_IDLE : c.timeoutSeconds());
    Endpoint e = ProviderClient.endpoint(host, c.provider());
    if (e.style() != ApiStyle.OPENAI) {
      throw new NodeError(
          "OpenAI Realtime Speech does not work with the LLM provider service '"
              + e.service()
              + "' ("
              + e.style().label()
              + "): it takes an OpenAI provider service");
    }
    URI uri = realtimeAddress(e.base(), model);
    ObjectNode result = F.objectNode();
    result.put("provider", e.service());
    result.put("model", model);
    result.put("voice", voice);
    result.put("format", format.name());
    result.put("attachment", name);
    if (host.simulating()) {
      result.put("simulated", true);
      result.put("wouldCall", uri.toString());
      result.put("characters", text.length());
      host.log().info("Simulated: nothing sent; a real run would open a session at " + uri);
      return Outputs.to("out", TextToSpeech.write(in, resultOr(c.resultPath()), result));
    }
    Map<String, String> headers = new LinkedHashMap<>();
    if (e.apiKey() != null) {
      headers.put("Authorization", "Bearer " + e.apiKey());
    }
    e.extraHeaders().forEach(headers::put);
    long cap = (long) longest * format.bytesPerSecond();
    if (Boolean.TRUE.equals(c.stream())) {
      return openStream(c, in, host, uri, headers, e, format, text, voice, style, name, idle, cap, longest, result);
    }
    Spoken spoken;
    try (MemoryLease lease = host.memory().reserve(64 * 1024);
        Session s = JDK.open(host, uri, headers, e)) {
      s.sendText(sessionUpdate(format, voice).toString());
      s.sendText(responseCreate(text, style).toString());
      Attachment audio;
      try {
        spoken = collect(s, idle, cap, longest, lease, null);
        audio = attachment(spoken, format, name, lease, host);
      } catch (Refused r) {
        throw r;
      } catch (NodeError | RuntimeException | java.io.IOException x) {
        throw Unread.of("OpenAI Realtime", x);
      }
      String below = describe(c, text, spoken, audio.size(), format, result);
      if (below != null) {
        throw new NodeError(below + " The speech was made, so it may have been charged.");
      }
      Message out = in.withoutAttachment(name).withAttachment(audio);
      return Outputs.to("out", TextToSpeech.write(out, resultOr(c.resultPath()), result));
    }
  }

  /**
   * Puts the match, bytes, seconds and usage into the result; the words of a refusal when the
   * match is below 'Refuse below match', else null.
   */
  static String describe(Config c, String text, Spoken spoken, long bytes, Format format, ObjectNode result) {
    Match.Result m = Match.compare(text, spoken.transcript());
    result.put("transcript", spoken.transcript());
    result.put("match", m.match());
    result.put("differences", m.differences());
    if (!m.examples().isEmpty()) {
      var list = result.putArray("examples");
      m.examples().forEach(list::add);
    }
    result.put("bytes", bytes);
    result.put("seconds", Math.round(spoken.bytes() * 100.0 / format.bytesPerSecond()) / 100.0);
    if (spoken.usage() != null) {
      result.set("usage", spoken.usage());
    }
    if (c.minimumMatch() != null && m.match() < c.minimumMatch()) {
      return "What OpenAI's voice model said matches the text only "
          + m.match()
          + " (below "
          + c.minimumMatch()
          + "): "
          + (m.examples().isEmpty() ? m.differences() + " differences" : String.join("; ", m.examples()))
          + ". It said: \""
          + shorten(spoken.transcript(), 300)
          + "\".";
    }
    return null;
  }

  /**
   * Stream the audio: the session is opened and asked here, so a failure to connect goes to the
   * error output with nothing streamed; the stream's writer reads the speech and writes it out, and
   * returns the result.
   */
  private static Outputs openStream(
      Config c,
      Message in,
      NodeHost<?> host,
      URI uri,
      Map<String, String> headers,
      Endpoint e,
      Format format,
      String text,
      String voice,
      String style,
      String name,
      Duration idle,
      long cap,
      int longest,
      ObjectNode result)
      throws NodeError {
    if (!TextToSpeech.audioWired(host)) {
      throw new NodeError(
          "Stream the audio is on but nothing is connected to the 'audio' stream output:"
              + " connect it, or turn Stream the audio off (nothing was sent)");
    }
    result.put("streamed", true);
    Session s = JDK.open(host, uri, headers, e);
    boolean handed = false;
    try {
      s.sendText(sessionUpdate(format, voice).toString());
      s.sendText(responseCreate(text, style).toString());
      StreamInfo info = new StreamInfo(name, format.contentType(), -1);
      Outputs out =
          Outputs.none().andStream("audio", in, info, new Streamed(c, in, s, format, text, idle, cap, longest, result));
      handed = true;
      return out;
    } finally {
      if (!handed) {
        s.close();
      }
    }
  }

  /** The writer of a streamed speech: it owns the session from the handler on. */
  private record Streamed(
      Config c,
      Message in,
      Session s,
      Format format,
      String text,
      Duration idle,
      long cap,
      int longest,
      ObjectNode result)
      implements ResultWriter {
    @Override
    public Outputs write(java.io.OutputStream out, WriterContext ctx) throws Exception {
      Spoken spoken;
      int header = format.name().equals("wav") ? 44 : 0;
      try (Session session = s;
          MemoryLease lease = ctx.memory().reserve(64 * 1024, MEMORY_WAIT)) {
        if (header > 0) {
          byte[] h = new byte[44];
          wavHeader(h, 0xFFFFFFFFL - 36, format.rate()); // the length is not known yet
          out.write(h);
        }
        spoken = collect(session, idle, cap, longest, lease, out);
      } catch (com.modcron.node.StreamFailed readersGone) {
        throw readersGone; // the stream was taken down: its words are the engine's
      } catch (Refused r) {
        throw r; // OpenAI's refusal: nothing was carried out
      } catch (NodeError | RuntimeException | java.io.IOException x) {
        throw Unread.of("OpenAI Realtime", x);
      }
      ObjectNode r = result.deepCopy();
      String below = describe(c, text, spoken, header + spoken.bytes(), format, r);
      if (below != null) {
        return Outputs.error(in, below + " The audio was streamed, so it may have been charged.");
      }
      return Outputs.to("out", TextToSpeech.write(in, resultOr(c.resultPath()), r));
    }

    @Override
    public Outputs refused(String why, WriterContext ctx) {
      s.close();
      String words = Unread.of("OpenAI Realtime", new NodeError("The speech was not streamed: " + why)).getMessage();
      if (why != null && why.startsWith("nothing is connected")) {
        return Outputs.error(in, words);
      }
      ctx.log().warn(words);
      return Outputs.none();
    }
  }

  private static String resultOr(String p) {
    return TextToSpeech.blank(p) ? RESULT_PATH : p;
  }

  static String shorten(String s, int n) {
    return s.length() <= n ? s : s.substring(0, n) + "…";
  }

  /** The Realtime address under an OpenAI base URL: https becomes wss, http ws. */
  static URI realtimeAddress(String base, String model) throws NodeError {
    URI b = URI.create(base);
    String scheme =
        switch (b.getScheme() == null ? "" : b.getScheme().toLowerCase(Locale.ROOT)) {
          case "https" -> "wss";
          case "http" -> "ws";
          default -> throw new NodeError("The base URL " + base + " is not http or https");
        };
    String path = (b.getRawPath() == null ? "" : b.getRawPath().replaceAll("/+$", "")) + "/realtime";
    String query = "model=" + java.net.URLEncoder.encode(model, java.nio.charset.StandardCharsets.UTF_8);
    return URI.create(scheme + "://" + b.getRawAuthority() + path + "?" + query);
  }

  /**
   * Refuses half a character (a surrogate without its other half): it cannot be written as UTF-8, and
   * Java's WebSocket client that meets one past the first part of a message sends that part and then
   * nothing more on the connection.
   */
  private static void refuseHalfCharacter(String field, String text) throws NodeError {
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      if (!Character.isSurrogate(ch)) {
        continue;
      }
      if (Character.isHighSurrogate(ch) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
        i++;
        continue;
      }
      throw new NodeError(
          field
              + " has half a character at position "
              + (i + 1)
              + " (an emoji or another character cut in two), which cannot be sent. Nothing was sent:"
              + " cut the text between whole characters.");
    }
  }

  static ObjectNode sessionUpdate(Format format, String voice) {
    ObjectNode ev = F.objectNode().put("type", "session.update");
    ObjectNode session = ev.putObject("session").put("type", "realtime");
    session.putArray("output_modalities").add("audio");
    ObjectNode output = session.putObject("audio").putObject("output");
    output.putObject("format").put("type", format.type()).put("rate", format.rate());
    output.put("voice", voice);
    session.putNull("turn_detection");
    return ev;
  }

  static ObjectNode responseCreate(String text, String style) {
    ObjectNode ev = F.objectNode().put("type", "response.create");
    ObjectNode r = ev.putObject("response");
    r.put("conversation", "none");
    r.putArray("input");
    r.putArray("output_modalities").add("audio");
    r.put(
        "instructions",
        SAY_EXACTLY + (style == null ? "" : " Speak it this way: " + style + ".") + "\n\n" + text);
    return ev;
  }

  /** OpenAI's refusal of the request in its own words: nothing was carried out. */
  static final class Refused extends NodeError {
    private static final long serialVersionUID = 1L;

    Refused(String what) {
      super(what);
    }
  }

  /** What came back: the audio's pieces, their length, the transcript and the usage. */
  record Spoken(List<byte[]> chunks, long bytes, String transcript, JsonNode usage) {}

  /**
   * Reads the response to its end: the audio held in pieces counted in the lease, or, with {@code
   * out}, written there as it comes and not held.
   */
  static Spoken collect(
      Session s, Duration idle, long cap, int longest, MemoryLease lease, java.io.OutputStream out)
      throws NodeError, java.io.IOException {
    List<byte[]> chunks = new ArrayList<>();
    long total = 0;
    // Real waiting, not the engine's clock: the whole response may take the longest speech plus
    // one idle time, however its events trickle in.
    Duration whole = Duration.ofSeconds(longest).plus(idle);
    long deadline = System.nanoTime() + whole.toNanos();
    StringBuilder transcript = new StringBuilder();
    String doneTranscript = null;
    while (true) {
      long left = deadline - System.nanoTime();
      String overdue =
          "OpenAI Realtime did not finish the speech within "
              + whole.toSeconds()
              + " seconds (Longest speech plus the time limit): given up";
      if (left <= 0) {
        throw new NodeError(overdue);
      }
      boolean last = Duration.ofNanos(left).compareTo(idle) < 0;
      String text;
      try {
        text = s.receive(last ? Duration.ofNanos(left) : idle);
      } catch (NodeError timedOut) {
        if (last && deadline - System.nanoTime() <= 0) {
          throw new NodeError(overdue, timedOut);
        }
        throw timedOut;
      }
      JsonNode ev;
      try {
        ev = JSON.readTree(text);
      } catch (RuntimeException notJson) {
        throw new NodeError("OpenAI Realtime sent an event that is not JSON", notJson);
      }
      switch (ev.path("type").asString("")) {
        case "error" -> {
          JsonNode err = ev.path("error");
          throw new Refused(
              "OpenAI Realtime refused: "
                  + err.path("message").asString(err.toString())
                  + (err.path("code").isString() ? " (" + err.path("code").asString() + ")" : ""));
        }
        case "response.output_audio.delta" -> {
          byte[] b = OpenAiAudio.decode(ev.path("delta").asString(""));
          if (total + b.length > cap) {
            throw new NodeError(
                "The speech is longer than " + longest + " seconds (Longest speech): refused");
          }
          if (out != null) {
            out.write(b);
          } else {
            lease.grow(b.length + 16L, MEMORY_WAIT);
            chunks.add(b);
          }
          total += b.length;
        }
        case "response.output_audio_transcript.delta" ->
            transcript.append(ev.path("delta").asString(""));
        case "response.output_audio_transcript.done" ->
            doneTranscript = ev.path("transcript").asString(null);
        case "response.done" -> {
          JsonNode r = ev.path("response");
          String status = r.path("status").asString("completed");
          if (!status.equals("completed")) {
            JsonNode why = r.path("status_details");
            throw new NodeError(
                "OpenAI Realtime ended the response as "
                    + status
                    + (why.isMissingNode() || why.isNull() ? "" : ": " + why));
          }
          JsonNode usage = r.path("usage");
          return new Spoken(
              chunks,
              total,
              doneTranscript != null ? doneTranscript : transcript.toString(),
              usage.isObject() ? usage : null);
        }
        default -> {
          // session.created, session.updated, response.created and the like
        }
      }
    }
  }

  /** The pieces joined into one attachment (with a wav header for wav), counted in the lease. */
  static Attachment attachment(Spoken s, Format f, String name, MemoryLease lease, NodeHost<?> host)
      throws NodeError {
    int header = f.name().equals("wav") ? 44 : 0;
    long size = header + s.bytes();
    if (size > Integer.MAX_VALUE - 16) {
      throw new NodeError("The speech is too large to keep as one attachment");
    }
    lease.grow(size + 16, MEMORY_WAIT);
    byte[] all = new byte[(int) size];
    if (header > 0) {
      wavHeader(all, s.bytes(), f.rate());
    }
    int at = header;
    for (byte[] b : s.chunks()) {
      System.arraycopy(b, 0, all, at, b.length);
      at += b.length;
    }
    s.chunks().clear();
    try {
      return lease.attachment(name, f.contentType(), all);
    } catch (UnsupportedOperationException noServer) {
      return new Attach.Plain(name, f.contentType(), all);
    }
  }

  /** A 44-byte RIFF/WAVE header for 16-bit mono PCM. */
  static void wavHeader(byte[] into, long dataBytes, int rate) {
    ByteBuffer b = ByteBuffer.wrap(into, 0, 44).order(ByteOrder.LITTLE_ENDIAN);
    b.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    b.putInt((int) (36 + dataBytes));
    b.put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    b.putInt(16).putShort((short) 1).putShort((short) 1).putInt(rate).putInt(rate * 2);
    b.putShort((short) 2).putShort((short) 16);
    b.put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    b.putInt((int) dataBytes);
  }

  @Override
  public List<Choice> options(String source, Config config, FormView form) throws NodeError {
    if (!"models".equals(source)) {
      return List.of();
    }
    try (ProviderClient c = ProviderClient.forForm(form, config.provider())) {
      c.requireStyle(EnumSet.of(ApiStyle.OPENAI), "OpenAI Realtime Speech");
      return ModelLists.models(c, m -> m.path("id").asString("").contains("realtime"));
    }
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    TextToSpeech.checkResultPath(c.resultPath(), problems);
    if (c.minimumMatch() != null && (c.minimumMatch() < 0 || c.minimumMatch() > 1)) {
      problems.add(Problem.error("minimumMatch", "Refuse below match is 0 to 1."));
    }
    if (c.longestSeconds() != null && (c.longestSeconds() < 1 || c.longestSeconds() > 3600)) {
      problems.add(Problem.error("longestSeconds", "Longest speech is 1 to 3600 seconds."));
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
}
