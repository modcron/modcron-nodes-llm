// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.testing.NodeHarness;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A streamed call: events read as they come, 429 waited out, error words, the client let go. */
class StreamCallTest {
  FakeService fake;

  @BeforeEach
  void up() throws Exception {
    fake = FakeService.start();
  }

  @AfterEach
  void down() {
    fake.close();
  }

  /** Opens a stream to /stream and puts the SSE data lines it read into the payload. */
  @NodeType(id = "stream-call-test", name = "Stream call test")
  public static class Reader implements ProcessNode<Reader.Config> {
    public record Config(@Field(label = "P", kind = FieldKind.SERVICE, serviceType = "llm-provider") String provider) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
      List<String> data = new ArrayList<>();
      try (ProviderClient c = ProviderClient.open(host, host.config().provider());
          StreamCall s =
              StreamCall.open(
                  host, c, "/stream", "{}".getBytes(StandardCharsets.UTF_8), "application/json",
                  "text/event-stream", Duration.ofSeconds(5));
          InputStream body = s.body(Duration.ofSeconds(5))) {
        new Sse(body).read((name, d) -> data.add(name + "=" + d) || true);
      } catch (java.io.IOException e) {
        throw new NodeError(e.getMessage(), e);
      }
      return Outputs.to("out", in.withPayload(tools.jackson.databind.json.JsonMapper.shared().valueToTree(data)));
    }
  }

  NodeHarness node(String key) {
    return NodeHarness.of(Reader.class)
        .config(Map.of("provider", "p"))
        .service("p", new LlmProvider("custom", "openai", fake.base() + "/v1", key, null, null, null, null, null))
        .start();
  }

  @Test
  void eventsAreReadAndATooManyRequestsIsWaitedOutFirst() {
    AtomicInteger n = new AtomicInteger();
    fake.on("POST", "/v1/stream", s -> n.incrementAndGet() == 1
        ? Answer.status(429, "{\"error\":{\"message\":\"slow down\"}}").header("Retry-After", "0")
        : Answer.json("event: a\ndata: 1\n\ndata: 2\ndata: 3\n\n: comment\n\ndata: [DONE]\n\n"));
    try (NodeHarness h = node("sk-1")) {
      h.send("{}");
      assertThat(h.next("out").payload().toString()).isEqualTo("[\"a=1\",\"null=2\\n3\",\"null=[DONE]\"]");
    }
    assertThat(fake.seen()).hasSize(2);
    assertThat(fake.seen().get(1).header("Authorization")).isEqualTo("Bearer sk-1");
    assertThat(fake.seen().get(1).header("Accept")).isEqualTo("text/event-stream");
    assertThat(StreamCall.holders()).isZero();
  }

  @Test
  void anErrorAnswerIsInTheProvidersWordsWithoutTheKeyAndNeverSentAgain() {
    fake.on("POST", "/v1/stream", s -> Answer.status(500, "{\"error\":{\"message\":\"boom for sk-secret\"}}"));
    try (NodeHarness h = node("sk-secret")) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("answered 500: boom for ***").doesNotContain("sk-secret");
    }
    assertThat(fake.seen()).hasSize(1);
    assertThat(StreamCall.holders()).isZero();
  }

  @Test
  void aProviderNothingAnswersAtIsSaidWithItsAddressAndNoJavaName() {
    try (NodeHarness h = node("k")) {
      String address = fake.base().replace("http://", "");
      fake.close(); // nothing listens there now
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("Could not reach " + address + ": the connection was refused")
          .doesNotContain("Exception");
    }
  }

  @Test
  void aProviderThatDropsTheConnectionIsSaidInWordsAndNeverWithAJavaName() {
    fake.on("POST", "/v1/stream", s -> Answer.dropped());
    try (NodeHarness h = node("k")) {
      h.send("{}");
      assertThat(h.nextError().error().what())
          .startsWith("The call failed: the connection was closed before it answered")
          .doesNotContain("Exception")
          .doesNotContain("java.");
    }
  }

  @Test
  void aProviderThatGoesSilentIsGivenUpInWords() {
    fake.on("POST", "/v1/stream", s -> Answer.silent());
    try (NodeHarness h = node("k")) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("did not start its answer within the time limit of 5 s");
    }
    assertThat(StreamCall.holders()).isZero();
  }

  /** A stand-in that sends its answer slowly: {@code pieces} of 1 KiB every {@code gapMs}, then stops or goes silent. */
  static com.sun.net.httpserver.HttpServer drip(int pieces, long gapMs, boolean silentAfter) throws java.io.IOException {
    var server = com.sun.net.httpserver.HttpServer.create(
        new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", ex -> {
      ex.getRequestBody().readAllBytes();
      ex.sendResponseHeaders(200, 0);
      try (var o = ex.getResponseBody()) {
        for (int i = 0; i < pieces; i++) {
          o.write(new byte[1024]);
          o.flush();
          Thread.sleep(gapMs);
        }
        if (silentAfter) {
          Thread.sleep(30_000);
        }
      } catch (Exception gone) {
        // the client went away
      }
    });
    server.start();
    return server;
  }

  /** Reads /stream whole with a 1 s start limit and the given idle limit; the bytes read, or the error. */
  @NodeType(id = "stream-call-drip", name = "Drip reader")
  public static class DripReader implements ProcessNode<Reader.Config> {
    @Override
    public Outputs onMessage(Message in, NodeHost<Reader.Config> host) throws NodeError {
      long idle = in.payload().path("idle").asLong(5);
      try (ProviderClient c = ProviderClient.open(host, host.config().provider());
          StreamCall s = StreamCall.open(host, c, "/stream", "{}".getBytes(StandardCharsets.UTF_8),
              "application/json", "*/*", Duration.ofSeconds(1));
          InputStream body = s.body(Duration.ofSeconds(idle))) {
        long n = body.transferTo(java.io.OutputStream.nullOutputStream());
        return Outputs.to("out", in.withPayload(host.json().objectNode().put("bytes", n)));
      } catch (java.io.IOException e) {
        throw new NodeError(e.getMessage(), e);
      }
    }
  }

  NodeHarness dripNode(com.sun.net.httpserver.HttpServer server) {
    return NodeHarness.of(DripReader.class)
        .config(Map.of("provider", "p"))
        .service("p", new LlmProvider("custom", "openai",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "k", null, null, null, null, null))
        .start();
  }

  @Test
  void aSteadyAnswerLongerThanTheStartLimitArrivesWhole() throws Exception {
    var server = drip(10, 300, false); // 3 s of answer, a 1 s start limit
    try (NodeHarness h = dripNode(server)) {
      h.send("{}");
      assertThat(h.next("out", Duration.ofSeconds(20)).payload().path("bytes").asLong()).isEqualTo(10 * 1024);
    } finally {
      server.stop(0);
    }
    assertThat(StreamCall.holders()).isZero();
  }

  @Test
  void anAnswerThatGoesSilentIsGivenUpByTheIdleLimitInWords() throws Exception {
    var server = drip(2, 100, true);
    try (NodeHarness h = dripNode(server)) {
      h.send("{\"idle\":2}");
      assertThat(h.nextError().error().what()).isEqualTo("No byte came from the provider for 2 s: given up");
    } finally {
      server.stop(0);
    }
    assertThat(StreamCall.holders()).isZero();
  }
}
