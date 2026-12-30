// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.ServiceType;
import com.modcron.nodes.llm.provider.Endpoint;
import com.modcron.nodes.llm.provider.LlmProvider;

/**
 * The service type {@code llm-endpoint} as the standard nodes saved it, kept so that services
 * saved before the LLM node moved here load as they are: the same id, the same fields, the API key
 * in the same secret field. It works as an {@link LlmProvider} with the same address.
 */
@ServiceType(
    id = "llm-endpoint",
    name = "LLM endpoint (before 0.5)",
    icon = "sparkles",
    palette = false,
    replacedBy = "llm-provider",
    description =
        "Kept so flows made before the LLM plugin keep running; use LLM Completion for new flows."
            + " An LLM endpoint service as the standard nodes saved it (before 0.5), working as an"
            + " LLM provider with the same address and key.")
public record LlmEndpointOld(
    @Field(
            label = "API style",
            kind = FieldKind.SELECT,
            options = {"openai", "claude"},
            defaultValue = "\"openai\"",
            help =
                "openai: POST /v1/chat/completions, with a Bearer key. Also LiteLLM and local"
                    + " servers. claude: POST /v1/messages with an x-api-key, Anthropic's own"
                    + " style.")
        String style,
    @Field(
            label = "Base URL",
            kind = FieldKind.TEXT,
            help =
                "The server's address without the /v1 part, for example http://localhost:4000."
                    + " Leave empty for the provider's own: https://api.openai.com or"
                    + " https://api.anthropic.com.")
        String baseUrl,
    @Field(
            label = "API key",
            kind = FieldKind.SECRET,
            help =
                "The API key. It is kept in the server's encrypted secrets file, never in the configuration."
                    + " Needed for the claude style. For the openai style leave it empty if the server"
                    + " wants no key.")
        String apiKey) {

  static final String CLAUDE = "claude";

  boolean isClaude() {
    return style != null && CLAUDE.equals(style.strip());
  }

  /** The address as these services meant it, with the /v1 part they left out. */
  String base() {
    String root =
        baseUrl == null || baseUrl.isBlank()
            ? (isClaude() ? "https://api.anthropic.com" : "https://api.openai.com")
            : baseUrl.strip();
    while (root.endsWith("/")) {
      root = root.substring(0, root.length() - 1);
    }
    return root + "/v1";
  }

  /**
   * The same endpoint as an LLM provider: claude as the Anthropic preset (a key is needed, as
   * before), openai as a custom server of the openai style (a key may be empty, as before).
   */
  LlmProvider asProvider() {
    return isClaude()
        ? new LlmProvider("anthropic", null, base(), apiKey, null, null, null, null, null)
        : new LlmProvider("custom", "openai", base(), apiKey, null, null, null, null, null);
  }

  /** The service an old LLM node names, read now (a key changed in the server's encrypted secrets file is seen). */
  static Endpoint endpoint(NodeHost<?> host, String serviceName) throws NodeError {
    if (serviceName == null || serviceName.isBlank()) {
      throw new NodeError("Choose an LLM endpoint service");
    }
    String name = serviceName.strip();
    LlmEndpointOld e = host.service(name, LlmEndpointOld.class);
    if (e == null) {
      throw new NodeError("There is no LLM endpoint service named '" + name + "'");
    }
    if (e.isClaude() && (e.apiKey() == null || e.apiKey().isBlank())) {
      throw new NodeError("Nothing was sent: the claude style needs an API key in the service " + name);
    }
    return Endpoint.of(name, e.asProvider());
  }

  /** Without the key: for anything printed. */
  @Override
  public String toString() {
    return "LlmEndpointOld[style=" + style + ", baseUrl=" + baseUrl + "]";
  }
}
