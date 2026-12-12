// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitRequest;
import com.modcron.node.Choice;
import com.modcron.node.Context;
import com.modcron.node.DraftView;
import com.modcron.node.Fact;
import com.modcron.node.Facts;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.FormView;
import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Overloaded;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import com.modcron.nodes.llm.provider.ApiStyle;
import com.modcron.nodes.llm.provider.Endpoint;
import com.modcron.nodes.llm.provider.HeldMemory;
import com.modcron.nodes.llm.provider.ModelLists;
import com.modcron.nodes.llm.provider.ProviderClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Agent (design-agent.md): the model in rounds, with the Agent Tools it may call. Each tool call
 * is handed to its tool's flow and answered by that flow's Tool Result; the results go back to the
 * model until it answers or a bound is reached.
 *
 * <p>A run cut short (a deploy, a stop, a reset) is never run again: its tools may already have
 * acted. It is marked in node context while it runs, and a message taken again with its mark still
 * there leaves by the error output in words.
 */
@NodeType(
    id = "agent",
    name = "Agent",
    category = "llm",
    icon = "robot",
    simulateSafe = false,
    workers = 16, // each run waits on its worker while its tools work (one worker per run)
    description =
        "Runs an AI model in rounds with the Agent Tools you pick. Workers (16 unless set) is how"
            + " many runs it does at once; more wait in its inbox. In each round the model answers,"
            + " or asks for tools; each tool call goes to that tool's flow (an Agent Tool trigger,"
            + " ending in a Tool Result), and the results go back to the model. Ends with the"
            + " answer on 'out', or by the error output when a bound is reached (rounds, time,"
            + " tokens), with the tool calls made so far. A tool is never called twice by the"
            + " Agent itself: a lost result is told to the model, which decides. When the server's"
            + " working memory is short, a result that does not fit is told to the model in words,"
            + " and a round may end only at its tools' time limit.")
public class Agent implements ProcessNode<Agent.Config> {

