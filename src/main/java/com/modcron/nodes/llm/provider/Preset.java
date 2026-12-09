// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import java.util.Locale;

/**
 * A known provider: its API style, its base address (with the version part, where the family has
 * one) and how it takes its key. Each base address was checked against the provider's own API
 * reference; the README lists where.
 */
public enum Preset {
  OPENAI("openai", "OpenAI", ApiStyle.OPENAI, "https://api.openai.com/v1", Auth.BEARER),
  AZURE_OPENAI(
      "azure-openai",
      "Azure OpenAI",
      ApiStyle.OPENAI,
      "https://YOUR-RESOURCE.openai.azure.com/openai/v1",
      Auth.API_KEY),
  ANTHROPIC(
      "anthropic", "Anthropic", ApiStyle.ANTHROPIC, "https://api.anthropic.com/v1", Auth.X_API_KEY),
  GEMINI(
      "gemini",
      "Google Gemini",
      ApiStyle.GEMINI,
      "https://generativelanguage.googleapis.com/v1beta",
      Auth.GOOG_API_KEY),
  BEDROCK(
      "bedrock",
      "AWS Bedrock",
      ApiStyle.BEDROCK,
      "https://bedrock-runtime.{region}.amazonaws.com",
      Auth.SIGV4),
  MISTRAL("mistral", "Mistral", ApiStyle.OPENAI, "https://api.mistral.ai/v1", Auth.BEARER),
  GROQ("groq", "Groq", ApiStyle.OPENAI, "https://api.groq.com/openai/v1", Auth.BEARER),
  OPENROUTER(
      "openrouter", "OpenRouter", ApiStyle.OPENAI, "https://openrouter.ai/api/v1", Auth.BEARER),
  DEEPSEEK("deepseek", "DeepSeek", ApiStyle.OPENAI, "https://api.deepseek.com", Auth.BEARER),
  XAI("xai", "xAI", ApiStyle.OPENAI, "https://api.x.ai/v1", Auth.BEARER),
  OLLAMA("ollama", "Ollama", ApiStyle.OPENAI, "http://localhost:11434/v1", Auth.BEARER),
  LM_STUDIO("lm-studio", "LM Studio", ApiStyle.OPENAI, "http://localhost:1234/v1", Auth.BEARER),
  VLLM("vllm", "vLLM", ApiStyle.OPENAI, "http://localhost:8000/v1", Auth.BEARER),
  ELEVENLABS(
      "elevenlabs",
      "ElevenLabs",
      ApiStyle.ELEVENLABS,
      "https://api.elevenlabs.io",
      Auth.XI_API_KEY),
  /** Anything else: the style and base address are set by hand. */
  CUSTOM("custom", "Other (set the style and address)", null, null, null);

  /** How a key is sent. */
  public enum Auth {
    BEARER,
    API_KEY,
    X_API_KEY,
    GOOG_API_KEY,
    XI_API_KEY,
    SIGV4
  }

  private final String id;
  private final String label;
  private final ApiStyle style;
  private final String base;
  private final Auth auth;

  Preset(String id, String label, ApiStyle style, String base, Auth auth) {
    this.id = id;
    this.label = label;
    this.style = style;
    this.base = base;
    this.auth = auth;
  }

  public String id() {
    return id;
  }

  public String label() {
    return label;
  }

  /** The style, null for {@link #CUSTOM}. */
  public ApiStyle style() {
    return style;
  }

  /** The base address, null for {@link #CUSTOM}; Bedrock's has a {region} to fill in. */
  public String base() {
    return base;
  }

  /** How the key is sent, null for {@link #CUSTOM}. */
  public Auth auth() {
    return auth;
  }

  /** The way a style takes its key when no preset says. */
  public static Auth defaultAuth(ApiStyle s) {
    return switch (s) {
      case OPENAI -> Auth.BEARER;
      case ANTHROPIC -> Auth.X_API_KEY;
      case GEMINI -> Auth.GOOG_API_KEY;
      case BEDROCK -> Auth.SIGV4;
      case ELEVENLABS -> Auth.XI_API_KEY;
    };
  }

  /** The preset with this id, or null. */
  public static Preset byId(String id) {
    if (id == null) {
      return null;
    }
    String s = id.strip().toLowerCase(Locale.ROOT);
    for (Preset p : values()) {
      if (p.id.equals(s)) {
        return p;
      }
    }
    return null;
  }
}
