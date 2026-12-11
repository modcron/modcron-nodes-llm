// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.ServiceType;
import tools.jackson.databind.JsonNode;

/**
 * The service type {@code llm-provider}: one AI provider's API, its address and its key, kept once
 * and shared by LLM Completion and the speech nodes. Nodes hold no key.
 */
@ServiceType(
    id = "llm-provider",
    name = "LLM provider",
    icon = "sparkles",
    description =
        "An AI provider's API: OpenAI or any OpenAI-compatible server (Azure OpenAI, Mistral, Groq,"
            + " OpenRouter, DeepSeek, xAI, Ollama, LM Studio, vLLM, LiteLLM...), Anthropic, Google Gemini,"
            + " AWS Bedrock or ElevenLabs. Choose a preset to fill in the address and the way the key"
            + " is sent. This service replaces the standard nodes' LLM endpoint service (services saved"
            + " as that kind keep working as 'LLM endpoint (before 0.5)').")
public record LlmProvider(
    @Field(
            label = "Provider",
            kind = FieldKind.SELECT,
            options = {
              "openai",
              "azure-openai",
              "anthropic",
              "gemini",
              "bedrock",
              "mistral",
              "groq",
              "openrouter",
              "deepseek",
              "xai",
              "ollama",
              "lm-studio",
              "vllm",
              "elevenlabs",
              "custom"
            },
            defaultValue = "\"openai\"",
            help =
                "A known provider fills in the API style, the address and how the key is sent."
                    + " 'custom' for any other server: set the API style and the base URL yourself"
                    + " (an OpenAI-compatible server such as LiteLLM is 'custom' with the"
                    + " openai style).")
        String preset,
    @Field(
            label = "API style",
            kind = FieldKind.SELECT,
            options = {"openai", "anthropic", "gemini", "bedrock", "elevenlabs"},
            defaultValue = "\"openai\"",
            showWhen = "preset=custom",
            help =
                "Only for 'custom': the shape of the server's API. openai: POST"
                    + " {base}/chat/completions with a Bearer key. anthropic: POST {base}/messages"
                    + " with x-api-key. gemini: POST {base}/models/{model}:generateContent with"
                    + " x-goog-api-key. bedrock: the Converse API, signed with AWS keys."
                    + " elevenlabs: speech only, with xi-api-key.")
        String style,
    @Field(
            label = "Base URL",
            kind = FieldKind.TEXT,
            help =
                "The API's address up to and including its version part, for example"
                    + " https://api.openai.com/v1 or http://localhost:4000/v1. Leave empty for the"
                    + " preset's own. Azure OpenAI: https://YOUR-RESOURCE.openai.azure.com/openai/v1."
                    + " ElevenLabs: https://api.elevenlabs.io, or a residency address such as"
                    + " https://api.eu.residency.elevenlabs.io. An openai or anthropic address with no"
                    + " path at all gets /v1 added.")
        String baseUrl,
    @Field(
            label = "API key",
            kind = FieldKind.SECRET,
            help =
                "The API key. Kept in the server's encrypted secrets file, never in the configuration, never"
                    + " in a log line or an error. May be empty for a local server that wants none. For"
                    + " AWS Bedrock, a Bedrock API key is sent as a Bearer token; leave it empty to"
                    + " sign with the AWS access keys below instead.")
        String apiKey,
    @Field(
            label = "AWS region",
            kind = FieldKind.TEXT,
            showWhen = "preset=bedrock",
            help = "For AWS Bedrock: the region the models run in, for example us-east-1.")
        String awsRegion,
    @Field(
            label = "AWS access key id",
            kind = FieldKind.SECRET,
            showWhen = "preset=bedrock",
            help = "For AWS Bedrock without an API key: the access key id (AKIA... or ASIA...).")
        String awsAccessKeyId,
    @Field(
            label = "AWS secret access key",
            kind = FieldKind.SECRET,
            showWhen = "preset=bedrock",
            help = "For AWS Bedrock without an API key: the secret access key.")
        String awsSecretAccessKey,
    @Field(
            label = "AWS session token",
            kind = FieldKind.SECRET,
            showWhen = "preset=bedrock",
            help = "Only for temporary credentials (an ASIA... key id): the session token.")
        String awsSessionToken,
    @Field(
            label = "Extra headers",
            kind = FieldKind.JSON,
            help =
                "Optional. An object of header names and text values sent with every call, for"
                    + " example {\"HTTP-Referer\": \"https://example.com\", \"X-Title\": \"My app\"}"
                    + " for OpenRouter. Not for keys: those belong in the API key field, which is"
                    + " kept secret.")
        JsonNode extraHeaders) {

  /** The preset, {@link Preset#OPENAI} when none is set; null for an unknown id. */
  public Preset presetOrDefault() {
    return preset == null || preset.isBlank() ? Preset.OPENAI : Preset.byId(preset);
  }

  /** Without any key: for anything printed. */
  @Override
  public String toString() {
    return "LlmProvider[preset=" + preset + ", style=" + style + ", baseUrl=" + baseUrl + "]";
  }
}
