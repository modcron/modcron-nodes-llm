// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.NodeType;
import com.modcron.nodes.llm.provider.LlmProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The Realtime limit test's work, run by {@link LimitTest} in a JVM of its own at 128 MB: two
 * OpenAI Realtime Speech nodes at once, each receiving 110 seconds of 24 kHz speech (5.3 MB, joined
 * into one wav), in a real engine with working memory as a server sizes it (16 MiB). Each must end
 * in a result or a refusal in words, never an exit. Exits 0 when both ended and at least one gave
 * its whole speech.
 */
public final class RealtimeTwoAtTheLimit {
  static final int SECONDS = 110;
  static final int PER_SECOND = 48_000;

  /** When a missing result counts as a failure (the wait ends when it arrives): never a race. */
  static final Duration FAILURE_BOUND = Duration.ofSeconds(600);

  private RealtimeTwoAtTheLimit() {}

  /** At start, sends one message with text to speak. */
  @NodeType(id = "speech-limit-say", name = "Say", category = "triggers")
  public static class Say implements TriggerNode<Say.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual()
          .start(() -> host.emit("out", host.newMessage(host.json().objectNode().put("text", "a long talk"))));
    }
  }

  public static void main(String[] args) throws Exception {
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
    String second =
        "{\"type\":\"response.output_audio.delta\",\"delta\":\"" + "A".repeat(PER_SECOND / 3 * 4) + "\"}";
    List<String> speech = new ArrayList<>();
    for (int i = 0; i < SECONDS; i++) {
      speech.add(second);
    }
    speech.add("{\"type\":\"response.output_audio_transcript.done\",\"transcript\":\"A long talk.\"}");
    speech.add("{\"type\":\"response.done\",\"response\":{\"status\":\"completed\"}}");
    boolean ok;
    try (StandInSocket ws = new StandInSocket()) {
      ws.script =
          m -> m.contains("\"response.create\"") ? StandInSocket.Reply.of(speech) : StandInSocket.Reply.none();
      try (SmallServer server =
          SmallServer.start(
              RealtimeSpeech.class, LlmProvider.class, Say.class, TwoAtTheLimit.Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MiB");
        server.service(
            "openai", new LlmProvider("openai", null, ws.base(), Stand.KEY, null, null, null, null, null));
        for (String n : new String[] {"a", "b"}) {
          server.node("say-" + n, "speech-limit-say", Map.of());
          server.node("rt-" + n, "openai-realtime-speech", Map.of("provider", "openai"));
          server.wire("say-" + n, "out", "rt-" + n).toSink("rt-" + n, "out");
          server.wire("rt-" + n, "error", "words");
        }
        server.node("words", "speech-limit-words", Map.of()).toSink("words", "out");
        server.deploy();
        server.awaitArrived(2, FAILURE_BOUND);
        int whole = 0;
        int refused = 0;
        for (SmallServer.Arrived a : server.arrived()) {
          if (a.payload().has("refused")) {
            System.out.println("Refused in words: " + a.payload().path("refused").asString());
            refused++;
          } else {
            Long size = a.attachments().get("speech.wav");
            System.out.println("Realtime Speech: an attachment of " + size + " bytes");
            if (size != null && size == 44L + (long) SECONDS * PER_SECOND) {
              whole++;
            }
          }
        }
        ok = whole + refused == 2 && whole >= 1;
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
