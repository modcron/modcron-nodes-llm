// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.nodes.llm.provider.LlmProvider;
import com.modcron.testing.NodeHarness;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stand-ins for the speech providers: a {@link FakeService} on 127.0.0.1 and provider services that
 * point at it. Answers are the providers' documented shapes, kept under {@code standin/}. Nothing
 * calls out.
 */
final class Stand implements AutoCloseable {
  static final String KEY = "sk-test-not-a-real-key";

  final FakeService fake;

  Stand() throws IOException {
    fake = FakeService.start();
  }

  @Override
  public void close() {
    fake.close();
  }

  /** A recorded answer from {@code src/test/resources/standin/}. */
  static String recorded(String path) {
    try (InputStream in = Stand.class.getResourceAsStream("/standin/" + path)) {
      if (in == null) {
        throw new IllegalArgumentException("No recorded answer " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static Answer json(String path) {
    return Answer.json(recorded(path));
  }

  /** A 200 of audio bytes (text standing in for audio), with the type the provider says. */
  static Answer audio(String bytes, String type) {
    return Answer.status(200, bytes).header("Content-Type", type);
  }

  static JsonNode body(FakeService.Seen s) {
    return JsonMapper.shared().readTree(s.text());
  }

  /** A provider service of this preset whose base URL is the stand-in plus {@code path}. */
  LlmProvider provider(String preset, String style, String path) {
    return new LlmProvider(preset, style, fake.base() + path, KEY, null, null, null, null, null);
  }

  LlmProvider openAi() {
    return provider("openai", null, "/v1");
  }

  LlmProvider compatible() {
    return provider("custom", "openai", "/v1");
  }

  LlmProvider mistral() {
    return provider("mistral", null, "/v1");
  }

  LlmProvider gemini() {
    return provider("gemini", null, "/v1beta");
  }

  LlmProvider elevenLabs() {
    return provider("elevenlabs", null, "");
  }

  LlmProvider anthropic() {
    return provider("anthropic", null, "/v1");
  }

  static NodeHarness.Builder node(Class<?> type, LlmProvider p, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>(config);
    c.put("provider", "p");
    return NodeHarness.of(type).config(c).service("p", p);
  }
}
