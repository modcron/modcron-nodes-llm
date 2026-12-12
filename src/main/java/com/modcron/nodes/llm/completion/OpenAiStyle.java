// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static com.modcron.nodes.llm.completion.Style.number;
import static com.modcron.nodes.llm.completion.Style.text;

import com.modcron.node.NodeError;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * OpenAI's chat completions ({@code POST /chat/completions}), as OpenAI's API reference has it, and
 * the servers that copy it.
 */
final class OpenAiStyle implements Style {
  @Override
  public String path(Call c, boolean stream) {
    return "/chat/completions";
  }

  @Override
  public ObjectNode body(Call c, Body media, boolean stream) {
    ObjectNode o = F.objectNode();
    o.put("model", c.model());
    ArrayNode messages = o.putArray("messages");
    if (c.system() != null) {
      messages.addObject().put("role", "system").put("content", c.system());
    }
    for (Call.Turn t : c.turns()) {
      if (t.raw() != null) {
        messages.add(t.raw());
        continue;
      }
      ObjectNode m = messages.addObject().put("role", t.role());
      if (t.media().isEmpty()) {
        m.put("content", t.text());
        continue;
      }
      ArrayNode parts = m.putArray("content");
      if (!t.text().isEmpty()) {
        parts.addObject().put("type", "text").put("text", t.text());
      }
      for (Call.Media x : t.media()) {
        String url = "data:" + x.type() + ";base64," + media.marker(x);
        if (x.isImage()) {
          parts.addObject().put("type", "image_url").putObject("image_url").put("url", url);
        } else {
          parts.addObject()
              .put("type", "file")
              .putObject("file")
              .put("filename", x.name())
              .put("file_data", url);
        }
      }
    }
    if (c.temperature() != null) {
      o.put("temperature", c.temperature());
    }
    if (c.topP() != null) {
      o.put("top_p", c.topP());
    }
    if (c.maxTokens() != null) {
      o.put(
          "max_completion_tokens".equals(c.tokenField()) ? "max_completion_tokens" : "max_tokens",
          c.maxTokens());
    }
    if (!c.stop().isEmpty()) {
      ArrayNode stop = o.putArray("stop");
      c.stop().forEach(stop::add);
    }
    if (c.seed() != null) {
      o.put("seed", c.seed());
    }
    switch (c.format()) {
      case JSON -> o.putObject("response_format").put("type", "json_object");
      case SCHEMA -> {
        ObjectNode js =
            o.putObject("response_format").put("type", "json_schema").putObject("json_schema");
        js.put("name", "reply");
        js.put("strict", true);
        js.set("schema", c.schema());
      }
      case TEXT -> {}
    }
    if (c.reasoning() != null) {
      o.put("reasoning_effort", c.reasoning());
    }
    if (stream) {
      o.put("stream", true);
      o.putObject("stream_options").put("include_usage", true);
    }
    return o;
  }

  @Override
  public Reply parse(JsonNode a) throws NodeError {
    JsonNode choice = a.path("choices").path(0);
    if (choice.isMissingNode()) {
      throw new NodeError("The answer has no choices");
    }
    JsonNode message = choice.path("message");
    String finish = text(choice.path("finish_reason"));
    JsonNode content = message.path("content");
    String refusal = text(message.path("refusal"));
    if (refusal == null && "content_filter".equals(finish)) {
      refusal = "The reply was stopped by the provider's content filter";
    }
    JsonNode usage = a.path("usage");
    return new Reply(
        content.isString() ? content.asString() : null,
        thinking(message),
        refusal,
        text(a.path("model")),
        finish,
        "length".equals(finish),
        number(usage.path("prompt_tokens")),
        number(usage.path("completion_tokens")),
        number(usage.path("completion_tokens_details").path("reasoning_tokens")),
        null);
  }

  /** Reasoning text, where a compatible server gives it (DeepSeek, OpenRouter, vLLM-style). */
  private static String thinking(JsonNode message) {
    String r = text(message.path("reasoning_content"));
    return r != null ? r : text(message.path("reasoning"));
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
      String finish;
      String refusal;
      Long in;
      Long out;
      Long reasoning;

      @Override
      public String event(String name, JsonNode d) throws NodeError {
        if (d.path("error").isObject()) {
          throw new NodeError(
              "The provider reported an error in the stream: "
                  + d.path("error").path("message").asString("(no message)"));
        }
        if (model == null) {
          model = text(d.path("model"));
        }
        JsonNode usage = d.path("usage");
        if (usage.isObject()) {
          in = number(usage.path("prompt_tokens"));
          out = number(usage.path("completion_tokens"));
          reasoning = number(usage.path("completion_tokens_details").path("reasoning_tokens"));
        }
        JsonNode choice = d.path("choices").path(0);
        if (choice.isMissingNode()) {
          return "";
        }
        String f = text(choice.path("finish_reason"));
        if (f != null) {
          finish = f;
        }
        JsonNode delta = choice.path("delta");
        String r = thinking(delta);
        if (r != null) {
          thinking.append(r);
        }
        String ref = text(delta.path("refusal"));
        if (ref != null) {
          refusal = refusal == null ? ref : refusal + ref;
        }
        String piece = text(delta.path("content"));
        if (piece == null) {
          return "";
        }
        text.append(piece);
        return piece;
      }

      @Override
      public Reply end() {
        String ref = refusal;
        if (ref == null && "content_filter".equals(finish)) {
          ref = "The reply was stopped by the provider's content filter";
        }
        return new Reply(
            text.toString(),
            thinking.isEmpty() ? null : thinking.toString(),
            ref,
            model,
            finish,
            "length".equals(finish),
            in,
            out,
            reasoning,
            null);
      }
    };
  }
}