  public record Config(
      @Field(
              label = "Provider",
              kind = FieldKind.SERVICE,
              serviceType = "llm-provider",
              required = true,
              help = "The LLM provider service: the API, its address and its key.")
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
      @Field(label = "System prompt", kind = FieldKind.MULTILINE, templates = true, help = Help.SYSTEM)
          String systemPrompt,
      @Field(
              label = "Prompt",
              kind = FieldKind.MULTILINE,
              templates = true,
              help = "What to ask, such as {{payload.question}}. Sent as the last user message.")
          String userPrompt,
      @Field(
              label = "Messages path",
              kind = FieldKind.PATH,
              help =
                  "Optional. The conversation so far: the 'messages' an earlier run gave, or a list of"
                      + " {role, content} entries (user, assistant, system). Sent before the prompt.")
          String messagesPath,
      @Field(
              label = "Tools",
              kind = FieldKind.MULTISELECT,
              optionsFrom = "tools",
              help =
                  "The Agent Tools the model may call: those of this namespace, and those of other"
                      + " namespaces that allow it. Kept by node, so renaming a tool keeps it.")
          List<String> tools,
      @Field(
              label = "Most rounds",
              kind = FieldKind.NUMBER,
              defaultValue = "10",
              help = "One round is one call to the model. Past it the run ends by the error output.")
          Integer maxRounds,
      @Field(
              label = "Time limit (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "300",
              help = "For the whole run, the tools' waits included.")
          Integer timeLimitSeconds,
      @Field(
              label = "Token budget",
              kind = FieldKind.NUMBER,
              help =
                  "Optional. The run ends after the round that passes it, where the provider reports"
                      + " the tokens used.")
          Long tokenBudget,
      @Field(
              label = "Reply format",
              kind = FieldKind.SELECT,
              options = {"text", "json", "json-schema"},
              defaultValue = "\"text\"",
              help = Help.FORMAT)
          String replyFormat,
      @Field(label = "JSON schema", kind = FieldKind.JSON, showWhen = "replyFormat=json-schema", help = Help.SCHEMA)
          JsonNode jsonSchema,
      @Field(label = "Temperature", kind = FieldKind.NUMBER, help = Help.TEMPERATURE) Double temperature,
      @Field(label = "Max tokens", kind = FieldKind.NUMBER, help = Help.MAX_TOKENS) Integer maxTokens,
      @Field(
              label = "Reasoning effort",
              kind = FieldKind.TEXT,
              options = {"none", "minimal", "low", "medium", "high", "xhigh", "max"},
              help = Help.REASONING)
          String reasoning,
      @Field(label = "Other parameters", kind = FieldKind.JSON, help = Help.OTHER) JsonNode otherParameters,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help =
                  "Where the result goes: {answer, rounds, toolCalls, usage, messages}. messages is the"
                      + " conversation with this run, for the next one.")
          String resultPath) {

    int rounds() {
      return maxRounds == null ? 10 : maxRounds;
    }

    Duration time() {
      return Duration.ofSeconds(timeLimitSeconds == null ? 300 : timeLimitSeconds);
    }

    List<String> toolIds() {
      return tools == null ? List.of() : tools;
    }
  }

  static final JsonNodeFactory F = JsonNodeFactory.instance;

  /** The node context key that marks a run under way, by message id. */
  static final String RUN = "run:";

  /**
   * The tools of a run and the hand-over to them: the Agent Tool nodes picked, called through the
   * engine ({@link ToolCalls}); a stand-in in tests.
   */
  interface Toolbox {
    /** The tools picked, as the model is told of them; a picked one gone is an error in words. */
    List<ToolTalk.Tool> tools(NodeHost<Config> host, List<String> ids) throws NodeError;

    /** The hand-over of one run, from this message. */
    AgentLoop.Tools runner(NodeHost<Config> host, Message in) throws NodeError;
  }

  /** The Agent Tools picked, called through the engine (Node API 0.10). */
  static final Toolbox ENGINE = new ToolCalls();

  static volatile Toolbox toolbox = ENGINE;

  @Override
  public Facts facts(Config config) {
    return Facts.of(Fact.callsOut());
  }

  /** How long a cut run's mark is kept for a message that may still be taken again. */
  static final Duration MARK_KEPT = Duration.ofDays(7);

  /**
   * Marks of runs whose message never came back (a reset sends it to the error output; a hard
   * shutdown drops it) are let go after a week.
   */
  @Override
  public void start(NodeHost<Config> host) {
    Context node = host.context(Context.Level.NODE);
    java.time.Instant before = host.now().minus(MARK_KEPT);
    for (String k : node.keys()) {
      JsonNode m = node.get(k);
      if (k.startsWith(RUN) && m != null && m.path("at").isString()
          && java.time.Instant.parse(m.path("at").asString()).isBefore(before)) {
        node.delete(k);
      }
    }
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    Context node = host.context(Context.Level.NODE);
    String mark = RUN + in.id();
    JsonNode cut = node.get(mark);
    if (cut != null) {
      node.delete(mark);
      return Outputs.error(in, cutWords(cut), F.objectNode().set("run", cut));
    }
    if (c.toolIds().isEmpty()) {
      return run(c, in, host, null); // no tool can act, so a cut run may simply run again: no mark
    }
    node.set(mark, F.objectNode().put("at", host.now().toString()));
    Outputs out;
    try {
      out = run(c, in, host, mark);
    } catch (NodeError e) {
      node.delete(mark);
      throw e;
    }
    node.delete(mark);
    return out;
  }

  private Outputs run(Config c, Message in, NodeHost<Config> host, String mark) throws NodeError {
    Endpoint endpoint = ProviderClient.endpoint(host, c.provider());
    ApiStyle api = endpoint.style();
    if (!LlmCompletion.STYLES.contains(api)) {
      throw new NodeError("The Agent works with OpenAI-compatible, Anthropic, Gemini and Bedrock providers");
    }
    Toolbox box = toolbox;
    List<ToolTalk.Tool> tools = box.tools(host, c.toolIds());
    Call start = start(c, in, api, endpoint);
    ArrayNode transcript = transcript(c, in);
    AgentLoop.Tools handOver = box.runner(host, in);
    AgentLoop.Tools marked =
        (uses, left) -> {
          // the calls about to go out are named in the mark, so a cut run says what it called
          ObjectNode m = F.objectNode().put("at", host.now().toString());
          ArrayNode names = m.putArray("calling");
          uses.forEach(u -> names.add(u.name()));
          if (mark != null) {
            host.context(Context.Level.NODE).set(mark, m);
          }
          return handOver.run(uses, left);
        };
    try (Conversation room = new Conversation(host)) {
      AgentLoop loop =
          new AgentLoop(
              api, tools, (call, t, left) -> ask(host, endpoint, c, api, call, t, left), marked, room,
              new AgentLoop.Bounds(c.rounds(), c.time(), c.tokenBudget()), elapsed(host));
      AgentLoop.Result r;
      try {
        r = loop.run(start, transcript);
      } catch (AgentLoop.Stopped s) {
        ObjectNode details = F.objectNode().put("rounds", s.rounds);
        ArrayNode calls = details.putArray("toolCalls");
        s.calls.forEach(m -> calls.add(brief(m)));
        return Outputs.error(in, s.getMessage(), details);
      }
      return Outputs.to("out", result(c, in, r));
    }
  }

  /**
   * The run's clock: the engine's time at its start, moved on by the time that really passed. The
   * run's time limit is time spent, model calls and tools' waits alike, so it is counted on a
   * monotonic clock (a test harness's engine clock stands still while calls really take time).
   */
  static java.util.function.Supplier<java.time.Instant> elapsed(NodeHost<?> host) {
    java.time.Instant began = host.now();
    long t0 = System.nanoTime();
    return () -> began.plusNanos(System.nanoTime() - t0);
  }

  /** One model call; an answer that came but cannot be read says the call was carried out. */
  private static JsonNode ask(
      NodeHost<Config> host,
      Endpoint endpoint,
      Config c,
      ApiStyle api,
      Call call,
      List<ToolTalk.Tool> tools,
      Duration left)
      throws NodeError {
    // what is left of the run's time limit, never the whole limit again
    Duration timeout = left.compareTo(Duration.ofMillis(100)) < 0 ? Duration.ofMillis(100) : left;
    Style style = Style.of(api);
    try (HeldMemory answerMemory = new HeldMemory(host.memory(), timeout);
        ProviderClient client =
            ProviderClient.open(
                host,
                endpoint,
                b -> b.timeout(timeout).answerCap(LlmCompletion.ANSWER_CAP).memory(answerMemory))) {
      // The request body is a printed copy of the conversation, which the conversation's own hold
      // (Room.need: the parsed turns, by shape) does not cover. Its room is held BEFORE it is
      // printed: the printed text (two bytes a character at most), from the conversation's size in
      // characters; once printed, grown by its UTF-8 bytes, which are sent as they are (read as a
      // stream, not copied again). The turns' estimate went from 12x to about 2x their
      // text, so the body is counted here, not hidden in that factor.
      long chars = AgentLoop.size(call.turns()) + (call.system() == null ? 0 : call.system().length()) + 64 * 1024;
      try (MemoryLease sending = LlmCompletion.reserveBeforeSending(host, com.modcron.node.MemoryEstimate.text(chars), 0)) {
        ObjectNode json = style.body(call, new Body(List.of()), false);
        ToolTalk.of(api).offer(json, tools);
        Calls.merge(json, call.other());
        byte[] body = json.toString().getBytes(StandardCharsets.UTF_8);
        try {
          sending.grow(body.length);
        } catch (Overloaded o) {
          throw new NodeError("Nothing was sent: " + o.getMessage(), o);
        }
        KitRequest request = client.post(style.path(call, false), body, "application/json");
        answerMemory.hold(LlmCompletion.ANSWER_ROOM);
        try (KitAnswer a = LlmCompletion.send(client, request)) {
          try {
            return a.json();
          } catch (NodeError notRead) {
            String memory = HeldMemory.noMemoryWords(notRead);
            if (memory != null) {
              throw LlmCompletion.noMemory(memory, notRead);
            }
            throw new NodeError(notRead.getMessage() + LlmCompletion.AFTER_SENT, notRead);
          } catch (Overloaded o) {
            throw LlmCompletion.noMemory(HeldMemory.afterSent(o), o);
          }
        }
      }
    }
  }

  /** The conversation's working memory, held for the run and grown as it grows. */
  static final class Conversation implements AgentLoop.Room, AutoCloseable {
    private final NodeHost<Config> host;
    private MemoryLease lease;

    Conversation(NodeHost<Config> host) {
      this.host = host;
    }

    @Override
    public void need(long want, long chars) throws NodeError {
      try {
        if (lease == null) {
          lease = host.memory().reserve(want);
        } else if (want > lease.bytes()) {
          lease.grow(want - lease.bytes());
        }
      } catch (Overloaded o) {
        throw new NodeError(
            "The conversation is " + chars / 1024 + " KB of text, too large for this server's working memory now: "
                + o.getMessage(),
            o);
      }
    }

    @Override
    public void close() {
      if (lease != null) {
        lease.close();
      }
    }
  }

  /** The first call of a run: settings, the conversation so far and the prompt. */
  static Call start(Config c, Message in, ApiStyle api, Endpoint endpoint) throws NodeError {
    try {
      String model = Path.render(c.model() == null ? "" : c.model(), in).strip();
      if (model.isEmpty()) {
        throw new NodeError("There is no model");
      }
      String system = Calls.blank(c.systemPrompt()) ? null : Path.render(c.systemPrompt(), in);
      List<Call.Turn> turns = new ArrayList<>(AgentLoop.turns(api, earlier(c, in)));
      String prompt = Calls.blank(c.userPrompt()) ? null : Path.render(c.userPrompt(), in);
      if (prompt != null) {
        turns.add(new Call.Turn("user", prompt));
      }
      if (turns.stream().noneMatch(t -> !t.role().equals("system"))) {
        throw new NodeError("There is nothing to ask: set a prompt or a list of messages");
      }
      Call.Format format =
          switch (c.replyFormat() == null ? "text" : c.replyFormat()) {
            case "json" -> Call.Format.JSON;
            case "json-schema" -> Call.Format.SCHEMA;
            case "text" -> Call.Format.TEXT;
            default -> throw new NodeError("Reply format is text, json or json-schema");
          };
      if (format == Call.Format.SCHEMA && (c.jsonSchema() == null || !c.jsonSchema().isObject())) {
        throw new NodeError("A json-schema reply needs a JSON Schema, an object");
      }
      return new Call(
          model, system, turns, c.temperature(), null, null, c.maxTokens(),
          Calls.tokenField(null, endpoint.preset()), List.of(), null, format,
          format == Call.Format.TEXT ? null : c.jsonSchema(),
          Calls.blank(c.reasoning()) ? null : c.reasoning().strip().toLowerCase(Locale.ROOT), null,
          Calls.other(c.otherParameters()));
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad prompt: " + e.getMessage(), e);
    }
  }

  private static JsonNode earlier(Config c, Message in) throws NodeError {
    if (Calls.blank(c.messagesPath())) {
      return F.arrayNode();
    }
    JsonNode list = Path.parse(c.messagesPath()).read(in);
    if (list == null || !list.isArray()) {
      throw new NodeError("There is no list of messages at " + c.messagesPath());
    }
    return list;
  }

  /** The conversation as the result gives it: the one so far and this run's prompt. */
  private static ArrayNode transcript(Config c, Message in) throws NodeError {
    ArrayNode t = (ArrayNode) earlier(c, in).deepCopy();
    if (!Calls.blank(c.userPrompt())) {
      t.addObject().put("role", "user").put("content", Path.render(c.userPrompt(), in));
    }
    return t;
  }

  static Message result(Config c, Message in, AgentLoop.Result r) throws NodeError {
    boolean json = c.replyFormat() != null && !c.replyFormat().equals("text");
    String text = r.answer().text() == null ? "" : r.answer().text();
    JsonNode answer = F.stringNode(text);
    if (json) {
      if (r.answer().cutOff()) {
        throw new NodeError("The answer was cut off by the token limit, so it is not complete JSON");
      }
      try {
        answer = LlmCompletion.JSON.readTree(Calls.stripFence(text));
      } catch (RuntimeException e) {
        throw new NodeError("The answer is not valid JSON: " + e.getMessage(), e);
      }
    }
    ObjectNode result = F.objectNode();
    result.set("answer", answer);
    result.put("rounds", r.rounds());
    ArrayNode calls = result.putArray("toolCalls");
    r.calls().forEach(m -> calls.add(m.json()));
    ObjectNode usage = result.putObject("usage");
    usage.put("inputTokens", r.inputTokens());
    usage.put("outputTokens", r.outputTokens());
    usage.put("totalTokens", r.inputTokens() + r.outputTokens());
    result.put("model", r.answer().model());
    result.set("messages", r.messages());
    String path = Calls.blank(c.resultPath()) ? "payload" : c.resultPath();
    try {
      return Path.parse(path).write(in, result);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Cannot write the result: " + e.getMessage(), e);
    }
  }

  /** A tool call for an error's details (kept small: at most 4 KB of details are kept). */
  private static ObjectNode brief(AgentLoop.Made m) {
    ObjectNode o = F.objectNode().put("round", m.round()).put("tool", m.tool());
    if (m.error()) {
      o.put("error", true);
    }
    return o;
  }

  private static String cutWords(JsonNode cut) {
    List<String> calling = new ArrayList<>();
    cut.path("calling").forEach(n -> calling.add(n.asString("")));
    return calling.isEmpty()
        ? "The agent was stopped part-way through this message's run: it is not run again, since a"
            + " tool may already have acted"
        : "The agent was stopped while calling " + String.join(", ", calling)
            + ": it is not run again, since its tools may already have acted";
  }

  @Override
  public List<Choice> options(String source, Config config, FormView form) throws NodeError {
    if ("models".equals(source)) {
      try (ProviderClient c = ProviderClient.forForm(form, config.provider())) {
        c.requireStyle(LlmCompletion.STYLES, "Agent");
        return ModelLists.models(c, null);
      }
    }
    if ("tools".equals(source)) {
      return form.callables(ToolCalls.TYPE);
    }
    return List.of();
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> p = new ArrayList<>();
    if (c.rounds() < 1 || c.rounds() > 100) {
      p.add(Problem.error("maxRounds", "Most rounds is 1 to 100."));
    }
    if (c.time().toSeconds() < 1 || c.time().toHours() > 24) {
      p.add(Problem.error("timeLimitSeconds", "The time limit is 1 second to 24 hours."));
    }
    if (c.tokenBudget() != null && c.tokenBudget() < 1) {
      p.add(Problem.error("tokenBudget", "A token budget is a number of tokens above 0, or empty for none."));
    }
    if (c.toolIds().isEmpty()) {
      p.add(Problem.warning("tools", "No tools are picked: the Agent then answers in one round, as LLM Completion does."));
    }
    if (c.time().toMinutes() > 5 && !c.toolIds().isEmpty() && draft.workers() <= 1) {
      p.add(
          Problem.warning(
              "timeLimitSeconds",
              "A run may take up to " + AgentLoop.words(c.time()) + " and holds the Agent while its tools work:"
                  + " with one worker, other messages wait meanwhile. Raise Workers to run several at once."));
    }
    return p;
  }
}
