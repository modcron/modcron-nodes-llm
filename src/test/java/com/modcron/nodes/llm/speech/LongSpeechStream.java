// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.nodes.llm.completion.LongStandIn;
import com.modcron.nodes.llm.completion.StreamRig;
import com.modcron.nodes.llm.provider.LlmProvider;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The long-stream limit test's speech work, run by {@link LimitTest} at 128 MB on the smallest
 * server: Gemini's streamed speech, 256 MiB of events (192 MiB of pcm), read with event buffers
 * counted in the stream writer's own working memory, the 'audio' stream counted by a node that
 * holds none of it. Every byte arrives and the result (with the bytes) follows the end; never an
 * out-of-memory, never a hang. Exits 0 when so, 1 otherwise. {@link #FAILURE_BOUND} only says when
 * a missing result counts as a failure.
 */
public final class LongSpeechStream {
  static final Duration FAILURE_BOUND = Duration.ofSeconds(600);

  /** Each event's pcm: 12 KiB, 16 KiB as base64. */
  static final int PCM = 12 * 1024;

  static final long EVENTS = 256L * 1024 * 1024 / (PCM * 4 / 3);

  private LongSpeechStream() {}

  static void fail(String why) {
    System.out.println("FAIL: " + why);
    System.exit(1);
  }

  public static void main(String[] args) throws Exception {
    long start = System.nanoTime();
    String data = Base64.getEncoder().encodeToString(new byte[PCM]);
    String event =
        "data: {\"event_type\":\"step.delta\",\"index\":0,\"delta\":{\"type\":\"audio\",\"mime_type\":\"audio/l16\",\"data\":\""
            + data
            + "\"}}\n\n";
    try (LongStandIn s =
        new LongStandIn("/v1beta/interactions", EVENTS, i -> event, "data: {\"event_type\":\"interaction.completed\"}\n\n")) {
      LlmProvider p = new LlmProvider("gemini", null, s.base("/v1beta"), "k", null, null, null, null, null);
      StreamRig.Run r =
          StreamRig.run(
              TextToSpeech.class,
              "text-to-speech",
              "audio",
              p,
              Map.of("stream", true, "format", "pcm", "timeoutSeconds", 60),
              3,
              true,
              FAILURE_BOUND);
      JsonNode result = r.find("speech");
      if (result == null) fail("no result after the long speech: " + r.arrived());
      long collected = r.collected() == null ? -1 : r.collected().path("collected").asLong();
      long bytes = result.path("speech").path("bytes").asLong();
      System.out.println(
          "long speech: " + collected + " bytes of pcm passed on, result says " + bytes + ", "
              + s.sent.get() / (1024 * 1024) + " MiB of events sent; "
              + (System.nanoTime() - start) / 1_000_000L + " ms");
      if (collected != EVENTS * PCM || bytes != collected) fail("not every byte");
      if (r.indexOf(result) < r.indexOf(r.ended())) fail("the result came before the stream's end");
    }
    System.exit(0);
  }
}
