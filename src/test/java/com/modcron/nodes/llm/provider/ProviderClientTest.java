// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Choice;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Each style signs in its provider's way against a stand-in, and lists models from its shape. */
class ProviderClientTest {
  FakeService fake;

  @BeforeEach
  void up() throws Exception {
    fake = FakeService.start();
  }

  @AfterEach
  void down() {
    fake.close();
  }

  ProviderClient client(LlmProvider p) throws Exception {
    Endpoint e = Endpoint.of("svc", p);
    return ProviderClient.open(
        e, KitHttp.builder(HttpClient.newBuilder(), e.base()), () -> Instant.EPOCH, b -> b.maxTries(1));
  }

  LlmProvider custom(String style, String path, String key) {
    return new LlmProvider("custom", style, fake.base() + path, key, null, null, null, null, null);
  }

  @Test
  void eachStyleSendsItsKeyInItsOwnHeader() throws Exception {
    fake.on("POST", "/v1/chat/completions", s -> Answer.json("{}"));
    fake.on("POST", "/v1/messages", s -> Answer.json("{}"));
    fake.on("POST", "/v1beta/models/g:generateContent", s -> Answer.json("{}"));
    fake.on("POST", "/v1/text-to-speech/v", s -> Answer.json("{}"));
    var body = JsonMapper.shared().createObjectNode();
    try (ProviderClient c = client(custom("openai", "/v1", "sk-1"));
        KitAnswer a = c.send(c.post("/chat/completions", body))) {
      assertThat(a.status()).isEqualTo(200);
    }
    try (ProviderClient c = client(custom("anthropic", "/v1", "ak-1"));
        KitAnswer a = c.send(c.post("/messages", body))) {}
    try (ProviderClient c = client(custom("gemini", "/v1beta", "gk-1"));
        KitAnswer a = c.send(c.post("/models/g:generateContent", body))) {}
    try (ProviderClient c = client(custom("elevenlabs", "", "xk-1"));
        KitAnswer a = c.send(c.post("/v1/text-to-speech/v", body))) {}
    List<FakeService.Seen> seen = fake.seen();
    assertThat(seen.get(0).header("Authorization")).isEqualTo("Bearer sk-1");
    assertThat(seen.get(1).header("x-api-key")).isEqualTo("ak-1");
    assertThat(seen.get(1).header("anthropic-version")).isEqualTo("2023-06-01");
    assertThat(seen.get(2).header("x-goog-api-key")).isEqualTo("gk-1");
    assertThat(seen.get(3).header("xi-api-key")).isEqualTo("xk-1");
    assertThat(seen.get(3).header("Authorization")).isNull();
  }

  @Test
  void aLocalServerWithNoKeyGetsNoAuthorizationHeader() throws Exception {
    fake.on("GET", "/v1/models", s -> Answer.json("{\"data\":[{\"id\":\"llama3\"},{\"id\":\"qwen\"}]}"));
    try (ProviderClient c = client(custom("openai", "", null))) {
      assertThat(ModelLists.models(c, null)).extracting(Choice::value).containsExactly("llama3", "qwen");
    }
    assertThat(fake.seen().get(0).header("Authorization")).isNull();
  }

  @Test
  void bedrockWithAwsKeysSignsEachRequest() throws Exception {
    fake.on("POST", "/model/m%3A0/converse", s -> Answer.json("{}"));
    LlmProvider p =
        new LlmProvider(
            "custom", "bedrock", fake.base(), null, "us-east-1", "AKIAEXAMPLE", "secret", null, null);
    try (ProviderClient c = client(p);
        KitAnswer a = c.send(c.post("/model/m%3A0/converse", JsonMapper.shared().createObjectNode()))) {
      assertThat(a.status()).isEqualTo(200);
    }
    String auth = fake.seen().get(0).header("Authorization");
    assertThat(auth)
        .startsWith("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/19700101/us-east-1/bedrock/aws4_request")
        .doesNotContain("secret");
    assertThat(fake.seen().get(0).header("x-amz-date")).isEqualTo("19700101T000000Z");
  }

  @Test
  void theProvidersOwnErrorWordsAreShownAndTheKeyNever() throws Exception {
    fake.on(
        "POST",
        "/v1/messages",
        s -> Answer.status(400, "{\"type\":\"error\",\"error\":{\"message\":\"max_tokens: required; key ak-secret\"}}"));
    try (ProviderClient c = client(custom("anthropic", "/v1", "ak-secret"))) {
      assertThatThrownBy(() -> c.send(c.post("/messages", JsonMapper.shared().createObjectNode())))
          .hasMessageContaining("max_tokens: required")
          .hasMessageNotContaining("ak-secret");
    }
  }

  @Test
  void aNodeRefusesAProviderOfAnotherStyleInWords() throws Exception {
    try (ProviderClient c = client(custom("elevenlabs", "", "k"))) {
      assertThatThrownBy(() -> c.requireStyle(EnumSet.of(ApiStyle.OPENAI, ApiStyle.ANTHROPIC), "LLM Completion"))
          .hasMessage(
              "LLM Completion does not work with the LLM provider service 'svc' (ElevenLabs): it takes"
                  + " OpenAI-compatible, Anthropic");
    }
  }

  @Test
  void pagedListsFollowTheirCursor() throws Exception {
    fake.on(
        "GET",
        "/v1beta/models",
        s ->
            s.q("pageToken") == null
                ? Answer.json(
                    "{\"models\":[{\"name\":\"models/a\",\"displayName\":\"A\"}],\"nextPageToken\":\"p2\"}")
                : Answer.json("{\"models\":[{\"name\":\"models/b\"}]}"));
    try (ProviderClient c = client(custom("gemini", "/v1beta", "k"))) {
      assertThat(ModelLists.models(c, null)).extracting(Choice::value).containsExactly("a", "b");
    }
    assertThat(fake.seen()).hasSize(2);
    assertThat(fake.seen().get(1).query()).containsEntry("pageToken", "p2");
    assertThat(Map.of()).isEmpty();
  }
}
