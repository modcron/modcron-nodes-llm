// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.Path;
import com.modcron.nodes.llm.provider.Preset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** A call built from the settings and the message, the Other parameters merged, the result. */
final class Calls {
  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  private Calls() {}

  static Call build(LlmCompletion.Config c, Message in, List<Call.Media> media, Preset preset)
      throws NodeError {
    try {
      String model = Path.render(c.model() == null ? "" : c.model(), in).strip();
      if (model.isEmpty()) {
        throw new NodeError("There is no model");
      }
      String system = blank(c.systemPrompt()) ? null : Path.render(c.systemPrompt(), in);
      List<Call.Turn> turns = new ArrayList<>();
      if (!blank(c.messagesPath())) {
        JsonNode list = Path.parse(c.messagesPath()).read(in);
        if (list == null || !list.isArray()) {
          throw new NodeError("There is no list of messages at " + c.messagesPath());
        }
        for (JsonNode m : list) {
          String role = m.path("role").asString("");
          if (!List.of("user", "assistant", "system").contains(role)) {
            throw new NodeError("A message has the role '" + role + "': use user, assistant or system");
          }
          JsonNode content = m.path("content");
          turns.add(new Call.Turn(role, content.isString() ? content.asString() : content.toString()));
        }
      }
      String user = blank(c.userPrompt()) ? null : Path.render(c.userPrompt(), in);
      if (user != null || !media.isEmpty()) {
        turns.add(new Call.Turn("user", user == null ? "" : user, List.copyOf(media)));
      }
      if (turns.stream().noneMatch(t -> !t.role().equals("system"))) {
        throw new NodeError("There is nothing to ask: set a user prompt or a list of messages");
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
          model,
          system,
          turns,
          c.temperature(),
          c.topP(),
          c.topK(),
          c.maxTokens(),
          tokenField(c.tokenField(), preset),
          Media.lines(c.stopSequences() == null ? "" : c.stopSequences()),
          c.seed(),
          format,
          format == Call.Format.TEXT ? null : c.jsonSchema(),
          blank(c.reasoning()) ? null : c.reasoning().strip().toLowerCase(Locale.ROOT),
          c.thinkingBudget(),
          other(c.otherParameters()));
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad prompt: " + e.getMessage(), e);
    }
  }

  static String tokenField(String setting, Preset preset) {
    if (setting != null && !setting.isBlank() && !setting.equals("auto")) {
      return setting;
    }
    return preset == Preset.OPENAI || preset == Preset.AZURE_OPENAI
        ? "max_completion_tokens"
        : "max_tokens";
  }

  /** Other parameters: an object, or nothing. */
  static ObjectNode other(JsonNode o) throws NodeError {
    if (o == null || o.isNull() || o.isMissingNode()) {
      return null;
    }
    if (!o.isObject()) {
      throw new NodeError(
          "Other parameters must be a JSON object, such as {\"presence_penalty\": 0.5}, not "
              + describe(o));
    }
    return (ObjectNode) o;
  }

  private static String describe(JsonNode o) {
    if (o.isArray()) {
      return "a list";
    }
    if (o.isString()) {
      return "a text";
    }
    if (o.isNumber()) {
      return "a number";
    }
    if (o.isBoolean()) {
      return "true or false";
    }
    return "this";
  }

  /** Merges {@code other} into {@code body}: an object into an object field by field, else replaced. */
  static void merge(ObjectNode body, ObjectNode other) {
    if (other == null) {
      return;
    }
    for (Map.Entry<String, JsonNode> e : other.properties()) {
      JsonNode now = body.get(e.getKey());
      if (now instanceof ObjectNode o && e.getValue() instanceof ObjectNode add) {
        merge(o, add);
      } else {
        body.set(e.getKey(), e.getValue().deepCopy());
      }
    }
  }

  /**
   * The message with a result whose reply text was not kept (it went out on the stream): the
   * model, stop reason and usage, and {@code note} in words; {@code content} is null.
   */
  static Message resultWithoutText(LlmCompletion.Config c, Message in, Reply reply, String note)
      throws NodeError {
    ObjectNode result = F.objectNode();
    result.putNull("content");
    result.put("textKept", false);
    result.put("note", note);
    result.put("model", reply.model());
    result.put("stopReason", reply.stopReason());
    ObjectNode usage = result.putObject("usage");
    if (reply.inputTokens() != null) {
      usage.put("inputTokens", reply.inputTokens());
    }
    if (reply.outputTokens() != null) {
      usage.put("outputTokens", reply.outputTokens());
    }
    if (reply.inputTokens() != null && reply.outputTokens() != null) {
      usage.put("totalTokens", reply.inputTokens() + reply.outputTokens());
    }
    String path = blank(c.resultPath()) ? "payload.reply" : c.resultPath();
    try {
      return Path.parse(path).write(in, result);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Cannot write the reply: " + e.getMessage(), e);
    }
  }

  /** The message with the result written at the result path. */
  static Message result(LlmCompletion.Config c, Message in, Reply reply, JsonNode raw)
      throws NodeError {
    if (reply.refusal() != null) {
      throw new NodeError("The model refused: " + reply.refusal());
    }
    if (reply.text() == null && reply.structured() == null) {
      throw new NodeError("The answer holds no text");
    }
    boolean json = c.replyFormat() != null && !c.replyFormat().equals("text");
    JsonNode content = F.stringNode(reply.text() == null ? "" : reply.text());
    if (json && reply.structured() != null && !reply.cutOff()) {
      content = reply.structured();
    } else if (json) {
      if (reply.cutOff()) {
        throw new NodeError(
            "The reply was cut off by the token limit (" + reply.stopReason() + "), so it is not complete JSON");
      }
      try {
        content = LlmCompletion.JSON.readTree(stripFence(reply.text()));
      } catch (RuntimeException e) {
        throw new NodeError("The reply is not valid JSON: " + e.getMessage(), e);
      }
    }
    ObjectNode result = F.objectNode();
    result.set("content", content);
    if (reply.thinking() != null) {
      result.put("thinking", reply.thinking());
    }
    result.put("model", reply.model());
    result.put("stopReason", reply.stopReason());
    ObjectNode usage = result.putObject("usage");
    if (reply.inputTokens() != null) {
      usage.put("inputTokens", reply.inputTokens());
    }
    if (reply.outputTokens() != null) {
      usage.put("outputTokens", reply.outputTokens());
    }
    if (reply.inputTokens() != null && reply.outputTokens() != null) {
      usage.put("totalTokens", reply.inputTokens() + reply.outputTokens());
    }
    if (reply.reasoningTokens() != null) {
      usage.put("reasoningTokens", reply.reasoningTokens());
    }
    if (Boolean.TRUE.equals(c.keepRaw()) && raw != null) {
      result.set("raw", raw);
    }
    String path = blank(c.resultPath()) ? "payload.reply" : c.resultPath();
    try {
      return Path.parse(path).write(in, result);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Cannot write the reply: " + e.getMessage(), e);
    }
  }

  /** Models sometimes wrap JSON in a code fence even when told not to. */
  static String stripFence(String s) {
    String t = s.strip();
    if (t.startsWith("```")) {
      int nl = t.indexOf('\n');
      int end = t.lastIndexOf("```");
      if (nl > 0 && end > nl) {
        return t.substring(nl + 1, end).strip();
      }
    }
    return t;
  }

  static boolean blank(String s) {
    return s == null || s.isBlank();
  }
}
