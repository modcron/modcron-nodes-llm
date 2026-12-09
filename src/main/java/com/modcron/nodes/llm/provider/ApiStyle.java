// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import java.util.Locale;

/**
 * The shape of a provider's API: how a request is written, how it signs in, and which paths it
 * has. Nodes switch on it; {@link ProviderClient#requireStyle} refuses the others in words.
 */
public enum ApiStyle {
  /** OpenAI's chat completions and the many servers that copy them; Bearer key (Azure: api-key). */
  OPENAI("openai", "OpenAI-compatible"),
  /** Anthropic's Messages API; x-api-key and anthropic-version. */
  ANTHROPIC("anthropic", "Anthropic"),
  /** Google's Gemini API (generateContent); x-goog-api-key. */
  GEMINI("gemini", "Google Gemini"),
  /** Amazon Bedrock's Converse API; AWS Signature Version 4, or a Bedrock API key. */
  BEDROCK("bedrock", "AWS Bedrock"),
  /** ElevenLabs (speech only); xi-api-key. */
  ELEVENLABS("elevenlabs", "ElevenLabs");

  private final String id;
  private final String label;

  ApiStyle(String id, String label) {
    this.id = id;
    this.label = label;
  }

  /** The id kept in a service's settings. */
  public String id() {
    return id;
  }

  /** The name shown to people. */
  public String label() {
    return label;
  }

  /** The style with this id, or null. */
  public static ApiStyle byId(String id) {
    if (id == null) {
      return null;
    }
    String s = id.strip().toLowerCase(Locale.ROOT);
    for (ApiStyle a : values()) {
      if (a.id.equals(s)) {
        return a;
      }
    }
    return null;
  }
}
