// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Overloaded;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.nodes.llm.completion.LlmCompletion;
import com.modcron.nodes.llm.provider.LlmProvider;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * A call once sent is never refused at once for want of memory to read its answer: at the moment
 * the stand-in answers, another node (Hog) holds all the working memory there is, for 2 seconds.
 * Speech to Text reads its transcript from memory it held from before the upload; Text to Speech
 * and LLM Completion wait for room up to their time limit.
 */
class AnswerMemoryTest {
  FakeService fake;

  /** The provider's base URL: the stand-in's, unless a test has its own server. */
  String base;

  /** The provider service's preset. */
  String preset = "openai";

  @BeforeEach
  void up() throws Exception {
    fake = FakeService.start();
    base = fake.base() + "/v1";
    Hog.go = new CountDownLatch(1);
    Hog.holding = new CountDownLatch(1);
    Hog.took = 0;
    Hog.holdMillis = 2000;
    Send.timestamped = false;
    Send.thenHog = false;
  }

  @AfterEach
  void down() {
    fake.close();
  }

  /**
   * When told ({@link #go}), takes all the working memory it can get (alone past the share when
   * nothing else holds any), holds it 2 s, gives it back.
   */
  @NodeType(id = "answer-memory-hog", name = "Hog", category = "triggers")
  public static class Hog implements TriggerNode<Hog.Config> {
    public record Config(@Field String note) {}

    static volatile CountDownLatch go;
    static volatile CountDownLatch holding;
    static volatile long took;
    static volatile long holdMillis = 2000;

    static final long STEP = 256 * 1024;

