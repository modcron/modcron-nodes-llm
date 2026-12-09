// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static com.modcron.nodes.llm.completion.Calls.blank;

import com.modcron.node.Path;
import com.modcron.node.Problem;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** LLM Completion's settings checked before a deploy. */
final class Checks {
  private Checks() {}

  static final Set<String> EFFORTS = Set.of("none", "minimal", "low", "medium", "high", "xhigh", "max");

  static List<Problem> validate(LlmCompletion.Config c) {
    List<Problem> p = new ArrayList<>();
    if (blank(c.provider())) {
      p.add(Problem.error("provider", "Choose an LLM provider service."));
    }
    if (blank(c.model())) {
      p.add(Problem.error("model", "A model is required."));
    }
    if (blank(c.userPrompt()) && blank(c.messagesPath())) {
      p.add(Problem.error("userPrompt", "Set a user prompt or a messages path."));
    }
    if (!blank(c.messagesPath()) && !Path.isValid(c.messagesPath())) {
      p.add(Problem.error("messagesPath", "Not a valid path."));
    }
    if (c.attachments() != null && !Set.of("none", "all", "named").contains(c.attachments())) {
      p.add(Problem.error("attachments", "Attachments is none, all or named."));
    }
    if ("named".equals(c.attachments()) && blank(c.attachmentNames())) {
      p.add(Problem.error("attachmentNames", "Name the attachments to send."));
    }
    if (c.mediaLimitMb() != null && (c.mediaLimitMb() < 0 || c.mediaLimitMb() > 200)) {
      p.add(Problem.error("mediaLimitMb", "Largest attachments is 0 to 200 MB."));
    }
    if (c.temperature() != null && (c.temperature().isNaN() || c.temperature() < 0 || c.temperature() > 2)) {
      p.add(Problem.error("temperature", "Temperature is 0 to 2."));
    }
    if (c.topP() != null && (c.topP().isNaN() || c.topP() < 0 || c.topP() > 1)) {
      p.add(Problem.error("topP", "Top P is 0 to 1."));
    }
    if (c.topK() != null && c.topK() < 1) {
      p.add(Problem.error("topK", "Top K is at least 1."));
    }
    if (c.maxTokens() != null && c.maxTokens() < 1) {
      p.add(Problem.error("maxTokens", "Max tokens is at least 1."));
    }
    if (c.tokenField() != null
        && !Set.of("auto", "max_tokens", "max_completion_tokens").contains(c.tokenField())) {
      p.add(Problem.error("tokenField", "Token limit field is auto, max_tokens or max_completion_tokens."));
    }
    if (c.replyFormat() != null && !Set.of("text", "json", "json-schema").contains(c.replyFormat())) {
      p.add(Problem.error("replyFormat", "Reply format is text, json or json-schema."));
    }
    boolean schemaSet = c.jsonSchema() != null && !c.jsonSchema().isNull();
    if ("json-schema".equals(c.replyFormat()) && !schemaSet) {
      p.add(Problem.error("jsonSchema", "A json-schema reply needs a JSON Schema."));
    }
    if (schemaSet && !c.jsonSchema().isObject()) {
      p.add(Problem.error("jsonSchema", "A JSON Schema is an object."));
    }
    if (!blank(c.reasoning()) && !EFFORTS.contains(c.reasoning().strip())) {
      p.add(
          Problem.warning(
              "reasoning",
              "'" + c.reasoning() + "' is none of none, minimal, low, medium, high, xhigh and max: it is sent as it is."));
    }
    if (c.thinkingBudget() != null && c.thinkingBudget() < 0) {
      p.add(Problem.error("thinkingBudget", "The thinking budget is 0 or more."));
    }
    if (c.thinkingBudget() != null && c.maxTokens() != null && c.thinkingBudget() >= c.maxTokens()) {
      p.add(
          Problem.warning(
              "thinkingBudget", "Anthropic wants the thinking budget below Max tokens."));
    }
    if (c.otherParameters() != null && !c.otherParameters().isNull() && !c.otherParameters().isObject()) {
      p.add(Problem.error("otherParameters", "Other parameters must be a JSON object, such as {\"presence_penalty\": 0.5}."));
    }
    if (c.timeoutSeconds() != null && c.timeoutSeconds() < 1) {
      p.add(Problem.error("timeoutSeconds", "The time limit is at least 1 second."));
    }
    if (!blank(c.resultPath())) {
      if (!Path.isValid(c.resultPath())) {
        p.add(Problem.error("resultPath", "Not a valid path."));
      } else if (!Path.parse(c.resultPath()).root().equals("payload")) {
        p.add(Problem.error("resultPath", "The result can only be written under payload."));
      }
    }
    return p;
  }
}
