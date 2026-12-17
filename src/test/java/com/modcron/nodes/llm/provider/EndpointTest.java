// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.NodeError;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** A provider service's settings worked out, and refused in words. */
class EndpointTest {
  static LlmProvider p(String preset, String style, String base, String key) {
    return new LlmProvider(preset, style, base, key, null, null, null, null, null);
  }

  @Test
  void aPresetFillsTheStyleTheAddressAndTheWayTheKeyIsSent() throws NodeError {
    Endpoint e = Endpoint.of("s", p("groq", null, null, "k"));
    assertThat(e.style()).isEqualTo(ApiStyle.OPENAI);
    assertThat(e.base()).isEqualTo("https://api.groq.com/openai/v1");
    assertThat(e.auth()).isEqualTo(Preset.Auth.BEARER);
    assertThat(Endpoint.of("s", p("elevenlabs", null, "https://api.eu.residency.elevenlabs.io/", "k")).base())
        .isEqualTo("https://api.eu.residency.elevenlabs.io");
    assertThat(Endpoint.of("s", p("vllm", null, null, null)).base()).isEqualTo("http://localhost:8000/v1");
    assertThat(Endpoint.of("s", p("deepseek", null, null, "k")).base())
        .isEqualTo("https://api.deepseek.com");
  }

  @Test
  void anAddressWithNoPathGetsV1AsTheOldEndpointServiceHadIt() throws NodeError {
    assertThat(Endpoint.of("s", p("custom", "openai", "http://localhost:4000", null)).base())
        .isEqualTo("http://localhost:4000/v1");
    assertThat(Endpoint.of("s", p("custom", "openai", "http://localhost:4000/api/v1", null)).base())
        .isEqualTo("http://localhost:4000/api/v1");
  }

  @Test
  void whatCannotWorkIsRefusedInWordsNamingTheServiceAndNoKey() {
    assertThatThrownBy(() -> Endpoint.of("work", p("anthropic", null, null, null)))
        .isInstanceOf(com.modcron.kit.NotSetUp.class)
        .hasMessage("Anthropic is not set up yet: the provider service 'work' needs its API key.");
    assertThatThrownBy(() -> Endpoint.of("work", p("custom", "openai", null, null)))
        .hasMessageContaining("needs a base URL");
    assertThatThrownBy(() -> Endpoint.of("work", p("azure-openai", null, null, "k")))
        .hasMessageContaining("YOUR-RESOURCE");
    assertThatThrownBy(() -> Endpoint.of("work", p("openai", null, "ftp://x", "k")))
        .hasMessageContaining("not an http or https address");
    assertThatThrownBy(() -> Endpoint.of("work", p("openai", null, "https://u:pw@x/v1", "k")))
        .hasMessageContaining("name or password")
        .hasMessageNotContaining("pw");
    assertThatThrownBy(() -> Endpoint.of("work", p("openai", null, null, "sk-a b")))
        .hasMessageContaining("space")
        .hasMessageNotContaining("sk-a");
    assertThatThrownBy(() -> Endpoint.of("work", p("nope", null, null, "k")))
        .hasMessageContaining("'nope', which is not known");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {
        "Connection", "Expect", "Upgrade", "Transfer-Encoding", "TE", "Keep-Alive", "Proxy-Authorization",
        "Proxy-Connection", "Cookie", "Accept-Encoding", "Accept", "Content-Encoding", "X-Amz-Target",
        "Authorization", "x-api-key", "Host"
      })
  void anExtraHeaderTheClientOwnsOrThatCarriesCredentialsIsRefusedNamingIt(String header) {
    LlmProvider p =
        new LlmProvider(
            "openai", null, null, "k", null, null, null, null,
            JsonMapper.shared().readTree("{\"" + header + "\":\"v\"}"));
    assertThatThrownBy(() -> Endpoint.of("s", p))
        .isInstanceOf(NodeError.class)
        .hasMessageContaining("sets the header " + header + " among its extra headers");
  }

  @Test
  void bedrockSignsWithAwsKeysOrSendsItsApiKeyAsBearer() throws NodeError {
    Endpoint signed =
        Endpoint.of(
            "s", new LlmProvider("bedrock", null, null, null, "eu-west-1", "AKIA1", "sec", null, null));
    assertThat(signed.auth()).isEqualTo(Preset.Auth.SIGV4);
    assertThat(signed.base()).isEqualTo("https://bedrock-runtime.eu-west-1.amazonaws.com");
    Endpoint keyed =
        Endpoint.of(
            "s", new LlmProvider("bedrock", null, null, "bk", "us-east-1", null, null, null, null));
    assertThat(keyed.auth()).isEqualTo(Preset.Auth.BEARER);
    assertThatThrownBy(
            () ->
                Endpoint.of(
                    "s", new LlmProvider("bedrock", null, null, null, "us-east-1", null, null, null, null)))
        .hasMessageContaining("neither a Bedrock API key nor an AWS access key");
    assertThatThrownBy(
            () ->
                Endpoint.of(
                    "s", new LlmProvider("bedrock", null, null, "bk", "Mars", null, null, null, null)))
        .hasMessageContaining("'Mars', which is not a region");
  }

  @Test
  void extraHeadersAreAnObjectOfTextAndNeverAKeyHeader() throws NodeError {
    JsonMapper m = JsonMapper.shared();
    LlmProvider ok =
        new LlmProvider(
            "openrouter", null, null, "k", null, null, null, null, m.readTree("{\"X-Title\":\"App\"}"));
    assertThat(Endpoint.of("s", ok).extraHeaders()).containsEntry("X-Title", "App");
    LlmProvider key =
        new LlmProvider(
            "openai", null, null, "k", null, null, null, null, m.readTree("{\"Authorization\":\"x\"}"));
    assertThatThrownBy(() -> Endpoint.of("s", key)).hasMessageContaining("keys go in the key fields");
    LlmProvider list =
        new LlmProvider("openai", null, null, "k", null, null, null, null, m.readTree("[1]"));
    assertThatThrownBy(() -> Endpoint.of("s", list)).hasMessageContaining("not an object");
  }
}
