// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static com.modcron.nodes.llm.completion.Style.number;
import static com.modcron.nodes.llm.completion.Style.text;

import com.modcron.node.NodeError;
import java.util.Locale;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Google's Gemini API ({@code POST /models/{model}:generateContent}, streamed with {@code
 * :streamGenerateContent?alt=sse}), as its API reference has it.
 */
final class GeminiStyle implements Style {
  static final Set<String> LEVELS = Set.of("minimal", "low", "medium", "high");

  /** The finish reasons that mean the reply was withheld. */
  static final Set<String> WITHHELD =
      Set.of("SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY");

  @Override
  public String path(Call c, boolean stream) throws NodeError {
    String m = c.model().startsWith("models/") ? c.model().substring(7) : c.model();
    if (!m.matches("[A-Za-z0-9._-]+")) {
      throw new NodeError("The model '" + c.model() + "' is not a Gemini model name");
    }
    return "/models/" + m + (stream ? ":streamGenerateContent?alt=sse" : ":generateContent");
  }

  @Override
  public ObjectNode body(Call c, Body media, boolean stream) throws NodeError {
    ObjectNode o = F.objectNode();
    StringBuilder system = new StringBuilder(c.system() == null ? "" : c.system());
    ArrayNode contents = o.putArray("contents");
    for (Call.Turn t : c.turns()) {
      if (t.raw() != null) {
        contents.add(t.raw());
        continue;
      }
      if (t.role().equals("system")) {
        if (!system.isEmpty()) {
          system.append("\n\n");
        }
        system.append(t.text());
        continue;
      }
      ObjectNode m = contents.addObject().put("role", t.role().equals("assistant") ? "model" : "user");
      ArrayNode parts = m.putArray("parts");
      for (Call.Media x : t.media()) {
        parts.addObject().putObject("inlineData").put("mimeType", x.type()).put("data", media.marker(x));
      }
      if (!t.text().isEmpty() || t.media().isEmpty()) {
        parts.addObject().put("text", t.text());
      }
    }
    if (!system.isEmpty()) {
      o.putObject("systemInstruction").putArray("parts").addObject().put("text", system.toString());
    }
    ObjectNode g = F.objectNode();
    if (c.temperature() != null) {
      g.put("temperature", c.temperature());
    }
    if (c.topP() != null) {
      g.put("topP", c.topP());
    }
    if (c.topK() != null) {
      g.put("topK", c.topK());
    }
    if (c.maxTokens() != null) {
      g.put("maxOutputTokens", c.maxTokens());
    }
    if (!c.stop().isEmpty()) {
      ArrayNode stop = g.putArray("stopSequences");
      c.stop().forEach(stop::add);
    }
    if (c.seed() != null) {
      g.put("seed", c.seed());
    }
    if (c.format() != Call.Format.TEXT) {
      g.put("responseMimeType", "application/json");
      if (c.format() == Call.Format.SCHEMA) {
        g.set("responseJsonSchema", c.schema());
      }
    }
    ObjectNode thinking = F.objectNode();
    if (c.reasoning() != null) {
      if ("none".equals(c.reasoning())) {
        thinking.put("thinkingBudget", 0);
      } else if (LEVELS.contains(c.reasoning())) {
        thinking.put("thinkingLevel", c.reasoning().toUpperCase(Locale.ROOT));
      } else {
        throw new NodeError(
            "Gemini takes the reasoning effort none, minimal, low, medium or high, not '"
                + c.reasoning()
                + "'");
      }
    }
    if (c.thinkingBudget() != null) {
      thinking.put("thinkingBudget", c.thinkingBudget());
    }
    if (!thinking.isEmpty()) {
      thinking.put("includeThoughts", true);
      g.set("thinkingConfig", thinking);
    }
    if (!g.isEmpty()) {
      o.set("generationConfig", g);
    }
    return o;
  }

  @Override
  public Reply parse(JsonNode a) throws NodeError {
    Part p = new Part();
    p.add(a);
    if (p.blocked == null && !a.path("candidates").path(0).isObject()) {
      throw new NodeError("The answer has no candidates");
    }
    return p.reply();
  }

  /** A reply put together from one answer, or from the chunks of a streamed one. */
  private static final class Part {
    final Collected text = new Collected();
    final Collected thinking = new Collected();
    String model;
    String finish;
    String blocked;
    Long in;
    Long out;
    Long thoughts;

    /** Adds one answer or chunk; returns the text it adds. */
    String add(JsonNode a) {
      String block = text(a.path("promptFeedback").path("blockReason"));
      if (block != null) {
        blocked = "The prompt was blocked (" + block + ")";
      }
      String mv = text(a.path("modelVersion"));
      if (mv != null) {
        model = mv;
      }
      JsonNode u = a.path("usageMetadata");
      if (u.isObject()) {
        in = number(u.path("promptTokenCount"));
        out = number(u.path("candidatesTokenCount"));
        thoughts = number(u.path("thoughtsTokenCount"));
      }
      JsonNode cand = a.path("candidates").path(0);
      String f = text(cand.path("finishReason"));
      if (f != null) {
        finish = f;
      }
      StringBuilder added = new StringBuilder();
      for (JsonNode part : cand.path("content").path("parts")) {
        if (!part.path("text").isString()) {
          continue;
        }
        if (part.path("thought").asBoolean(false)) {
          thinking.append(part.path("text").asString());
        } else {
          added.append(part.path("text").asString());
        }
      }
      text.append(added);
      return added.toString();
    }

    Reply reply() {
      String refusal = blocked;
      if (refusal == null && finish != null && WITHHELD.contains(finish)) {
        refusal = "The reply was withheld by the provider (" + finish + ")";
      }
      Long outAll = out == null ? null : out + (thoughts == null ? 0 : thoughts);
      return new Reply(
          text.toString(),
          thinking.isEmpty() ? null : thinking.toString(),
          refusal,
          model,
          finish,
          "MAX_TOKENS".equals(finish),
          in,
          outAll,
          thoughts,
          null);
    }
  }

  @Override
  public StreamReader streamReader() {
    return new StreamReader() {
      final Part p = new Part();

      @Override
      public String event(String name, JsonNode d) throws NodeError {
        if (d.path("error").isObject()) {
          throw new NodeError(
              "The provider reported an error in the stream: "
                  + d.path("error").path("message").asString("(no message)"));
        }
        return p.add(d);
      }

      @Override
      public void stopCollecting() {
        p.text.stop();
        p.thinking.stop();
      }

      @Override
      public Reply end() {
        return p.reply();
      }
    };
  }
}
