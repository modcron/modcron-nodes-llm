// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static com.modcron.nodes.llm.completion.Style.number;
import static com.modcron.nodes.llm.completion.Style.text;

import com.modcron.node.NodeError;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Anthropic's Messages API ({@code POST /messages}), as its API reference has it. */
final class AnthropicStyle implements Style {
  /** The reply's length when none is set: Anthropic needs one. */
  static final int DEFAULT_MAX_TOKENS = 4096;

  static final Set<String> EFFORTS = Set.of("low", "medium", "high", "xhigh", "max");

  @Override
  public String path(Call c, boolean stream) {
    return "/messages";
  }

  @Override
  public ObjectNode body(Call c, Body media, boolean stream) throws NodeError {
    ObjectNode o = F.objectNode();
    o.put("model", c.model());
    int max =
        c.maxTokens() != null
            ? c.maxTokens()
            : DEFAULT_MAX_TOKENS + (c.thinkingBudget() == null ? 0 : c.thinkingBudget());
    o.put("max_tokens", max);
    StringBuilder system = new StringBuilder(c.system() == null ? "" : c.system());
    if (c.format() == Call.Format.JSON) {
      append(system, Style.jsonInstruction(c));
    }
    ArrayNode messages = F.arrayNode();
    for (Call.Turn t : c.turns()) {
      if (t.raw() != null) {
        messages.add(t.raw());
        continue;
      }
      if (t.role().equals("system")) {
        append(system, t.text());
        continue;
      }
      ObjectNode m = messages.addObject().put("role", t.role());
      if (t.media().isEmpty()) {
        m.put("content", t.text());
        continue;
      }
      ArrayNode blocks = m.putArray("content");
      for (Call.Media x : t.media()) {
        ObjectNode block = blocks.addObject().put("type", x.isImage() ? "image" : "document");
        block
            .putObject("source")
            .put("type", "base64")
            .put("media_type", x.type())
            .put("data", media.marker(x));
      }
      if (!t.text().isEmpty()) {
        blocks.addObject().put("type", "text").put("text", t.text());
      }
    }
    if (!system.isEmpty()) {
      o.put("system", system.toString());
    }
    o.set("messages", messages);
    if (!c.stop().isEmpty()) {
      ArrayNode stop = o.putArray("stop_sequences");
      c.stop().forEach(stop::add);
    }
    if (c.thinkingBudget() != null) {
      o.putObject("thinking").put("type", "enabled").put("budget_tokens", c.thinkingBudget());
    } else if ("none".equals(c.reasoning())) {
      o.putObject("thinking").put("type", "disabled");
    }
    ObjectNode outputConfig = F.objectNode();
    if (c.reasoning() != null && !"none".equals(c.reasoning())) {
      if (!EFFORTS.contains(c.reasoning())) {
        throw new NodeError(
            "Anthropic takes the reasoning effort low, medium, high, xhigh or max, not '"
                + c.reasoning()
                + "'");
      }
      outputConfig.put("effort", c.reasoning());
    }
    if (c.format() == Call.Format.SCHEMA) {
      outputConfig.putObject("format").put("type", "json_schema").set("schema", c.schema());
    }
    if (!outputConfig.isEmpty()) {
      o.set("output_config", outputConfig);
    }
    // Anthropic's current reference has no temperature, top_p or top_k: they are left out (the
    // node warns), and Other parameters can still send them to a model that takes them.
    if (stream) {
      o.put("stream", true);
    }
    return o;
  }

  private static void append(StringBuilder b, String s) {
    if (!b.isEmpty()) {
      b.append("\n\n");
    }
    b.append(s);
  }

  @Override
  public Reply parse(JsonNode a) throws NodeError {
    JsonNode content = a.path("content");
    if (!content.isArray()) {
      throw new NodeError("The answer has no content");
    }
    StringBuilder text = new StringBuilder();
    StringBuilder thinking = new StringBuilder();
    for (JsonNode block : content) {
      String type = text(block.path("type"));
      if ("text".equals(type)) {
        text.append(block.path("text").asString(""));
      } else if ("thinking".equals(type)) {
        thinking.append(block.path("thinking").asString(""));
      }
    }
    String stop = text(a.path("stop_reason"));
    JsonNode usage = a.path("usage");
    return new Reply(
        text.toString(),
        thinking.isEmpty() ? null : thinking.toString(),
        refusal(stop, a.path("stop_details")),
        text(a.path("model")),
        stop,
        "max_tokens".equals(stop),
        number(usage.path("input_tokens")),
        number(usage.path("output_tokens")),
        null,
        null);
  }

  private static String refusal(String stop, JsonNode details) {
    if (!"refusal".equals(stop)) {
      return null;
    }
    String why = text(details.path("explanation"));
    return why == null ? "The model refused to answer" : why;
  }

  @Override
  public StreamReader streamReader() {
    return new StreamReader() {
      final Collected text = new Collected();
      final Collected thinking = new Collected();

      @Override
      public void stopCollecting() {
        text.stop();
        thinking.stop();
      }
      String model;
      String stop;
      JsonNode stopDetails = F.missingNode();
      Long in;
      Long out;

      @Override
      public String event(String name, JsonNode d) throws NodeError {
        String type = name != null ? name : text(d.path("type"));
        if (type == null) {
          return "";
        }
        switch (type) {
          case "error" ->
              throw new NodeError(
                  "The provider reported an error in the stream: "
                      + d.path("error").path("message").asString("(no message)"));
          case "message_start" -> {
            JsonNode m = d.path("message");
            model = text(m.path("model"));
            in = number(m.path("usage").path("input_tokens"));
            Long o = number(m.path("usage").path("output_tokens"));
            if (o != null) {
              out = o;
            }
          }
          case "content_block_delta" -> {
            JsonNode delta = d.path("delta");
            String dt = text(delta.path("type"));
            if ("text_delta".equals(dt)) {
              String piece = delta.path("text").asString("");
              text.append(piece);
              return piece;
            }
            if ("thinking_delta".equals(dt)) {
              thinking.append(delta.path("thinking").asString(""));
            }
          }
          case "message_delta" -> {
            String s = text(d.path("delta").path("stop_reason"));
            if (s != null) {
              stop = s;
            }
            if (d.path("delta").path("stop_details").isObject()) {
              stopDetails = d.path("delta").path("stop_details");
            }
            Long o = number(d.path("usage").path("output_tokens"));
            if (o != null) {
              out = o;
            }
            Long i = number(d.path("usage").path("input_tokens"));
            if (i != null) {
              in = i;
            }
          }
          default -> {}
        }
        return "";
      }

      @Override
      public Reply end() {
        return new Reply(
            text.toString(),
            thinking.isEmpty() ? null : thinking.toString(),
            refusal(stop, stopDetails),
            model,
            stop,
            "max_tokens".equals(stop),
            in,
            out,
            null,
            null);
      }
    };
  }
}
