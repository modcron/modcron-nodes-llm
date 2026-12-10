// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.StreamHost;
import com.modcron.node.StreamIn;
import com.modcron.node.StreamNode;
import com.modcron.node.StreamOuts;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.nodes.llm.provider.LlmProvider;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Text to Speech with Stream the audio on, in a real engine, the stream read by a collector. */
class StreamedSpeechTest {
  Stand s;

  @BeforeEach
  void up() throws Exception {
    s = new Stand();
  }

  @AfterEach
  void down() {
    s.close();
  }

  /** At start, sends one message with text to speak. */
  @NodeType(id = "speech-test-say", name = "Say", category = "triggers")
  public static class Say implements TriggerNode<Say.Config> {
    public record Config(@Field String note) {}

    /** Released once the deploy is done (see the completion tests' rig for why). */
    static volatile java.util.concurrent.CountDownLatch GO = new java.util.concurrent.CountDownLatch(1);

    @Override
    public void start(TriggerHost<Config> host) {
      java.util.concurrent.CountDownLatch go = GO;
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  if (!go.await(60, java.util.concurrent.TimeUnit.SECONDS)) return;
                } catch (InterruptedException stopped) {
                  return;
                }
                host.emit("out", host.newMessage(host.json().objectNode().put("text", "Hello")));
              });
    }
  }

  /** Reads a stream whole and sends what it got (its length, type, and the bytes as text). */
  @NodeType(
      id = "speech-test-collect",
      name = "Collect",
      category = "general",
      streamInputs = {"in"})
  public static class Collect implements ProcessNode<Collect.Config>, StreamNode<Collect.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      return Outputs.none();
    }

    @Override
    public void onStream(StreamIn in, StreamOuts outs, StreamHost<Config> host) throws Exception {
      byte[] all = in.body().readAllBytes();
      host.send(
          "out",
          in.origin()
              .withPayload(
                  host.json()
                      .objectNode()
                      .put("collected", all.length)
                      .put("type", in.info().contentType())
                      .put("name", in.info().name())
                      .put("base64", Base64.getEncoder().encodeToString(all))));
    }
  }

  /** Notes each message it gets (payload and attachment sizes), as the kit's sink does. */
  @NodeType(id = "speech-test-catch", name = "Catch", category = "general")
  public static class Catch implements ProcessNode<Catch.Config> {
    public record Config(@Field String note) {}

    static final List<SmallServer.Arrived> ARRIVED = new java.util.concurrent.CopyOnWriteArrayList<>();

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      Map<String, Long> sizes = new java.util.HashMap<>();
      in.attachments().forEach((n, a) -> sizes.put(n, a.size()));
      JsonNode p = in.error() == null
          ? in.payload()
          : host.json().objectNode().put("refused", in.error().what());
      ARRIVED.add(new SmallServer.Arrived(p, sizes));
      return Outputs.none();
    }
  }

  static com.modcron.engine.configuration.Node node(String id, String type, Map<String, ?> config) {
    return new com.modcron.engine.configuration.Node(
        id, null, id, type, tools.jackson.databind.json.JsonMapper.shared().valueToTree(config), null, null);
  }

  static com.modcron.engine.configuration.Connection wire(String from, String out, String to) {
    return new com.modcron.engine.configuration.Connection(
        from + "-" + out + "-" + to,
        new com.modcron.engine.configuration.Connection.From(from, out),
        new com.modcron.engine.configuration.Connection.To(to));
  }

  /** The draft check's words when a run without 'audio' connected was refused at deploy. */
  String refused;

  /** Runs Say -> Text to Speech (streaming) with 'audio' streamed to Collect; what arrived. */
  List<SmallServer.Arrived> run(LlmProvider p, Map<String, Object> config, int expect, boolean connectAudio)
      throws Exception {
    return run("text-to-speech", p, config, expect, connectAudio);
  }

  /** As above with the speaking node of this type. */
  List<SmallServer.Arrived> run(
      String type, LlmProvider p, Map<String, Object> config, int expect, boolean connectAudio)
      throws Exception {
    Catch.ARRIVED.clear();
    Say.GO = new java.util.concurrent.CountDownLatch(1);
    try (SmallServer server =
        SmallServer.start(
            TextToSpeech.class, RealtimeSpeech.class, LlmProvider.class, Say.class, Collect.class, Catch.class)) {
      server.service("p", p);
      server.deploy(); // the services, and the kit's empty flow
      java.util.HashMap<String, Object> c = new java.util.HashMap<>(config);
      c.put("provider", "p");
      c.put("stream", true);
      var nodes = List.of(
          node("say", "speech-test-say", Map.of()),
          node("tts", type, c),
          node("collect", "speech-test-collect", Map.of()),
          node("catch", "speech-test-catch", Map.of()));
      var wires = List.of(
          wire("say", "out", "tts"),
          wire("tts", "out", "catch"),
          wire("tts", "error", "catch"),
          wire("collect", "out", "catch"),
          wire("tts", "ended", "catch"));
      List<com.modcron.engine.configuration.StreamConnection> streams = connectAudio
          ? List.of(new com.modcron.engine.configuration.StreamConnection(
              "tts-audio-collect",
              new com.modcron.engine.configuration.StreamConnection.From("tts", "audio"),
              new com.modcron.engine.configuration.StreamConnection.To("collect", "in"),
              null))
          : List.of();
      server.engine().configure().putFlow(
          new com.modcron.engine.configuration.Flow(
              "speech", "default", "speech", "", nodes, wires, List.of(), List.of(), null, "", streams));
      try {
        server.engine().configure().deploy("test");
      } catch (com.modcron.engine.DraftInvalid e) {
        if (connectAudio) throw new AssertionError(e.problems().toString(), e);
        refused = e.problems().toString();
        return List.of();
      }
      Say.GO.countDown();
      long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (Catch.ARRIVED.size() < expect && System.nanoTime() < end) {
        Thread.sleep(20);
      }
      Thread.sleep(200);
      return List.copyOf(Catch.ARRIVED);
    }
  }

  @Test
  void streamingWithNothingOnAudioIsRefusedAtTheDraftCheck() throws Exception {
    List<SmallServer.Arrived> arrived =
        run(s.openAi(), Map.of("model", "gpt-4o-mini-tts", "voice", "coral"), 0, false);
    assertThat(refused)
        .contains("Stream the audio is on but nothing is connected to the 'audio' stream output")
        .contains("connect it, or turn Stream the audio off");
    assertThat(arrived).isEmpty();
    assertThat(s.fake.seen()).isEmpty(); // nothing was sent
  }

  static JsonNode collected(List<SmallServer.Arrived> arrived) {
    return arrived.stream()
        .map(SmallServer.Arrived::payload)
        .filter(p -> p.has("collected"))
        .findFirst()
        .orElseThrow(() -> new AssertionError("Nothing collected: " + arrived));
  }

  static String text(JsonNode collected) {
    return new String(Base64.getDecoder().decode(collected.path("base64").asString()), StandardCharsets.UTF_8);
  }

  @Test
  void openAiAudioGoesOutOnTheStreamAndTheResultOnOut() throws Exception {
    s.fake.on(
        "POST",
        "/v1/audio/speech",
        r -> Answer.generated("ID3", 300_000, "").header("Content-Type", "audio/mpeg"));
    List<SmallServer.Arrived> arrived =
        run(s.openAi(), Map.of("model", "gpt-4o-mini-tts", "voice", "coral"), 2, true);
    JsonNode c = collected(arrived);
    assertThat(c.path("collected").asInt()).isEqualTo(300_000);
    assertThat(c.path("type").asString()).isEqualTo("audio/mpeg");
    assertThat(c.path("name").asString()).isEqualTo("speech.mp3");
    JsonNode result =
        arrived.stream().map(SmallServer.Arrived::payload).filter(p -> p.has("speech")).findFirst().orElseThrow();
    assertThat(result.path("speech").path("streamed").asBoolean()).isTrue();
    assertThat(result.path("speech").path("bytes").asLong()).isEqualTo(300_000); // as streamed
    int ended = indexOfEnded(arrived);
    assertThat(ended).as(arrived.toString()).isNotNegative();
    assertThat(arrived.indexOf(arrived.stream().filter(a -> a.payload().has("speech")).findFirst().orElseThrow()))
        .isGreaterThan(ended); // the result follows the end of the audio
    assertThat(arrived.stream().filter(a -> a.payload().has("speech")).findFirst().orElseThrow().attachments())
        .isEmpty();
    assertThat(Stand.body(s.fake.seen().getFirst()).path("input").asString()).isEqualTo("Hello");
  }

  @Test
  void elevenLabsStreamsFromItsStreamEndpoint() throws Exception {
    s.fake.on("POST", "/v1/text-to-speech/voice1/stream", r -> Stand.audio("ID3-streamed", "audio/mpeg"));
    JsonNode c = collected(run(s.elevenLabs(), Map.of("voice", "voice1"), 2, true));
    assertThat(text(c)).isEqualTo("ID3-streamed");
    FakeService.Seen seen = s.fake.seen().getFirst();
    assertThat(seen.q("output_format")).isEqualTo("mp3_44100_128");
    assertThat(seen.header("xi-api-key")).isEqualTo(Stand.KEY);
  }

  @Test
  void geminiStreamsPcmFromItsEventsWithAnOpenWavHeader() throws Exception {
    String a = Base64.getEncoder().encodeToString("pcm-1/".getBytes(StandardCharsets.UTF_8));
    String b = Base64.getEncoder().encodeToString("pcm-2".getBytes(StandardCharsets.UTF_8));
    String sse =
        "event: interaction.created\ndata: {\"event_type\":\"interaction.created\"}\n\n"
            + "data: {\"event_type\":\"step.delta\",\"index\":0,\"delta\":{\"type\":\"audio\",\"mime_type\":\"audio/l16\",\"data\":\"" + a + "\"}}\n\n"
            + "data: {\"event_type\":\"step.delta\",\"index\":0,\"delta\":{\"type\":\"audio\",\"mime_type\":\"audio/l16\",\"data\":\"" + b + "\"}}\n\n"
            + "data: {\"event_type\":\"interaction.completed\"}\n\n";
    s.fake.on(
        "POST",
        "/v1beta/interactions",
        r -> Answer.status(200, sse).header("Content-Type", "text/event-stream"));
    JsonNode c = collected(run(s.gemini(), Map.of("format", "wav"), 2, true));
    byte[] all = Base64.getDecoder().decode(c.path("base64").asString());
    assertThat(new String(all, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("RIFF");
    assertThat(new String(all, 44, all.length - 44, StandardCharsets.UTF_8)).isEqualTo("pcm-1/pcm-2");
    JsonNode body = Stand.body(s.fake.seen().getFirst());
    assertThat(body.path("stream").asBoolean()).isTrue();
    assertThat(body.path("response_format").path("mime_type").asString()).isEqualTo("audio/l16");
  }

  @Test
  void aRefusalBeforeTheFirstByteGoesToTheErrorOutputInTheProvidersWords() throws Exception {
    s.fake.on(
        "POST",
        "/v1/audio/speech",
        r -> Answer.status(401, "{\"error\":{\"message\":\"Incorrect API key provided\"}}")
            .header("Content-Type", "application/json"));
    List<SmallServer.Arrived> arrived = run(s.openAi(), Map.of("model", "m"), 1, true);
    assertThat(arrived).hasSize(1);
    assertThat(arrived.getFirst().payload().path("refused").asString())
        .contains("Incorrect API key provided")
        .doesNotContain(Stand.KEY);
  }

  /**
   * A stand-in speech server that answers chunked: {@code chunks} pieces of 1 KiB, one every
   * {@code every}, then either ends or goes silent.
   */
  static com.sun.net.httpserver.HttpServer slowSpeech(int chunks, Duration every, boolean silentAfter)
      throws java.io.IOException {
    var server =
        com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
    server.createContext(
        "/v1/audio/speech",
        ex -> {
          ex.getRequestBody().readAllBytes();
          ex.getResponseHeaders().add("Content-Type", "audio/mpeg");
          ex.sendResponseHeaders(200, 0);
          try (var out = ex.getResponseBody()) {
            for (int i = 0; i < chunks; i++) {
              out.write(new byte[1024]);
              out.flush();
              Thread.sleep(every);
            }
            if (silentAfter) {
              Thread.sleep(Duration.ofSeconds(30));
            }
          } catch (InterruptedException | java.io.IOException gone) {
            // the client went away
          }
        });
    server.start();
    return server;
  }

  static LlmProvider at(com.sun.net.httpserver.HttpServer server) {
    return new LlmProvider(
        "openai", null, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", Stand.KEY,
        null, null, null, null, null);
  }

  @Test
  void aSteadyStreamLongerThanTheTimeLimitArrivesWhole() throws Exception {
    var server = slowSpeech(10, Duration.ofMillis(330), false); // 3.3 s in all, a piece every 1/3 s
    try {
      List<SmallServer.Arrived> arrived =
          run(at(server), Map.of("model", "m", "timeoutSeconds", 1), 3, true);
      assertThat(collected(arrived).path("collected").asInt()).isEqualTo(10 * 1024);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void aRemoteThatGoesSilentMidStreamIsGivenUpInTheIdleWords() throws Exception {
    var server = slowSpeech(3, Duration.ofMillis(100), true);
    try {
      List<SmallServer.Arrived> arrived =
          run(at(server), Map.of("model", "m", "timeoutSeconds", 1), 2, true);
      JsonNode ended =
          arrived.stream()
              .map(SmallServer.Arrived::payload)
              .filter(p -> p.has("status") && p.has("reason"))
              .findFirst()
              .orElseThrow(() -> new AssertionError("No ended message: " + arrived));
      assertThat(ended.path("status").asString()).isEqualTo("failed");
      assertThat(ended.path("reason").asString())
          .containsIgnoringCase("no byte came")
          .contains("the audio so far was 3 KB");
    } finally {
      server.stop(0);
    }
  }

  static int indexOfEnded(List<SmallServer.Arrived> arrived) {
    for (int i = 0; i < arrived.size(); i++) {
      JsonNode p = arrived.get(i).payload();
      if (p.has("status") && p.has("durationMs")) return i;
    }
    return -1;
  }

  // ---------------------------------------------------------------- OpenAI Realtime, streamed

  @org.junit.jupiter.api.Test
  void realtimeStreamsTheAudioWithAnOpenWavHeaderAndTheResultWithTheMatchFollows() throws Exception {
    try (StandInSocket socket = new StandInSocket()) {
      socket.script =
          m -> m.contains("\"response.create\"")
              ? StandInSocket.Reply.of(RealtimeSpeechTest.SPEAK)
              : StandInSocket.Reply.none();
      LlmProvider p = new LlmProvider("openai", null, socket.base(), Stand.KEY, null, null, null, null, null);
      List<SmallServer.Arrived> arrived = run("openai-realtime-speech", p, Map.of(), 3, true);
      JsonNode c = collected(arrived);
      byte[] all = Base64.getDecoder().decode(c.path("base64").asString());
      assertThat(all).hasSize(44 + RealtimeSpeechTest.PCM.length);
      assertThat(new String(all, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("RIFF");
      assertThat(java.util.Arrays.copyOfRange(all, 44, all.length)).isEqualTo(RealtimeSpeechTest.PCM);
      assertThat(c.path("type").asString()).isEqualTo("audio/wav");
      JsonNode r =
          arrived.stream().map(SmallServer.Arrived::payload).filter(x -> x.has("speech")).findFirst().orElseThrow()
              .path("speech");
      assertThat(r.path("streamed").asBoolean()).isTrue();
      assertThat(r.path("transcript").asString()).isEqualTo("Hello there, general Kenobi.");
      assertThat(r.path("bytes").asLong()).isEqualTo(44 + RealtimeSpeechTest.PCM.length);
      assertThat(r.path("usage").path("total_tokens").asInt()).isEqualTo(95);
      assertThat(arrived.stream().map(SmallServer.Arrived::payload).filter(x -> x.has("speech")).findFirst()
              .map(x -> arrived.stream().map(SmallServer.Arrived::payload).toList().indexOf(x)).orElseThrow())
          .isGreaterThan(indexOfEnded(arrived));
      assertThat(socket.received.stream().filter(m -> m.contains("response.create"))).hasSize(1);
    }
  }

  @org.junit.jupiter.api.Test
  void realtimeStreamedBelowTheMatchGoesToTheErrorOutputAfterTheAudio() throws Exception {
    try (StandInSocket socket = new StandInSocket()) {
      socket.script =
          m -> m.contains("\"response.create\"")
              ? StandInSocket.Reply.of(RealtimeSpeechTest.SPEAK)
              : StandInSocket.Reply.none();
      LlmProvider p = new LlmProvider("openai", null, socket.base(), Stand.KEY, null, null, null, null, null);
      // Say sends "Hello"; the voice said "Hello there, general Kenobi."
      List<SmallServer.Arrived> arrived =
          run("openai-realtime-speech", p, Map.of("minimumMatch", 0.9, "format", "pcm"), 3, true);
      assertThat(collected(arrived).path("collected").asInt()).isEqualTo(RealtimeSpeechTest.PCM.length);
      String refused =
          arrived.stream().map(SmallServer.Arrived::payload).filter(x -> x.has("refused")).findFirst()
              .orElseThrow(() -> new AssertionError(arrived.toString()))
              .path("refused").asString();
      assertThat(refused).contains("matches the text only").contains("The audio was streamed, so it may have been charged");
    }
  }

  @org.junit.jupiter.api.Test
  void realtimeStreamingWithNothingOnAudioIsRefusedAtTheDraftCheck() throws Exception {
    try (StandInSocket socket = new StandInSocket()) {
      LlmProvider p = new LlmProvider("openai", null, socket.base(), Stand.KEY, null, null, null, null, null);
      assertThat(run("openai-realtime-speech", p, Map.of(), 0, false)).isEmpty();
      assertThat(refused).contains("nothing is connected to the 'audio' stream output");
      assertThat(socket.received).isEmpty();
    }
  }
}
