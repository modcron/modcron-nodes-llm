// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.node.NodeError;
import com.modcron.nodes.llm.provider.ApiStyle;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * An Agent's rounds: the model is asked with the tools offered; each tool call it makes is checked
 * and handed to its tool; the results go back to it; until it answers or a bound is reached. Knows
 * nothing of how a tool runs ({@link Tools}: the hand-over to an Agent Tool's flow) or how the model
 * is reached ({@link Model}), so it is tested against stand-ins of both.
 *
 * <p>A tool call is handed over once and never again: one whose result is lost or late is told to
 * the model in words, and the model decides.
 */
final class AgentLoop {
  static final JsonNodeFactory F = JsonNodeFactory.instance;

  /** At most this many tool calls in one round; more are answered to the model as refused. */
  static final int CALLS_PER_ROUND = 16;

  /** One call to the model: the raw answer, within {@code timeLeft} (what is left of the run's time limit). */
  interface Model {
    JsonNode ask(Call call, List<ToolTalk.Tool> tools, Duration timeLeft) throws NodeError;
  }

  /**
   * Runs one round's tool calls (all checked already, in the model's order) and gives one outcome
   * for each, in any order. Within {@code timeLeft}; a call with no result by then is an outcome
   * saying so, never an exception.
   */
  interface Tools {
    List<ToolTalk.Outcome> run(List<ToolTalk.Use> uses, Duration timeLeft) throws NodeError;

    /**
     * The round's results are about to be counted in the conversation's own memory ({@link Room}):
     * let go of what was held for them since they arrived.
     */
    default void settled() {}

    /**
     * The run has ended (an answer, a bound, an error, a stop): let go of everything, and hold
     * nothing for a call still out whose answer comes later.
     */
    default void ended() {
      settled();
    }
  }

  /**
   * Before each model call: the conversation's working memory ({@code bytes}, estimated as it is
   * held: text as text, turns in the style's shape as parsed JSON) and its size in characters for
   * words; refused in words when too large.
   */
  interface Room {
    void need(long bytes, long chars) throws NodeError;
  }

  /** The bounds of one run. {@code tokens} null: no token budget. */
  record Bounds(int rounds, Duration time, Long tokens) {}

  /** One tool call made, for the result and the trace. */
  record Made(int round, String id, String tool, JsonNode arguments, String result, boolean error, long ms) {
    ObjectNode json() {
      ObjectNode o = F.objectNode().put("round", round).put("id", id).put("tool", tool);
      o.set("arguments", arguments == null ? F.nullNode() : arguments);
      o.put(error ? "error" : "result", result);
      o.put("ms", ms);
      return o;
    }
  }

  /** How a run ended with an answer. */
  record Result(Reply answer, int rounds, List<Made> calls, long inputTokens, long outputTokens, ArrayNode messages) {}

  /** A run stopped by a bound or a refusal, with what it did until then. */
  static final class Stopped extends NodeError {
    private static final long serialVersionUID = 1L;
    final transient List<Made> calls;
    final int rounds;

    Stopped(String what, int rounds, List<Made> calls) {
      super(what);
      this.rounds = rounds;
      this.calls = List.copyOf(calls);
    }
  }

  private final Style style;
  private final ToolTalk talk;
  private final ApiStyle apiStyle;
  private final List<ToolTalk.Tool> tools;
  private final Map<String, ToolTalk.Tool> byName = new HashMap<>();
  private final Model model;
  private final Tools runner;
  private final Room room;
  private final Bounds bounds;
  private final Supplier<Instant> clock;

  AgentLoop(
      ApiStyle apiStyle,
      List<ToolTalk.Tool> tools,
      Model model,
      Tools runner,
      Room room,
      Bounds bounds,
      Supplier<Instant> clock)
      throws NodeError {
    this.apiStyle = apiStyle;
    this.style = Style.of(apiStyle);
    this.talk = ToolTalk.of(apiStyle);
    this.tools = List.copyOf(tools);
    for (ToolTalk.Tool t : tools) {
      byName.put(t.name(), t);
    }
    this.model = model;
    this.runner = runner;
    this.room = room;
    this.bounds = bounds;
    this.clock = clock;
  }

  /** The request body for a call, tools offered (without media markers resolved: for tests and stand-ins). */
  static ObjectNode body(ApiStyle s, Call call, List<ToolTalk.Tool> tools) throws NodeError {
    ObjectNode body = Style.of(s).body(call, new Body(List.of()), false);
    ToolTalk.of(s).offer(body, tools);
    Calls.merge(body, call.other());
    return body;
  }

  /**
   * Runs the rounds from {@code start} (its turns: the conversation so far and the prompt) and
   * {@code earlier}, the conversation so far as the {@code messages} a run gives (may be empty).
   */
  Result run(Call start, ArrayNode transcript) throws NodeError {
    Instant deadline = clock.get().plus(bounds.time());
    List<Call.Turn> turns = new ArrayList<>(start.turns());
    ArrayNode messages = transcript.deepCopy();
    List<Made> made = new ArrayList<>();
    try {
      return rounds(start, turns, messages, made, deadline);
    } finally {
      runner.ended();
    }
  }

  private Result rounds(Call start, List<Call.Turn> turns, ArrayNode messages, List<Made> made, Instant deadline)
      throws NodeError {
    long in = 0;
    long out = 0;
    for (int round = 1; ; round++) {
      if (!clock.get().isBefore(deadline)) {
        throw new Stopped(
            "The agent ran out of time (" + words(bounds.time()) + ") before round " + round, round - 1, made);
      }
      if (bounds.tokens() != null && in + out > bounds.tokens()) {
        throw new Stopped(
            "The agent used " + (in + out) + " tokens, over its budget of " + bounds.tokens() + ", in " + (round - 1)
                + (round == 2 ? " round" : " rounds"),
            round - 1,
            made);
      }
      // the results' memory passes from their own holds to the conversation's, with nothing made between
      runner.settled();
      room.need(memory(turns), size(turns));
      Call call = with(start, turns);
      JsonNode answer = model.ask(call, tools, Duration.between(clock.get(), deadline));
      Reply reply = style.parse(answer);
      in += reply.inputTokens() == null ? 0 : reply.inputTokens();
      out += reply.outputTokens() == null ? 0 : reply.outputTokens();
      List<ToolTalk.Use> uses = talk.uses(answer, round);
      if (uses.isEmpty()) {
        if (reply.refusal() != null) {
          throw new Stopped("The model refused: " + reply.refusal(), round, made);
        }
        messages.addObject().put("role", "assistant").put("content", reply.text() == null ? "" : reply.text());
        return new Result(reply, round, made, in, out, messages);
      }
      if (round >= bounds.rounds()) {
        throw new Stopped(
            "The agent used all " + bounds.rounds() + " rounds without an answer (it still asked for "
                + names(uses) + ")",
            round,
            made);
      }
      Call.Turn modelTurn = talk.modelTurn(answer);
      turns.add(modelTurn);
      messages.add(modelEntry(reply.text(), uses, modelTurn.raw()));
      List<ToolTalk.Outcome> outcomes = callTools(uses, round, deadline, made);
      turns.addAll(talk.resultTurns(outcomes));
      for (ToolTalk.Outcome o : outcomes) {
        messages.add(toolEntry(o));
      }
    }
  }

  /** Checks each call, hands the good ones to their tools, and gives every call its outcome, in order. */
  private List<ToolTalk.Outcome> callTools(List<ToolTalk.Use> uses, int round, Instant deadline, List<Made> made)
      throws NodeError {
    Map<ToolTalk.Use, ToolTalk.Outcome> outcomes = new IdentityHashMap<>();
    List<ToolTalk.Use> good = new ArrayList<>();
    for (int i = 0; i < uses.size(); i++) {
      ToolTalk.Use u = uses.get(i);
      String refused = refusal(u, i);
      if (refused != null) {
        outcomes.put(u, new ToolTalk.Outcome(u, refused, true));
      } else {
        good.add(u);
      }
    }
    Instant began = clock.get();
    if (!good.isEmpty()) {
      Duration left = Duration.between(began, deadline);
      for (ToolTalk.Outcome o : runner.run(good, left)) {
        outcomes.put(o.use(), o);
      }
    }
    long ms = Duration.between(began, clock.get()).toMillis();
    List<ToolTalk.Outcome> inOrder = new ArrayList<>();
    for (ToolTalk.Use u : uses) {
      ToolTalk.Outcome o = outcomes.get(u);
      if (o == null) {
        // the runner lost it: it may have run, so it is said so and not called again
        o = new ToolTalk.Outcome(u, u.name() + " may have been carried out; its result was lost", true);
      }
      inOrder.add(o);
      made.add(new Made(round, u.id(), u.name(), u.arguments(), o.text(), o.error(), good.contains(u) ? ms : 0));
    }
    return inOrder;
  }

  /** Why a call is not handed over, in words for the model; null if it is fine. */
  private String refusal(ToolTalk.Use u, int index) {
    if (index >= CALLS_PER_ROUND) {
      return "Not called: at most " + CALLS_PER_ROUND + " tool calls are taken in one round";
    }
    ToolTalk.Tool tool = byName.get(u.name());
    if (tool == null) {
      return "There is no tool named '" + u.name() + "'. The tools are: "
          + String.join(", ", tools.stream().map(ToolTalk.Tool::name).toList());
    }
    if (u.arguments() == null) {
      return "Not called: " + u.problem();
    }
    List<String> wrong = ToolArgs.check(tool.schema(), u.arguments());
    return wrong.isEmpty() ? null : "Not called: " + String.join(" ", wrong);
  }

  private ObjectNode modelEntry(String text, List<ToolTalk.Use> uses, JsonNode raw) {
    ObjectNode e = F.objectNode().put("role", "assistant").put("content", text == null ? "" : text);
    ArrayNode calls = e.putArray("toolCalls");
    for (ToolTalk.Use u : uses) {
      ObjectNode c = calls.addObject().put("id", u.id()).put("name", u.name());
      c.set("arguments", u.arguments() == null ? F.objectNode() : u.arguments());
    }
    e.put("style", apiStyle.id());
    e.set("native", raw);
    return e;
  }

  private static ObjectNode toolEntry(ToolTalk.Outcome o) {
    ObjectNode e = F.objectNode().put("role", "tool").put("toolCallId", o.use().id()).put("name", o.use().name());
    e.put("content", o.text());
    if (o.error()) {
      e.put("isError", true);
    }
    return e;
  }

  /**
   * The turns of a conversation given as an earlier run's {@code messages}: plain entries as text
   * turns; a model turn with tool calls as it came when it came from this API style (with its replay
   * data), else rebuilt; tool results grouped as the style sends them.
   */
  static List<Call.Turn> turns(ApiStyle s, JsonNode messages) throws NodeError {
    ToolTalk talk = ToolTalk.of(s);
    List<Call.Turn> turns = new ArrayList<>();
    List<ToolTalk.Outcome> results = new ArrayList<>();
    for (JsonNode m : messages) {
      String role = m.path("role").asString("");
      if (!role.equals("tool") && !results.isEmpty()) {
        turns.addAll(talk.resultTurns(results));
        results.clear();
      }
      switch (role) {
        case "user", "system" -> turns.add(new Call.Turn(role, content(m)));
        case "assistant" -> {
          JsonNode calls = m.path("toolCalls");
          if (!calls.isArray() || calls.isEmpty()) {
            turns.add(new Call.Turn("assistant", content(m)));
          } else if (s.id().equals(m.path("style").asString("")) && m.path("native").isObject()) {
            turns.add(Call.Turn.raw("assistant", m.get("native")));
          } else {
            List<ToolTalk.Use> uses = new ArrayList<>();
            for (JsonNode c : calls) {
              uses.add(ToolTalk.fromObject(c.path("id").asString(""), c.path("name").asString(""), c.get("arguments")));
            }
            turns.add(talk.modelTurn(content(m), uses));
          }
        }
        case "tool" -> {
          ToolTalk.Use u = new ToolTalk.Use(m.path("toolCallId").asString(""), m.path("name").asString(""), null, null);
          results.add(new ToolTalk.Outcome(u, content(m), m.path("isError").asBoolean(false)));
        }
        default -> throw new NodeError("A message has the role '" + role + "': use user, assistant, system or tool");
      }
    }
    if (!results.isEmpty()) {
      turns.addAll(talk.resultTurns(results));
    }
    return turns;
  }

  private static String content(JsonNode m) {
    JsonNode c = m.path("content");
    return c.isString() ? c.asString() : c.isMissingNode() || c.isNull() ? "" : c.toString();
  }

  private static Call with(Call c, List<Call.Turn> turns) {
    return new Call(
        c.model(), c.system(), List.copyOf(turns), c.temperature(), c.topP(), c.topK(), c.maxTokens(),
        c.tokenField(), c.stop(), c.seed(), c.format(), c.schema(), c.reasoning(), c.thinkingBudget(), c.other());
  }

  /** The conversation's working memory as it is held: text as text, a raw turn as a parsed tree. */
  static long memory(List<Call.Turn> turns) {
    long n = 0;
    for (Call.Turn t : turns) {
      n += t.raw() != null ? held(t.raw()) : com.modcron.node.MemoryEstimate.text(t.text().length());
    }
    return n;
  }

  /**
   * What a parsed turn takes in memory, by its shape: a string as the text it is, each container
   * and value with a little more. Not {@code jsonText} of its whole length (12 times, for trees of
   * small values): a tool turn is mostly one long string (4 MB of results were once
   * counted as 48 MiB), and walking it makes no copy of it, unlike counting its printed text.
   */
  static long held(JsonNode node) {
    if (node == null) {
      return 0;
    }
    if (node.isString()) {
      return com.modcron.node.MemoryEstimate.text(node.asString().length()) + 16;
    }
    if (node.isObject()) {
      long n = 64;
      for (var e : node.properties()) {
        n += com.modcron.node.MemoryEstimate.text(e.getKey().length()) + 32 + held(e.getValue());
      }
      return n;
    }
    if (node.isArray()) {
      long n = 64;
      for (JsonNode v : node) {
        n += 8 + held(v);
      }
      return n;
    }
    return 32;
  }

  /** The conversation's size in characters, roughly as it is sent (counted, not printed). */
  static long size(List<Call.Turn> turns) {
    long n = 0;
    for (Call.Turn t : turns) {
      n += t.raw() != null ? chars(t.raw()) : t.text().length();
    }
    return n;
  }

  private static long chars(JsonNode node) {
    if (node.isString()) {
      return node.asString().length() + 2;
    }
    if (node.isObject()) {
      long n = 2;
      for (var e : node.properties()) {
        n += e.getKey().length() + 4 + chars(e.getValue());
      }
      return n;
    }
    if (node.isArray()) {
      long n = 2;
      for (JsonNode v : node) {
        n += 1 + chars(v);
      }
      return n;
    }
    return node.toString().length();
  }

  private static String names(List<ToolTalk.Use> uses) {
    return String.join(", ", uses.stream().map(ToolTalk.Use::name).toList());
  }

  static String words(Duration d) {
    long s = d.toSeconds();
    return s % 60 == 0 && s >= 60 ? (s / 60) + " min" : s + " s";
  }
}
