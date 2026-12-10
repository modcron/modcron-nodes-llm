// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.node.NodeError;
import com.modcron.nodes.llm.provider.ApiStyle;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** One API style: how a call is written, and how its answer (whole or streamed) is read. */
interface Style {
  JsonNodeFactory F = JsonNodeFactory.instance;

  /** The path under the provider's base address. */
  String path(Call c, boolean stream) throws NodeError;

  /** The request body, with a {@link Body} marker where each medium's base64 goes. */
  ObjectNode body(Call c, Body media, boolean stream) throws NodeError;

  /** Reads a whole answer. */
  Reply parse(JsonNode answer) throws NodeError;

  /** A reader for one streamed answer. */
  StreamReader streamReader();

  /** Reads a streamed answer event by event, and puts the whole reply together. */
  interface StreamReader {
    /**
     * One event: its name (the SSE event field, or Bedrock's event type; null if none) and its
     * data. Returns the text it adds to the reply, empty for none.
     *
     * @throws NodeError when the provider reports an error in the stream
     */
    String event(String name, JsonNode data) throws NodeError;

    /** The whole reply, once the stream has ended. */
    Reply end() throws NodeError;

    /**
     * Stops putting the reply's text and reasoning together (and lets go of them): the stream has
     * carried them. The reply at the end has the rest (model, stop reason, usage).
     */
    void stopCollecting();
  }

  static Style of(ApiStyle s) throws NodeError {
    return switch (s) {
      case OPENAI -> new OpenAiStyle();
      case ANTHROPIC -> new AnthropicStyle();
      case GEMINI -> new GeminiStyle();
      case BEDROCK -> new BedrockStyle();
      case ELEVENLABS ->
          throw new NodeError(
              "ElevenLabs offers speech only, no chat models: choose another LLM provider service");
    };
  }

  /** The instruction added to the system prompt where a style has no JSON mode of its own. */
  static String jsonInstruction(Call c) {
    String s = "Reply with a single JSON value and nothing else: no explanation, no code fence.";
    if (c.schema() != null && c.schema().isObject()) {
      s += " It must follow this JSON Schema: " + c.schema();
    }
    return s;
  }

  static String text(JsonNode n) {
    return n == null || !n.isString() ? null : n.asString();
  }

  static Long number(JsonNode n) {
    return n != null && n.isNumber() ? n.asLong() : null;
  }
}
