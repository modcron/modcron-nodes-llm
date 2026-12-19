// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeType;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.nodes.llm.provider.LlmProvider;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The words-to-get-right limit test's work, run by {@link WordsLimitTest} in a JVM of its own at
 * 128 MB, in a real engine with working memory sized as a server sizes it: two Speech to Text nodes
 * at once, each with its words and prompt taken from the message ({{path}}): (a) ElevenLabs with
 * 1000 keyterms of 50 characters, (b) an OpenAI model that has no list of its own, with 3 million
 * characters of words (about 6 MB of working memory, over a third of a node's share) and a 100 000-character prompt (the text, the parsed list and the prompt copy
 * are held together). Each must end in a transcript or in words, never an exit. Exits 0 when both
 * arrived, ElevenLabs' as a transcript.
 */
public final class TwoWithWordsAtTheLimit {
  static final Duration FAILURE_BOUND = Duration.ofSeconds(600);

  private TwoWithWordsAtTheLimit() {}

  /** At start, sends one message with a small recording, words and a prompt in its payload. */
  @NodeType(id = "speech-words-source", name = "Words source", category = "triggers")
  public static class Source implements TriggerNode<Source.Config> {
    public record Config(@Field String kind) {}

    @Override
    public void start(TriggerHost<Config> host) {
      String kind = host.config().kind();
      String words;
      if (kind.equals("eleven")) {
        words =
            IntStream.range(0, 1000)
                .mapToObj(i -> String.format("%050d", i))
                .collect(Collectors.joining("\n"));
      } else {
        words = IntStream.range(0, 150_000).mapToObj(i -> String.format("word-%015d", i)).collect(Collectors.joining("\n"));
      }
      String prompt = "p".repeat(100_000);
      Thread.ofVirtual()
          .start(
              () -> {
                Message m =
                    host.newMessage(
                            host.json().objectNode().put("kind", kind).put("words", words).put("prompt", prompt))
                        .withAttachment("call.mp3", "audio/mpeg", new byte[200_000]);
                host.emit("out", m);
              });
    }
  }

  public static void main(String[] args) throws Exception {
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
    boolean ok;
    try (FakeService fake = FakeService.start()) {
      fake.keepBodies(1024);
      fake.on("POST", "/v1/audio/transcriptions", s -> Stand.json("openai/transcription.json"));
      fake.on("POST", "/v1/speech-to-text", s -> Stand.json("elevenlabs/speech-to-text.json"));
      try (SmallServer server =
          SmallServer.start(
              SpeechToText.class,
              LlmProvider.class,
              Source.class,
              TwoAtTheLimit.Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MB");
        server.service(
            "openai",
            new LlmProvider("openai", null, fake.base() + "/v1", Stand.KEY, null, null, null, null, null));
        server.service(
            "eleven", new LlmProvider("elevenlabs", null, fake.base(), Stand.KEY, null, null, null, null, null));
        server.node("a", "speech-words-source", Map.of("kind", "eleven"));
        server.node("b", "speech-words-source", Map.of("kind", "openai"));
        server.node(
            "sttA", "speech-to-text", Map.of("provider", "eleven", "keywords", "{{payload.words}}"));
        server.node(
            "sttB",
            "speech-to-text",
            Map.of(
                "provider", "openai",
                "model", "gpt-4o-transcribe",
                "keywords", "{{payload.words}}",
                "prompt", "{{payload.prompt}}"));
        server.node("words", "speech-limit-words", Map.of());
        server.wire("a", "out", "sttA").wire("b", "out", "sttB");
        server.toSink("sttA", "out").toSink("sttB", "out");
        server.wire("sttA", "error", "words").wire("sttB", "error", "words").toSink("words", "out");
        server.deploy(); // both start at once
        server.awaitArrived(2, FAILURE_BOUND);
        List<SmallServer.Arrived> arrived = server.arrived();
        boolean elevenHeard = false;
        int results = 0;
        for (SmallServer.Arrived a : arrived) {
          if (a.payload().has("refused")) {
            System.out.println("Refused in words: " + a.payload().path("refused").asString());
            results++;
          } else if (a.payload().has("transcript")) {
            String from = a.payload().path("transcript").path("provider").asString();
            System.out.println("Transcript from " + from + ": " + a.payload().path("transcript").path("text").asString());
            elevenHeard |= from.equals("eleven");
            results++;
          }
        }
        ok = results == 2 && elevenHeard;
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
