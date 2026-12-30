// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The node type {@code llm} as the standard nodes saved it, kept so that flows saved before the
 * LLM node moved here load and run as they are: the same id and the same fields, read as they
 * were saved, running as {@link LlmCompletion} against an {@link LlmEndpointOld} service.
 */
@NodeType(
    id = "llm",
    name = "LLM (before 0.5)",
    category = "ai",
    icon = "sparkles",
    simulateSafe = false,
    palette = false,
    replacedBy = "llm-completion",
    description =
        "Kept so flows made before the LLM plugin keep running; use LLM Completion for new flows."
            + " It works as LLM Completion with the settings the standard nodes' LLM node saved"
            + " (before standard nodes 0.5). What differs"
            + " from the standard node: a call is not repeated after a 5xx status or a time-out"
            + " (it may have reached the provider; a 429 is still waited out and repeated), so"
            + " 'Retries' is kept but no longer used; the result also has 'thinking' where the"
            + " provider returns it. The call really happens, and may cost money, even when"
            + " simulated, so this node is not safe to simulate.")
public class LlmOld implements ProcessNode<LlmOld.Config> {

  public record Config(
      @Field(
              label = "Endpoint",
              kind = FieldKind.SERVICE,
              serviceType = "llm-endpoint",
              help = "The LLM endpoint service to use: the API style, address and key, kept once and shared.")
          String endpoint,
      @Field(
              label = "Model",
              kind = FieldKind.TEXT,
              required = true,
              templates = true,
              help = "The model name as the provider knows it. May use {{path}}.")
          String model,
      @Field(
              label = "System prompt",
              kind = FieldKind.MULTILINE,
              templates = true,
              help = "Instructions for the model. May use {{path}}. Leave empty for none.")
          String systemPrompt,
      @Field(
              label = "User prompt",
              kind = FieldKind.MULTILINE,
              templates = true,
              help = "What to ask. May use {{path}}, for example Summarise: {{payload.text}}. Sent as the last user message.")
          String userPrompt,
      @Field(
              label = "Messages path",
              kind = FieldKind.PATH,
              help =
                  "Optional. A path to a list of {role, content} entries (role user, assistant or"
                      + " system) for a conversation. They are sent before the user prompt.")
          String messagesPath,
      @Field(
              label = "Temperature",
              kind = FieldKind.NUMBER,
              help = "Randomness, 0 to 2 (the claude style: 0 to 1). Leave empty for the default.")
          Double temperature,
      @Field(
              label = "Max tokens",
              kind = FieldKind.NUMBER,
              help =
                  "The most tokens the reply may have. Leave empty for the provider's default"
                      + " (the claude style needs one, and uses 1024).")
          Integer maxTokens,
      @Field(
              label = "JSON output",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help =
                  "Ask for a JSON reply and parse it into 'content'. A reply that is not JSON goes"
                      + " to the error output. With a JSON Schema the model is told to follow it.")
          Boolean jsonOutput,
      @Field(
              label = "JSON schema",
              kind = FieldKind.JSON,
              showWhen = "jsonOutput=true",
              help = "Optional. A JSON Schema the reply must follow.")
          JsonNode jsonSchema,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload.reply\"",
              help = "Where the result object (content, model, stopReason, usage) is written. Must be under payload.")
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
              defaultValue = "60",
              help = "How long to wait for each call, including reading the answer.")
          Integer timeoutSeconds,
      @Field(
              label = "Retries",
              kind = FieldKind.NUMBER,
              defaultValue = "2",
              help =
                  "Kept from the standard node and no longer used: a 429 is waited out and"
                      + " repeated; a 5xx or a time-out is not repeated, since the call may have"
                      + " reached the provider.")
          Integer retries,
      @Field(
              label = "Token limit field",
              kind = FieldKind.SELECT,
              options = {"max_tokens", "max_completion_tokens"},
              defaultValue = "\"max_tokens\"",
              help =
                  "Only for the openai style: the name of the field that carries 'Max tokens'."
                      + " max_completion_tokens for OpenAI's newer (reasoning) models.")
          String tokenField) {}

  /** The old claude style's token limit when none was set. */
  static final int CLAUDE_MAX_TOKENS = 1024;

  /** The old names of the new settings that differ, for problems found on the new ones. */
  static final Map<String, String> OLD_FIELD =
      Map.of("provider", "endpoint", "replyFormat", "jsonOutput");

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    LlmEndpointOld service = host.service(c.endpoint() == null ? "" : c.endpoint().strip(), LlmEndpointOld.class);
    boolean claude = service != null && service.isClaude();
    return LlmCompletion.complete(asCompletion(c, claude), in, host, LlmEndpointOld.endpoint(host, c.endpoint()));
  }

  /**
   * The same settings as LLM Completion's: JSON output becomes the reply format; the claude style
   * keeps its token default and gets the temperature it was given.
   */
  static LlmCompletion.Config asCompletion(Config c, boolean claude) {
    String format = Boolean.TRUE.equals(c.jsonOutput()) ? (c.jsonSchema() != null && !c.jsonSchema().isNull() ? "json-schema" : "json") : "text";
    Integer maxTokens = c.maxTokens() == null && claude ? Integer.valueOf(CLAUDE_MAX_TOKENS) : c.maxTokens();
    ObjectNode other = null;
    if (claude && c.temperature() != null) {
      other = JsonNodeFactory.instance.objectNode().put("temperature", c.temperature());
    }
    return new LlmCompletion.Config(
        c.endpoint(),
        c.model(),
        c.systemPrompt(),
        c.userPrompt(),
        c.messagesPath(),
        "none",
        null,
        false,
        null,
        null,
        c.temperature(),
        null,
        null,
        maxTokens,
        c.tokenField() == null || c.tokenField().isBlank() ? "max_tokens" : c.tokenField(),
        null,
        null,
        format,
        "json-schema".equals(format) ? c.jsonSchema() : null,
        null,
        null,
        other,
        c.resultPath() == null || c.resultPath().isBlank() ? "payload.reply" : c.resultPath(),
        c.keepRaw(),
        c.timeoutSeconds() == null ? 60 : c.timeoutSeconds(),
        "message",
        null);
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> out = new ArrayList<>();
    if (c.endpoint() == null || c.endpoint().isBlank()) {
      out.add(Problem.error("endpoint", "Choose an LLM endpoint service."));
    }
    for (Problem p : Checks.validate(asCompletion(c, false))) {
      String old = p.field() == null ? null : OLD_FIELD.getOrDefault(p.field(), p.field());
      out.add(new Problem(p.severity(), old, p.message(), p.line(), p.column()));
    }
    if (c.retries() != null && (c.retries() < 0 || c.retries() > 10)) {
      out.add(Problem.error("retries", "Retries is 0 to 10."));
    }
    return out;
  }
}
