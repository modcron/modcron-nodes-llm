// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.nodes.llm.provider.ApiStyle;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * How one API style offers tools to the model, reads the tool calls in its answer, and is sent the
 * tool results back: OpenAI chat completions, Anthropic Messages, Gemini generateContent and Bedrock
 * Converse, each as its API reference has it. The model's own turn is sent back as it came (its
 * text, Anthropic thinking blocks with their signatures, Gemini thought signatures, DeepSeek
 * reasoning): some providers refuse the next round without them.
 */
abstract class ToolTalk {
  static final JsonNodeFactory F = JsonNodeFactory.instance;
  static final JsonMapper JSON = JsonMapper.shared();

  /** A tool as the model is told of it: its name, what it does, and its arguments' JSON Schema. */
  record Tool(String name, String description, ObjectNode schema) {}

  /**
   * One tool call in the model's answer. {@code arguments} is null when the model's arguments could
   * not be read as a JSON object; {@code problem} then says why.
   */
  record Use(String id, String name, ObjectNode arguments, String problem) {}

  /** What a tool call gave back: its text for the model, and whether it is an error. */
  record Outcome(Use use, String text, boolean error) {}

  static ToolTalk of(ApiStyle s) {
    return switch (s) {
      case OPENAI -> new OpenAi();
      case ANTHROPIC -> new Anthropic();
      case GEMINI -> new Gemini();
      case BEDROCK -> new Bedrock();
      case ELEVENLABS -> throw new IllegalArgumentException("ElevenLabs has no chat models");
    };
  }

  /** Adds the tools to a request body. */
  abstract void offer(ObjectNode body, List<Tool> tools);

  /** The tool calls in an answer, in the model's order; empty when it answered. */
  abstract List<Use> uses(JsonNode answer, int round);

  /** The model's turn of an answer, to send back as it came. */
  abstract Call.Turn modelTurn(JsonNode answer);

  /** A model turn rebuilt from its text and tool calls (a conversation from another API style). */
  abstract Call.Turn modelTurn(String text, List<Use> uses);

  /** The turns that carry one round's results back to the model. */
  abstract List<Call.Turn> resultTurns(List<Outcome> outcomes);

  static ObjectNode object(JsonNode n) {
    return n instanceof ObjectNode o ? o : null;
  }

  static String errorText(Outcome o) {
    return o.error() ? "Error: " + o.text() : o.text();
  }

  /** Arguments given as JSON text (OpenAI): read, or the reason they cannot be. */
  static Use fromText(String id, String name, String text) {
    try {
      JsonNode n = JSON.readTree(text == null || text.isBlank() ? "{}" : text);
      if (n instanceof ObjectNode o) {
        return new Use(id, name, o, null);
      }
      return new Use(id, name, null, "The arguments are not a JSON object");
    } catch (RuntimeException e) {
      return new Use(id, name, null, "The arguments are not valid JSON");
    }
  }

  static Use fromObject(String id, String name, JsonNode args) {
    if (args == null || args.isMissingNode() || args.isNull()) {
      return new Use(id, name, F.objectNode(), null);
    }
    ObjectNode o = object(args);
    return o != null ? new Use(id, name, o, null) : new Use(id, name, null, "The arguments are not a JSON object");
  }

  // ---------------------------------------------------------------- OpenAI chat completions

  static final class OpenAi extends ToolTalk {
    @Override
    void offer(ObjectNode body, List<Tool> tools) {
      if (tools.isEmpty()) {
        return;
      }
      ArrayNode a = body.putArray("tools");
      for (Tool t : tools) {
        ObjectNode f = a.addObject().put("type", "function").putObject("function");
        f.put("name", t.name());
        f.put("description", t.description() == null ? "" : t.description());
        f.set("parameters", t.schema());
      }
    }

    @Override
    List<Use> uses(JsonNode answer, int round) {
      List<Use> uses = new ArrayList<>();
      for (JsonNode c : answer.path("choices").path(0).path("message").path("tool_calls")) {
        JsonNode f = c.path("function");
        uses.add(fromText(c.path("id").asString(""), f.path("name").asString(""), f.path("arguments").asString("")));
      }
      return uses;
    }

    @Override
    Call.Turn modelTurn(JsonNode answer) {
      JsonNode m = answer.path("choices").path(0).path("message");
      ObjectNode turn = F.objectNode().put("role", "assistant");
      turn.set("content", m.path("content").isString() ? m.get("content") : F.nullNode());
      if (m.path("tool_calls").isArray() && !m.path("tool_calls").isEmpty()) {
        turn.set("tool_calls", m.get("tool_calls").deepCopy());
      }
      // DeepSeek's thinking mode wants its reasoning sent back with a tool call
      if (m.path("reasoning_content").isString()) {
        turn.set("reasoning_content", m.get("reasoning_content"));
      }
      return Call.Turn.raw("assistant", turn);
    }

