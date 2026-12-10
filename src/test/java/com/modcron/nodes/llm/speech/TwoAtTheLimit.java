// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.nodes.llm.provider.LlmProvider;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * The limit test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest
 * server, in a real engine with working memory sized as a server sizes it: two at once, Speech to
 * Text uploading a 24 MB recording (just under OpenAI's 25 MB) and Text to Speech reading 20 MiB of
 * audio (over the 16 MiB share), with the defaults (the recording is dropped once transcribed).
 * Each must end in its result or a refusal in words, never an exit, and the transcript is never
 * lost: its message no longer counts the recording it dropped (its history keeps only a
 * description of it). The 24 MB recording and the 20 MiB speech cannot both wait in the inboxes'
 * 25 MiB at once, so the speech's message may be refused in words (an alarm naming that message
 * itself). Prints what arrived; exits 0 when the transcript arrived, the speech arrived or was
 * refused in words, the upload went out whole and no alarm blamed a message's history; 1
 * otherwise.
 */
public final class TwoAtTheLimit {
  static final int RECORDING = 24_000_000;
  static final long SPEECH = 20L * 1024 * 1024;

  /** When a missing result counts as a failure (the wait ends when it arrives): never a race. */
  static final Duration FAILURE_BOUND = Duration.ofSeconds(600);

  private TwoAtTheLimit() {}

  /** At start, sends one message carrying a large recording. */
  @NodeType(id = "speech-limit-recording", name = "Recording", category = "triggers")
  public static class Recording implements TriggerNode<Recording.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual()
          .start(
              () -> {
                Message m =
                    host.newMessage(host.json().objectNode().put("kind", "recording"))
                        .withAttachment("call.mp3", "audio/mpeg", new byte[RECORDING]);
                host.emit("out", m);
              });
    }
  }

  /** At start, sends one message with text to speak. */
  @NodeType(id = "speech-limit-text", name = "Text", category = "triggers")
  public static class Text implements TriggerNode<Text.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual()
          .start(() -> host.emit("out", host.newMessage(host.json().objectNode().put("text", "hi"))));
    }
  }

  /** Puts an error's words in the payload, for the sink, which keeps payloads only. */
  @NodeType(id = "speech-limit-words", name = "Words", category = "general")
  public static class Words implements ProcessNode<Words.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      String what = in.error() == null ? "(no error)" : in.error().what();
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("refused", what)));
    }
  }

  public static void main(String[] args) throws Exception {
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
    boolean ok;
    try (FakeService fake = FakeService.start()) {
      fake.keepBodies(1024);
      fake.on(
          "POST",
          "/v1/audio/speech",
          s -> Answer.generated("ID3", SPEECH, "").header("Content-Type", "audio/mpeg").withLength());
      fake.on("POST", "/v1/audio/transcriptions", s -> Stand.json("openai/transcription.json"));
      try (SmallServer server =
          SmallServer.start(
              TextToSpeech.class,
              SpeechToText.class,
              LlmProvider.class,
              Recording.class,
              Text.class,
              Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MiB");
        server.service(
            "openai",
            new LlmProvider("openai", null, fake.base() + "/v1", Stand.KEY, null, null, null, null, null));
        server.node("rec", "speech-limit-recording", Map.of());
        server.node("txt", "speech-limit-text", Map.of());
        server.node("stt", "speech-to-text", Map.of("provider", "openai"));
        server.node("tts", "text-to-speech", Map.of("provider", "openai", "model", "gpt-4o-mini-tts"));
        server.node("words", "speech-limit-words", Map.of());
        server.wire("rec", "out", "stt").wire("txt", "out", "tts");
        server.toSink("stt", "out").toSink("tts", "out");
        server.wire("stt", "error", "words").wire("tts", "error", "words").toSink("words", "out");
        List<Object> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        server.engine().monitor().onEvent(events::add);
        server.deploy(); // both start at once
        server.awaitArrived(2, FAILURE_BOUND);
        List<SmallServer.Arrived> arrived = server.arrived();
        boolean heard = false;
        boolean spoke = false;
        int refused = 0;
        for (SmallServer.Arrived a : arrived) {
          if (a.payload().has("refused")) {
            System.out.println("Refused in words: " + a.payload().path("refused").asString());
            refused++;
          } else if (a.payload().has("transcript")) {
            System.out.println("Speech to Text: " + a.payload().path("transcript").path("text").asString());
            heard = a.payload().path("transcript").path("text").asString().startsWith("Imagine");
          } else if (a.payload().has("speech")) {
            Long size = a.attachments().get("speech.mp3");
            System.out.println("Text to Speech: an attachment of " + size + " bytes");
            spoke = size != null && size == SPEECH;
          }
        }
        long uploaded = fake.seen("POST", "/v1/audio/transcriptions").stream()
            .mapToLong(FakeService.Seen::size).sum();
        System.out.println("Uploaded " + uploaded + " bytes to transcribe");
        // The transcript's message dropped the recording, and its history lets go of it too: it is
        // never refused for it. The speech (20 MiB) may be, while the recording waits in stt's inbox.
        boolean historyBlamed = false;
        for (Object e : events) {
          if (e instanceof com.modcron.engine.EngineEvent ev && "memory-alarm".equals(ev.kind())) {
            System.out.println("Memory alarm: " + ev.text());
            historyBlamed |= ev.text().contains("most of it its history");
          }
        }
        int results = (heard ? 1 : 0) + (spoke ? 1 : 0);
        ok = heard && (spoke || refused == 1) && results + refused == 2 && !historyBlamed && uploaded > RECORDING;
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
