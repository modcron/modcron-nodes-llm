// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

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
import java.util.Map;

/**
 * Run by {@link StreamLimitTest} at 128 MB: two streamed calls at once, each reading 16 events of
 * just under the 1 MiB event limit (16 MiB a stream) through StreamCall and Sse, counting them, and
 * a third whose event is over the limit, refused in words. Exits 0 when so.
 */
public final class TwoStreams {
  /** When a missing result counts as a failure (the wait ends when it arrives): never a race. */
  static final Duration FAILURE_BOUND = Duration.ofSeconds(600);

  private TwoStreams() {}

  @NodeType(id = "two-streams-counter", name = "Counter")
  public static class Counter implements ProcessNode<Counter.Config> {
    public record Config(@Field(label = "P", kind = FieldKind.SERVICE, serviceType = "llm-provider") String provider) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
      long[] seen = {0, 0};
      String path = in.payload().path("path").asString();
      try (ProviderClient c = ProviderClient.open(host, host.config().provider());
          StreamCall s = StreamCall.open(host, c, path, "{}".getBytes(StandardCharsets.UTF_8),
              "application/json", "text/event-stream", Duration.ofSeconds(30));
          InputStream body = s.body(Duration.ofSeconds(30));
          com.modcron.node.MemoryLease buffers = host.memory().reserve(0)) {
        new Sse(body, buffers).read((n, d) -> {
          seen[0]++;
          seen[1] += d.length();
          return true;
        });
      } catch (java.io.IOException e) {
        throw new NodeError(e.getMessage(), e);
      }
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("events", seen[0]).put("chars", seen[1])));
    }
  }

  public static void main(String[] args) throws Exception {
    String data = "x".repeat(Sse.MAX_EVENT - 16);
    try (FakeService fake = FakeService.start()) {
      Answer ok = Answer.json(events(data, 16)); // made once, its bytes shared by both answers
      Answer big = Answer.json("data: " + "y".repeat(Sse.MAX_EVENT + 10) + "\n\n");
      fake.keepBodies(0);
      fake.on("POST", "/v1/ok", s -> ok);
      fake.on("POST", "/v1/big", s -> big);
      LlmProvider p = new LlmProvider("custom", "openai", fake.base() + "/v1", "k", null, null, null, null, null);
      try (NodeHarness h = NodeHarness.of(Counter.class).config(Map.of("provider", "p")).service("p", p)
          .smallestServer().workers(3).start()) {
        h.send("{\"path\":\"/ok\"}");
        h.send("{\"path\":\"/ok\"}");
        h.send("{\"path\":\"/big\"}");
        for (int i = 0; i < 2; i++) {
          Message m = h.next("out", FAILURE_BOUND);
          System.out.println("read " + m.payload());
          if (m.payload().path("events").asLong() != 16) {
            System.out.println("FAIL");
            System.exit(1);
          }
        }
        String what = h.nextError().error().what();
        System.out.println("refused: " + what);
        if (!what.contains("larger than 1 MiB")) {
          System.out.println("FAIL");
          System.exit(1);
        }
      }
    }
    System.exit(0);
  }

  static String events(String data, int n) {
    StringBuilder b = new StringBuilder(n * (data.length() + 8));
    for (int i = 0; i < n; i++) {
      b.append("data: ").append(data).append("\n\n");
    }
    return b.toString();
  }
}