    @Override
    Call.Turn modelTurn(String text, List<Use> uses) {
      ObjectNode turn = F.objectNode().put("role", "assistant");
      if (text == null || text.isEmpty()) {
        turn.putNull("content");
      } else {
        turn.put("content", text);
      }
      if (!uses.isEmpty()) {
        ArrayNode calls = turn.putArray("tool_calls");
        for (Use u : uses) {
          ObjectNode c = calls.addObject().put("id", u.id()).put("type", "function");
          c.putObject("function")
              .put("name", u.name())
              .put("arguments", u.arguments() == null ? "{}" : u.arguments().toString());
        }
      }
      return Call.Turn.raw("assistant", turn);
    }

    @Override
    List<Call.Turn> resultTurns(List<Outcome> outcomes) {
      List<Call.Turn> turns = new ArrayList<>();
      for (Outcome o : outcomes) {
        ObjectNode m = F.objectNode().put("role", "tool").put("tool_call_id", o.use().id());
        m.put("content", errorText(o));
        turns.add(Call.Turn.raw("tool", m));
      }
      return turns;
    }
  }

  // ---------------------------------------------------------------- Anthropic Messages

  static final class Anthropic extends ToolTalk {
    @Override
    void offer(ObjectNode body, List<Tool> tools) {
      if (tools.isEmpty()) {
        return;
      }
      ArrayNode a = body.putArray("tools");
      for (Tool t : tools) {
        ObjectNode o = a.addObject().put("name", t.name());
        o.put("description", t.description() == null ? "" : t.description());
        o.set("input_schema", t.schema());
      }
    }

    @Override
    List<Use> uses(JsonNode answer, int round) {
      List<Use> uses = new ArrayList<>();
      for (JsonNode b : answer.path("content")) {
        if ("tool_use".equals(b.path("type").asString(""))) {
          uses.add(fromObject(b.path("id").asString(""), b.path("name").asString(""), b.get("input")));
        }
      }
      return uses;
    }

    @Override
    Call.Turn modelTurn(JsonNode answer) {
      ObjectNode turn = F.objectNode().put("role", "assistant");
      turn.set("content", answer.path("content").deepCopy());
      return Call.Turn.raw("assistant", turn);
    }

    @Override
    Call.Turn modelTurn(String text, List<Use> uses) {
      ObjectNode turn = F.objectNode().put("role", "assistant");
      ArrayNode content = turn.putArray("content");
      if (text != null && !text.isEmpty()) {
        content.addObject().put("type", "text").put("text", text);
      }
      for (Use u : uses) {
        ObjectNode b = content.addObject().put("type", "tool_use").put("id", u.id()).put("name", u.name());
        b.set("input", u.arguments() == null ? F.objectNode() : u.arguments());
      }
      return Call.Turn.raw("assistant", turn);
    }

    @Override
    List<Call.Turn> resultTurns(List<Outcome> outcomes) {
      ObjectNode m = F.objectNode().put("role", "user");
      ArrayNode content = m.putArray("content");
      for (Outcome o : outcomes) {
        ObjectNode b = content.addObject().put("type", "tool_result").put("tool_use_id", o.use().id());
        b.put("content", o.text());
        if (o.error()) {
          b.put("is_error", true);
        }
      }
      return List.of(Call.Turn.raw("user", m));
    }
  }

  // ---------------------------------------------------------------- Gemini generateContent

  static final class Gemini extends ToolTalk {
    @Override
    void offer(ObjectNode body, List<Tool> tools) {
      if (tools.isEmpty()) {
        return;
      }
      ArrayNode decl = body.putArray("tools").addObject().putArray("functionDeclarations");
      for (Tool t : tools) {
        ObjectNode o = decl.addObject().put("name", t.name());
        o.put("description", t.description() == null ? "" : t.description());
        // as JSON Schema (parametersJsonSchema), not Gemini's OpenAPI subset ('parameters'), which
        // takes no additionalProperties and no array of any items ('items': {})
        if (!t.schema().path("properties").isEmpty()) {
          o.set("parametersJsonSchema", t.schema());
        }
      }
    }

