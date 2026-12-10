// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitRequest;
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
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import com.modcron.node.StreamInfo;
import com.modcron.nodes.llm.provider.ApiStyle;
import com.modcron.nodes.llm.provider.Endpoint;
import com.modcron.nodes.llm.provider.HeldMemory;
import com.modcron.nodes.llm.provider.ModelLists;
import com.modcron.nodes.llm.provider.ProviderClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "llm-completion",
    name = "LLM Completion",
    category = "llm",
    icon = "sparkles",
    simulateSafe = false,
    streamOutputs = {LlmCompletion.REPLY},
    description = Help.DESCRIPTION)
public class LlmCompletion implements ProcessNode<LlmCompletion.Config> {

  public record Config(
      @Field(
              label = "Provider",
              kind = FieldKind.SERVICE,
              serviceType = "llm-provider",
              required = true,
              help = "The LLM provider service: the API, its address and its key, kept once and shared.")
          String provider,
      @Field(
              label = "Model",
              kind = FieldKind.SELECT,
              required = true,
              templates = true,
              optionsFrom = "models",
              optionsDependOn = {"provider"},
              help = Help.MODEL)
          String model,
      @Field(
              label = "System prompt",
              kind = FieldKind.MULTILINE,
              templates = true,
              help = Help.SYSTEM)
          String systemPrompt,
      @Field(
              label = "User prompt",
              kind = FieldKind.MULTILINE,
              templates = true,
              help = "What to ask. May use {{path}}, for example Summarise: {{payload.text}}. Sent as the last user message, with the attachments.")
          String userPrompt,
      @Field(label = "Messages path", kind = FieldKind.PATH, help = Help.MESSAGES)
          String messagesPath,
      @Field(
              label = "Attachments",
              kind = FieldKind.SELECT,
              options = {"none", "all", "named"},
              defaultValue = "\"none\"",
              help = Help.ATTACHMENTS)
          String attachments,
      @Field(
              label = "Attachment names",
              kind = FieldKind.TEXT,
              templates = true,
              showWhen = "attachments=named",
              help = "The names of the message's attachments to send, separated by commas. May use {{path}}.")
          String attachmentNames,
      @Field(
              label = "Keep sent attachments",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = Help.KEEP_ATTACHMENTS)
          Boolean keepAttachments,
      @Field(
              label = "Files",
              kind = FieldKind.MULTILINE,
              templates = true,
              help = Help.FILES)
          String files,
      @Field(
              label = "Largest attachments (MB)",
              kind = FieldKind.NUMBER,
              defaultValue = "20",
              help = Help.MEDIA_LIMIT)
          Integer mediaLimitMb,
      @Field(label = "Temperature", kind = FieldKind.NUMBER, help = Help.TEMPERATURE)
          Double temperature,
      @Field(label = "Top P", kind = FieldKind.NUMBER, help = Help.TOP_P) Double topP,
      @Field(label = "Top K", kind = FieldKind.NUMBER, help = Help.TOP_K) Integer topK,
      @Field(label = "Max tokens", kind = FieldKind.NUMBER, help = Help.MAX_TOKENS)
          Integer maxTokens,
      @Field(
              label = "Token limit field",
              kind = FieldKind.SELECT,
              options = {"auto", "max_tokens", "max_completion_tokens"},
              defaultValue = "\"auto\"",
              help = Help.TOKEN_FIELD)
          String tokenField,
      @Field(label = "Stop sequences", kind = FieldKind.MULTILINE, help = Help.STOP)
          String stopSequences,
      @Field(label = "Seed", kind = FieldKind.NUMBER, help = Help.SEED) Long seed,
      @Field(
              label = "Reply format",
              kind = FieldKind.SELECT,
              options = {"text", "json", "json-schema"},
              defaultValue = "\"text\"",
              help = Help.FORMAT)
          String replyFormat,
      @Field(
              label = "JSON schema",
              kind = FieldKind.JSON,
              showWhen = "replyFormat=json-schema",
              help = Help.SCHEMA)
          JsonNode jsonSchema,
      @Field(
              label = "Reasoning effort",
              kind = FieldKind.TEXT,
              options = {"none", "minimal", "low", "medium", "high", "xhigh", "max"},
              help = Help.REASONING)
          String reasoning,
      @Field(label = "Thinking budget (tokens)", kind = FieldKind.NUMBER, help = Help.BUDGET)
          Integer thinkingBudget,
      @Field(label = "Other parameters", kind = FieldKind.JSON, help = Help.OTHER)
          JsonNode otherParameters,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload.reply\"",
              help = Help.RESULT)
          String resultPath,
      @Field(
              label = "Keep the raw answer",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "Also write the provider's whole answer, as 'raw' in the result.")
          Boolean keepRaw,
      @Field(
              label = "Time limit (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "120",
              help = Help.TIME_LIMIT)
          Integer timeoutSeconds,
      @Field(
              label = "Answer as",
              kind = FieldKind.SELECT,
              options = {"message", "stream"},
              defaultValue = "\"message\"",
              help = Help.ANSWER_AS)
          String answerAs,
      @Field(
              label = "Stream carries",
              kind = FieldKind.SELECT,
              options = {"text", "provider events"},
              defaultValue = "\"text\"",
              showWhen = "answerAs=stream",
              help = Help.STREAM_CARRIES)
          String streamCarries) {

    boolean streamed() {
      return "stream".equals(answerAs);
    }
  }

  /** The stream output the reply goes out on, with Answer as: stream. */
  static final String REPLY = "reply";

  static final JsonMapper JSON = JsonMapper.shared();
  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  /** The largest answer read, as text: a reply of the most tokens any model gives fits well. */
  static final long ANSWER_CAP = 10L * 1024 * 1024;

  /** Added to an answer that could not be read: the call was carried out all the same. */
  static final String AFTER_SENT =
      " (the call reached the provider and was carried out, so it may have been charged; sending"
          + " the message again makes a new call)";

  static final EnumSet<ApiStyle> STYLES =
      EnumSet.of(ApiStyle.OPENAI, ApiStyle.ANTHROPIC, ApiStyle.GEMINI, ApiStyle.BEDROCK);

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    return complete(c, in, host, ProviderClient.endpoint(host, c.provider()));
  }

  /** One completion with these settings against this provider: also the old LLM node's work. */
  static Outputs complete(Config c, Message in, NodeHost<?> host, Endpoint endpoint) throws NodeError {
    int timeout = c.timeoutSeconds() == null ? 120 : Math.max(1, c.timeoutSeconds());
    if (c.streamed() && !replyWired(host)) {
      throw new NodeError(NOT_WIRED + " (nothing was sent)");
    }
    // The answer's memory is held from before the send, and the kit reads it from there; more than
    // that waits up to the time limit for room: a sent call's answer is not dropped for memory.
    try (HeldMemory answerMemory = new HeldMemory(host.memory(), Duration.ofSeconds(timeout));
        ProviderClient client =
            ProviderClient.open(
                host,
                endpoint,
                b -> b.timeout(Duration.ofSeconds(timeout)).answerCap(ANSWER_CAP).memory(answerMemory))) {
      client.requireStyle(STYLES, "LLM Completion");
      Style style = Style.of(client.style());
      List<Call.Media> media = new ArrayList<>();
      long limit = mediaLimit(c);
      try (MemoryLease mediaLease = Media.collect(c, in, host, limit, media)) {
        Call call = Calls.build(c, in, media, client.endpoint().preset());
        Body body = new Body(media);
        ObjectNode json = style.body(call, body, c.streamed());
        Calls.merge(json, call.other());
        // The media's base64 is written while the request is sent, never held: only the JSON
        // around it is (as text and as bytes).
        String text = json.toString();
        // it may wait for room only while it holds none (a node holding memory never waits for more)
        try (MemoryLease textLease =
            reserveBeforeSending(host, 3L * text.length(), mediaLease.bytes() == 0 ? timeout : 0)) {
          Body.Generated generated = body.generate(text);
          if (c.streamed()) {
            return openStream(c, in, host, client, style, call, generated, media, timeout);
          }
          KitRequest request =
              client.post(style.path(call, false), generated.open(), generated.length(), "application/json");
          answerMemory.hold(ANSWER_ROOM); // "Nothing was sent" when there is no room

          JsonNode answer;
          Reply reply;
          try (KitAnswer a = send(client, request)) {
            try {
              answer = a.json();
              reply = style.parse(answer);
            } catch (NodeError notRead) {
              String memory = HeldMemory.noMemoryWords(notRead);
              if (memory != null) {
                throw noMemory(memory, notRead);
              }
              throw new NodeError(notRead.getMessage() + AFTER_SENT, notRead);
            } catch (com.modcron.node.Overloaded o) {
              throw noMemory(HeldMemory.afterSent(o), o);
            }
          }
          return Outputs.to("out", Calls.result(c, afterSending(c, in, media), reply, answer));
        }
      }
    }
  }

  /** The message as it goes on: the attachments sent are taken off unless they are to be kept. */
  static Message afterSending(Config c, Message in, List<Call.Media> media) {
    Message out = in;
    if (!Boolean.TRUE.equals(c.keepAttachments())) {
      for (Call.Media m : media) {
        if (in.attachments().containsKey(m.name())) {
          out = out.withoutAttachment(m.name());
        }
      }
    }
    return out;
  }

  static final String NOT_WIRED =
      "Answer as is stream but nothing is connected to the 'reply' stream output: connect it, or"
          + " answer as message";

  /**
   * Answer as stream: the call is made here, so a refusal (a status outside 200 to 299) goes to the
   * error output with nothing streamed; the answer is read by the stream's writer, which sends the
   * result after the stream's end.
   */
  private static Outputs openStream(
      Config c,
      Message in,
      NodeHost<?> host,
      ProviderClient client,
      Style style,
      Call call,
      Body.Generated generated,
      List<Call.Media> media,
      int timeout)
      throws NodeError {
    ApiStyle api = client.style();
    boolean provider = "provider events".equals(c.streamCarries());
    String events = api == ApiStyle.BEDROCK ? EventStream.TYPE : "text/event-stream";
    com.modcron.nodes.llm.provider.StreamCall opened =
        com.modcron.nodes.llm.provider.StreamCall.open(
            host,
            client,
            style.path(call, true),
            generated.open(),
            generated.length(),
            "application/json",
            events,
            Duration.ofSeconds(timeout));
    StreamInfo info =
        provider
            ? new StreamInfo(null, events, -1)
            : new StreamInfo(null, "text/plain; charset=utf-8", -1);
    return Outputs.none()
        .andStream(
            REPLY,
            in,
            info,
            new StreamedReply(
                c,
                afterSending(c, in, media),
                api,
                style,
                opened,
                provider ? StreamAnswer.Mode.PROVIDER : StreamAnswer.Mode.TEXT,
                Duration.ofSeconds(timeout)));
  }

  /** Whether the 'reply' stream output is connected (one the host does not list counts as yes). */
  static boolean replyWired(NodeHost<?> host) {
    return host.streamOutputs().stream()
        .filter(o -> o.name().equals(REPLY))
        .findFirst()
        .map(com.modcron.node.OutputInfo::wired)
        .orElse(true);
  }

  /**
   * What is held for the answer from before a call is sent: a completion's answer (and its parsed
   * tree) fits well; a larger one asks the server for more at once, never waiting.
   */
  static final long ANSWER_ROOM = 1024 * 1024;

  /** A reservation made before anything is sent: a refusal says so. */
  static MemoryLease reserveBeforeSending(NodeHost<?> host, long bytes, int waitSeconds) throws NodeError {
    try {
      return waitSeconds > 0
          ? host.memory().reserve(bytes, Duration.ofSeconds(waitSeconds))
          : host.memory().reserve(bytes);
    } catch (com.modcron.node.Overloaded o) {
      throw new NodeError("Nothing was sent: " + o.getMessage(), o);
    }
  }

  /** Sends; an answer that came but could not be read says the call was carried out. */
  static KitAnswer send(ProviderClient client, KitRequest request) throws NodeError {
    try {
      return client.send(request);
    } catch (com.modcron.kit.CallFailed f) {
      String memory = HeldMemory.noMemoryWords(f);
      if (memory != null) {
        throw noMemory(memory, f);
      }
      if (f.kind() == com.modcron.kit.CallFailed.Kind.TOO_LARGE
          || f.kind() == com.modcron.kit.CallFailed.Kind.NOT_JSON) {
        throw new NodeError(f.getMessage() + AFTER_SENT, f);
      }
      throw f;
    } catch (com.modcron.node.Overloaded o) {
      // the kit reserves for the answer once it is coming: the call was sent
      throw noMemory(HeldMemory.afterSent(o), o);
    }
  }

  /** What was done and paid for, when the answer came and there was no memory to read it. */
  static NodeError noMemory(String serverWords, Throwable cause) {
    return new NodeError(
        "The provider answered, but its answer could not be read: no working memory for it ("
            + serverWords
            + ")"
            + AFTER_SENT,
        cause);
  }

  static long mediaLimit(Config c) {
    int mb = c.mediaLimitMb() == null ? 20 : c.mediaLimitMb();
    return Math.max(0, mb) * 1024L * 1024L;
  }

  @Override
  public List<Choice> options(String source, Config config, FormView form) throws NodeError {
    if (!"models".equals(source)) {
      return List.of();
    }
    try (ProviderClient c = ProviderClient.forForm(form, config.provider())) {
      c.requireStyle(STYLES, "LLM Completion");
      return ModelLists.models(c, null);
    }
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> p = Checks.validate(c);
    if (c.streamed() && !draft.outputWired(REPLY)) {
      p.add(Problem.error("answerAs", NOT_WIRED + "."));
    }
    long wm = draft.workingMemory();
    long limit = mediaLimit(c);
    if (wm > 0 && !Calls.blank(c.files()) && limit + ANSWER_ROOM > wm) {
      p.add(
          Problem.warning(
              "mediaLimitMb",
              "Files are read into working memory while the call is sent: up to "
                  + limit / (1024 * 1024)
                  + " MB is more than this server's "
                  + Math.max(1, wm / (1024 * 1024))
                  + " MB of working memory, so a call with files that large is refused in words"
                  + " (attachments of the message are sent from the message and need none)."));
    }
    return p;
  }
}
