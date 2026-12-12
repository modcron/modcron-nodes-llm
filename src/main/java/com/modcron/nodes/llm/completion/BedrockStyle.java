// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static com.modcron.nodes.llm.completion.Style.number;
import static com.modcron.nodes.llm.completion.Style.text;

import com.modcron.node.NodeError;
import com.modcron.nodes.llm.provider.SigV4;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Amazon Bedrock's Converse API ({@code POST /model/{modelId}/converse}, streamed with {@code
 * /converse-stream}), as the Bedrock API reference has it.
 */
final class BedrockStyle implements Style {
  static final Set<String> EFFORTS = Set.of("low", "medium", "high", "xhigh", "max");
  static final Set<String> IMAGES = Set.of("png", "jpeg", "gif", "webp");

  @Override
  public String path(Call c, boolean stream) throws NodeError {
    if (c.model().contains("/")) {
      throw new NodeError(
          "The model '"
              + c.model()
              + "' has a / in it (an ARN): give the model id or the inference profile id instead,"
              + " for example us.anthropic.claude-sonnet-4-5-20250929-v1:0");
    }
    return "/model/" + SigV4.encode(c.model()) + (stream ? "/converse-stream" : "/converse");
  }

  @Override
  public ObjectNode body(Call c, Body media, boolean stream) throws NodeError {
    ObjectNode o = F.objectNode();
    StringBuilder system = new StringBuilder(c.system() == null ? "" : c.system());
    if (c.format() == Call.Format.JSON) {
      append(system, Style.jsonInstruction(c));
    }
    ArrayNode messages = F.arrayNode();
    int doc = 0;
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
      ArrayNode content = m.putArray("content");
      for (Call.Media x : t.media()) {
        if (x.isImage()) {
          if (!IMAGES.contains(x.shortType())) {
            throw new NodeError(
                "Bedrock takes png, jpeg, gif and webp images, not " + x.type() + " (" + x.name() + ")");
          }
          ObjectNode img = content.addObject().putObject("image").put("format", x.shortType());
          img.putObject("source").put("bytes", media.marker(x));
        } else {
          ObjectNode d =
              content
                  .addObject()
                  .putObject("document")
                  .put("format", "pdf")
                  .put("name", documentName(x.name(), ++doc));
          d.putObject("source").put("bytes", media.marker(x));
        }
      }
      if (!t.text().isEmpty() || t.media().isEmpty()) {
        content.addObject().put("text", t.text());
      }
    }
    o.set("messages", messages);
    if (!system.isEmpty()) {
      o.putArray("system").addObject().put("text", system.toString());
    }
    ObjectNode inference = F.objectNode();
    if (c.maxTokens() != null) {
      inference.put("maxTokens", c.maxTokens());
    }
    if (c.temperature() != null) {
      inference.put("temperature", c.temperature());
    }
    if (c.topP() != null) {
      inference.put("topP", c.topP());
    }
    if (!c.stop().isEmpty()) {
      ArrayNode stop = inference.putArray("stopSequences");
      c.stop().forEach(stop::add);
    }
    if (!inference.isEmpty()) {
      o.set("inferenceConfig", inference);
    }
    ObjectNode output = F.objectNode();
    if (c.reasoning() != null) {
      if (!EFFORTS.contains(c.reasoning())) {
        throw new NodeError(
            "Bedrock takes the reasoning effort low, medium, high, xhigh or max, not '"
                + c.reasoning()
                + "'");
      }
      output.put("effort", c.reasoning());
    }
    if (c.format() == Call.Format.SCHEMA) {
      ObjectNode js =
          output
              .putObject("textFormat")
              .put("type", "json_schema")
              .putObject("structure")
              .putObject("jsonSchema");
      js.put("name", "reply");
      js.put("schema", c.schema().toString()); // Bedrock takes the schema as a string
    }
    if (!output.isEmpty()) {
      o.set("outputConfig", output);
    }
    // Model-specific fields go in additionalModelRequestFields: top_k and a thinking budget, as
    // Anthropic's models on Bedrock take them.
    ObjectNode extra = F.objectNode();
    if (c.topK() != null) {
      extra.put("top_k", c.topK());
    }
    if (c.thinkingBudget() != null) {
      extra.putObject("thinking").put("type", "enabled").put("budget_tokens", c.thinkingBudget());
    }
    if (!extra.isEmpty()) {
      o.set("additionalModelRequestFields", extra);
    }
    return o;
  }

  /** Bedrock's rule for a document's name: letters, digits, spaces, hyphens, parentheses, brackets. */
  static String documentName(String name, int n) {
    String base = name == null ? "" : name.replaceAll("\\.[A-Za-z0-9]{1,5}$", "");
    String clean = base.replaceAll("[^A-Za-z0-9 ()\\[\\]-]", "-").replaceAll("\\s+", " ").strip();
    if (clean.isEmpty()) {
      clean = "document " + n;
    }
    return clean.length() > 200 ? clean.substring(0, 200) : clean;
  }

  private static void append(StringBuilder b, String s) {
    if (!b.isEmpty()) {
      b.append("\n\n");
    }
    b.append(s);
  }

  @Override
  public Reply parse(JsonNode a) throws NodeError {
    JsonNode content = a.path("output").path("message").path("content");
    if (!content.isArray()) {
      throw new NodeError("The answer has no output message");
    }
    StringBuilder text = new StringBuilder();
    StringBuilder thinking = new StringBuilder();
    for (JsonNode block : content) {
      if (block.path("text").isString()) {
        text.append(block.path("text").asString());
      }
      JsonNode r = block.path("reasoningContent").path("reasoningText").path("text");
      if (r.isString()) {
        thinking.append(r.asString());
      }
    }
    String stop = text(a.path("stopReason"));
    JsonNode usage = a.path("usage");
    return new Reply(
        text.toString(),
        thinking.isEmpty() ? null : thinking.toString(),
        refusal(stop),
        null,
        stop,
        "max_tokens".equals(stop),
        number(usage.path("inputTokens")),
        number(usage.path("outputTokens")),
        null,
        null);
  }

  private static String refusal(String stop) {
    if ("guardrail_intervened".equals(stop)) {
      return "A Bedrock guardrail stepped in";
    }
    if ("content_filtered".equals(stop)) {
      return "The reply was stopped by Bedrock's content filter";
    }
    return null;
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
      String stop;
      Long in;
      Long out;

      @Override
      public String event(String name, JsonNode d) throws NodeError {
        if (name == null) {
          return "";
        }
        switch (name) {
          case "contentBlockDelta" -> {
            JsonNode delta = d.path("delta");
            if (delta.path("text").isString()) {
              String piece = delta.path("text").asString();
              text.append(piece);
              return piece;
            }
            JsonNode r = delta.path("reasoningContent").path("text");
            if (r.isString()) {
              thinking.append(r.asString());
            }
          }
          case "messageStop" -> stop = text(d.path("stopReason"));
          case "metadata" -> {
            in = number(d.path("usage").path("inputTokens"));
            out = number(d.path("usage").path("outputTokens"));
          }
          default -> {
            if (name.endsWith("Exception")) {
              throw new NodeError(
                  "Bedrock reported " + name + " in the stream: " + d.path("message").asString("(no message)"));
            }
          }
        }
        return "";
      }

      @Override
      public Reply end() {
        return new Reply(
            text.toString(),
            thinking.isEmpty() ? null : thinking.toString(),
            refusal(stop),
            null,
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