    @Override
    List<Use> uses(JsonNode answer, int round) {
      List<Use> uses = new ArrayList<>();
      int i = 0;
      for (JsonNode p : answer.path("candidates").path(0).path("content").path("parts")) {
        JsonNode fc = p.path("functionCall");
        if (!fc.isObject()) {
          continue;
        }
        i++;
        // older Gemini models give no id: one is made, never sent back as the model's own
        String id = fc.path("id").isString() ? fc.get("id").asString() : "call-" + round + "-" + i;
        uses.add(fromObject(id, fc.path("name").asString(""), fc.get("args")));
      }
      return uses;
    }

    @Override
    Call.Turn modelTurn(JsonNode answer) {
      JsonNode content = answer.path("candidates").path(0).path("content");
      ObjectNode turn = content.isObject() ? ((ObjectNode) content).deepCopy() : F.objectNode();
      turn.put("role", "model");
      return Call.Turn.raw("assistant", turn);
    }

    @Override
    Call.Turn modelTurn(String text, List<Use> uses) {
      ObjectNode turn = F.objectNode().put("role", "model");
      ArrayNode parts = turn.putArray("parts");
      if (text != null && !text.isEmpty()) {
        parts.addObject().put("text", text);
      }
      for (Use u : uses) {
        ObjectNode fc = parts.addObject().putObject("functionCall").put("name", u.name());
        fc.set("args", u.arguments() == null ? F.objectNode() : u.arguments());
      }
      return Call.Turn.raw("assistant", turn);
    }

    @Override
    List<Call.Turn> resultTurns(List<Outcome> outcomes) {
      ObjectNode m = F.objectNode().put("role", "user");
      ArrayNode parts = m.putArray("parts");
      for (Outcome o : outcomes) {
        ObjectNode fr = parts.addObject().putObject("functionResponse").put("name", o.use().name());
        if (!o.use().id().startsWith("call-")) {
          fr.put("id", o.use().id());
        }
        // the reference: "output" for the function's output, "error" for an error's details
        fr.putObject("response").put(o.error() ? "error" : "output", o.text());
      }
      return List.of(Call.Turn.raw("user", m));
    }
  }

  // ---------------------------------------------------------------- Bedrock Converse

  static final class Bedrock extends ToolTalk {
    @Override
    void offer(ObjectNode body, List<Tool> tools) {
      if (tools.isEmpty()) {
        return;
      }
      ArrayNode a = body.putObject("toolConfig").putArray("tools");
      for (Tool t : tools) {
        ObjectNode spec = a.addObject().putObject("toolSpec").put("name", t.name());
        spec.put("description", t.description() == null || t.description().isBlank() ? t.name() : t.description());
        spec.putObject("inputSchema").set("json", t.schema());
      }
    }

    @Override
    List<Use> uses(JsonNode answer, int round) {
      List<Use> uses = new ArrayList<>();
      for (JsonNode b : answer.path("output").path("message").path("content")) {
        JsonNode tu = b.path("toolUse");
        if (tu.isObject()) {
          uses.add(fromObject(tu.path("toolUseId").asString(""), tu.path("name").asString(""), tu.get("input")));
        }
      }
      return uses;
    }

    @Override
    Call.Turn modelTurn(JsonNode answer) {
      JsonNode m = answer.path("output").path("message");
      ObjectNode turn = F.objectNode().put("role", "assistant");
      turn.set("content", m.path("content").isArray() ? m.get("content").deepCopy() : F.arrayNode());
      return Call.Turn.raw("assistant", turn);
    }

    @Override
    Call.Turn modelTurn(String text, List<Use> uses) {
      ObjectNode turn = F.objectNode().put("role", "assistant");
      ArrayNode content = turn.putArray("content");
      if (text != null && !text.isEmpty()) {
        content.addObject().put("text", text);
      }
      for (Use u : uses) {
        ObjectNode tu = content.addObject().putObject("toolUse").put("toolUseId", u.id()).put("name", u.name());
        tu.set("input", u.arguments() == null ? F.objectNode() : u.arguments());
      }
      return Call.Turn.raw("assistant", turn);
    }

    @Override
    List<Call.Turn> resultTurns(List<Outcome> outcomes) {
      ObjectNode m = F.objectNode().put("role", "user");
      ArrayNode content = m.putArray("content");
      for (Outcome o : outcomes) {
        ObjectNode tr = content.addObject().putObject("toolResult").put("toolUseId", o.use().id());
        // a text block may not be empty; "status" is taken by some models only (Claude, Nova), so it
        // is sent for an error alone, and the error is also said in the text for the others
        tr.putArray("content").addObject().put("text", o.text().isEmpty() ? (o.error() ? "Error: (no words given)" : "(no result)") : errorText(o));
        if (o.error()) {
          tr.put("status", "error");
        }
      }
      return List.of(Call.Turn.raw("user", m));
    }
  }
}