    @Override
    public void start(TriggerHost<Config> host) {
      CountDownLatch g = go;
      CountDownLatch h = holding;
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  if (!g.await(60, TimeUnit.SECONDS)) return;
                } catch (InterruptedException stopped) {
                  return;
                }
                // all that is free, and past the share when nothing else is held (as a large
                // speech is given alone), up to twice the share
                long share = 2 * host.memory().share();
                MemoryLease lease = null;
                try {
                  lease = host.memory().reserve(STEP);
                  while (lease.bytes() + STEP <= share) lease.grow(STEP);
                } catch (Overloaded full) {
                  // all there is, is held
                }
                took = lease == null ? 0 : lease.bytes();
                h.countDown();
                try {
                  Thread.sleep(holdMillis);
                } catch (InterruptedException stopped) {
                  // let go now
                }
                if (lease != null) lease.close();
              });
    }
  }

  /** At start, sends one message: a small recording and a text. */
  @NodeType(id = "answer-memory-send", name = "Send", category = "triggers")
  public static class Send implements TriggerNode<Send.Config> {
    public record Config(@Field String note) {}

    static final int RECORDING = 10_000_000;

    /** Whether the recording is one whose transcript with timestamps this server can read beside Hog. */
    static volatile boolean timestamped;

    /** Whether Hog is let go once the message is sent: before, it could take the memory the message needs. */
    static volatile boolean thenHog;

    /** The recording's bytes, once sent. */
    static volatile int recording;

    /** At most {@link #RECORDING}: a larger one than the server can read is refused before it is sent. */
    private static int size(long share) {
      int size = RECORDING;
      while (timestamped
          && share > 0
          && SpeechToText.toRead(SpeechToText.answerBound(size, SpeechToText.WORDS_PER_SECOND)) > share / 2) {
        size -= size / 10;
      }
      return size;
    }

    @Override
    public void start(TriggerHost<Config> host) {
      recording = size(host.memory().share());
      Thread.ofVirtual()
          .start(
              () -> {
                host.emit(
                    "out",
                    host.newMessage(host.json().objectNode().put("text", "Hello").put("name", "Ada"))
                        .withAttachment("call.mp3", "audio/mpeg", new byte[recording]));
                if (thenHog) Hog.go.countDown();
              });
    }
  }

  /** The error's words in the payload, for the sink. */
  @NodeType(id = "answer-memory-words", name = "Words", category = "general")
  public static class Words implements ProcessNode<Words.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      String what = in.error() == null ? "(no error)" : in.error().what();
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("refused", what)));
    }
  }

  /** The stand-in's answer, given once Hog holds all the memory. */
  Answer whenHogHolds(Answer a) {
    Hog.go.countDown();
    try {
      Hog.holding.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return a;
  }

  JsonNode run(Class<?> nodeClass, String type, Map<String, Object> config) throws Exception {
    try (SmallServer server =
        SmallServer.start(nodeClass, LlmProvider.class, Hog.class, Send.class, Words.class)) {
      server.service(
          "p", new LlmProvider(preset, null, base, Stand.KEY, null, null, null, null, null));
      java.util.HashMap<String, Object> c = new java.util.HashMap<>(config);
      c.put("provider", "p");
      server.node("hog", "answer-memory-hog", Map.of());
      server.node("send", "answer-memory-send", Map.of());
      server.node("n", type, c);
      server.node("words", "answer-memory-words", Map.of());
      server.wire("send", "out", "n").toSink("n", "out").wire("n", "error", "words").toSink("words", "out");
      server.deploy();
      server.awaitArrived(1, Duration.ofSeconds(60));
      List<SmallServer.Arrived> arrived = server.arrived();
      assertThat(arrived).hasSize(1);
      assertThat(Hog.took).as("Hog held memory when the answer came").isPositive();
      return arrived.getFirst().payload();
    }
  }

  /** A stand-in answering {@code path} in chunks (no length), once Hog holds all the memory. */
  com.sun.net.httpserver.HttpServer chunked(String path, byte[] body) throws java.io.IOException {
    return chunked(path, () -> body);
  }

  com.sun.net.httpserver.HttpServer chunked(String path, java.util.function.Supplier<byte[]> body)
      throws java.io.IOException {
    var server =
        com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
    server.createContext(
        path,
        ex -> {
          ex.getRequestBody().readAllBytes();
          whenHogHolds(null);
          ex.getResponseHeaders().add("Content-Type", "application/json");
          ex.sendResponseHeaders(200, 0);
          try (var out = ex.getResponseBody()) {
            out.write(body.get());
          }
        });
    server.start();
    return server;
  }

  @Test
  void aTimestampedTranscriptOfMegabytesIsReadWhileAnotherNodeHoldsTheMemory() throws Exception {
    // ElevenLabs with the raw answer kept: each word's timestamps, 3 MB of them, or on a small
    // server as many as the recording it can take may bring
    Send.timestamped = true;
    String word = "{\"text\":\"word\",\"start\":1.25,\"end\":1.5,\"type\":\"word\"}";
    java.util.function.IntSupplier count =
        () ->
            (int)
                ((Math.min(3_000_000, SpeechToText.answerBound(Send.recording, SpeechToText.WORDS_PER_SECOND)) - 100)
                    / (word.length() + 1));
    var server =
        chunked(
            "/v1/speech-to-text",
            () ->
                ("{\"text\":\"Imagine\",\"language_code\":\"eng\",\"words\":["
                        + String.join(",", java.util.Collections.nCopies(count.getAsInt(), word))
                        + "]}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    try {
      base = "http://127.0.0.1:" + server.getAddress().getPort();
      preset = "elevenlabs";
      JsonNode p = run(SpeechToText.class, "speech-to-text", Map.of("keepRaw", true));
      assertThat(p.path("refused").asString("")).isEmpty();
      assertThat(p.path("transcript").path("text").asString()).isEqualTo("Imagine");
      assertThat(p.path("transcript").path("raw").path("words").size()).isEqualTo(count.getAsInt()).isGreaterThan(1_000);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void speechToTextReadsTheLargestTranscriptFromMemoryHeldBeforeTheUpload() throws Exception {
    // A stand-in that answers in chunks, with no length: read as it comes.
    // the largest transcript the 10 MB recording Send carries can bring (5 000 s of fast speech)
    long bound = SpeechToText.answerBound(Send.RECORDING, SpeechToText.TEXT_PER_SECOND);
    String text = "Imagine " + "w".repeat((int) bound - 64);
    byte[] body = ("{\"text\":\"" + text + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var server = chunked("/v1/audio/transcriptions", body);
    try {
      base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
      JsonNode p = run(SpeechToText.class, "speech-to-text", Map.of());
      assertThat(p.path("refused").asString("")).isEmpty();
      assertThat(p.path("transcript").path("text").asString()).startsWith("Imagine").hasSize(text.length());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void textToSpeechWaitsForRoomToReadTheSpeechItAskedFor() throws Exception {
    // no length given: the answer is read in chunks, each asking for memory as it comes
    fake.on(
        "POST",
        "/v1/audio/speech",
        s -> whenHogHolds(Answer.generated("ID3", 1024 * 1024, "").header("Content-Type", "audio/mpeg")));
    JsonNode p = run(TextToSpeech.class, "text-to-speech", Map.of("model", "gpt-4o-mini-tts"));
    assertThat(p.path("refused").asString("")).isEmpty();
    assertThat(p.path("speech").path("bytes").asLong()).isEqualTo(1024 * 1024);
  }

  @Test
  void anAnswerThatFindsNoRoomWithinTheTimeLimitSaysWhatWasDoneNeverTryAgain() throws Exception {
    Hog.holdMillis = 8000; // longer than the node's time limit
    String text = "x".repeat(3 * 1024 * 1024);
    fake.on(
        "POST",
        "/v1/chat/completions",
        s -> whenHogHolds(Answer.json(
            "{\"model\":\"m\",\"choices\":[{\"message\":{\"content\":\"" + text
                + "\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}")));
    JsonNode p = run(LlmCompletion.class, "llm-completion", Map.of("model", "m", "userPrompt", "Hi", "timeoutSeconds", 3));
    assertThat(p.path("refused").asString())
        .startsWith("The provider answered, but its answer could not be read: no working memory for it")
        .contains("may have been charged")
        .doesNotContainIgnoringCase("try again")
        .doesNotContain("No byte came");
  }

  @Test
  void speechTooLargeToKeepSaysItWasMadeAndNotKept() throws Exception {
    // 60 MB of speech, its length said: more than the 50 MB an attachment may be
    fake.on(
        "POST",
        "/v1/audio/speech",
        s -> Answer.generated("ID3", 60_000_000, "").header("Content-Type", "audio/mpeg").withLength());
    Send.thenHog = true; // the answer does not wait for Hog here
    JsonNode p = run(TextToSpeech.class, "text-to-speech", Map.of("model", "gpt-4o-mini-tts"));
    assertThat(p.path("refused").asString())
        .contains("made the speech and sent it, but it is larger than this node keeps")
        .contains("It was not kept")
        .contains("may have been charged")
        .doesNotContainIgnoringCase("try again");
  }

  @Test
  void llmCompletionWaitsForRoomToReadAnAnswerLargerThanWhatItHeld() throws Exception {
    String text = "x".repeat(3 * 1024 * 1024);
    fake.on(
        "POST",
        "/v1/chat/completions",
        s -> whenHogHolds(Answer.json(
            "{\"model\":\"m\",\"choices\":[{\"message\":{\"content\":\"" + text
                + "\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}")));
    JsonNode p = run(LlmCompletion.class, "llm-completion", Map.of("model", "m", "userPrompt", "Hi"));
    assertThat(p.path("refused").asString("")).isEmpty();
    assertThat(p.path("reply").path("content").asString()).hasSize(text.length());
  }
}
