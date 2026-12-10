// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.engine.configuration.Connection;
import com.modcron.engine.configuration.Flow;
import com.modcron.engine.configuration.Node;
import com.modcron.engine.configuration.StreamConnection;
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
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * LLM Completion in a real engine: Ask sends one message, the node's 'reply' stream goes to Drain
 * (which counts it and keeps its first 64 KiB, so a long stream is never held), and Catch notes
 * everything that arrives: the result on 'out', errors, the stream's 'ended' and Drain's count.
 */
public final class StreamRig {
  private StreamRig() {}

  /**
   * Once the deploy is done ({@link #GO}), sends one message. Not at its own start: during a deploy
   * a node started earlier may see its stream output as not connected while the reader is not
   * started yet.
   */
  @NodeType(id = "llm-test-ask", name = "Ask", category = "triggers")
  public static class Ask implements TriggerNode<Ask.Config> {
    public record Config(@Field String note) {}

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
                host.emit("out", host.newMessage(host.json().objectNode().put("name", "Ada").put("text", "Ada")));
              });
    }
  }

  /** Reads a stream to its end, counting it; keeps only its first 64 KiB. */
  @NodeType(id = "llm-test-drain", name = "Drain", category = "general", streamInputs = {"in"})
  public static class Drain implements ProcessNode<Drain.Config>, StreamNode<Drain.Config> {
    public record Config(@Field String note) {}

    static final int KEEP = 64 * 1024;

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      return Outputs.none();
    }

    @Override
    public void onStream(StreamIn in, StreamOuts outs, StreamHost<Config> host) throws Exception {
      byte[] buf = new byte[64 * 1024];
      java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
      long n = 0;
      try (InputStream body = in.body()) {
        for (int r = body.read(buf); r >= 0; r = body.read(buf)) {
          if (head.size() < KEEP) {
            head.write(buf, 0, Math.min(r, KEEP - head.size()));
          }
          n += r;
        }
      }
      host.send(
          "out",
          in.origin()
              .withPayload(
                  host.json()
                      .objectNode()
                      .put("collected", n)
                      .put("type", in.info().contentType())
                      .put("head", head.toString(StandardCharsets.UTF_8))));
    }
  }

  /** What arrived at Catch, in order: the payload, or {"refused": words} for an error. */
  public static final List<JsonNode> ARRIVED = new java.util.concurrent.CopyOnWriteArrayList<>();

  @NodeType(id = "llm-test-catch", name = "Catch", category = "general")
  public static class Catch implements ProcessNode<Catch.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      ARRIVED.add(
          in.error() == null
              ? in.payload()
              : host.json().objectNode().put("refused", in.error().what()));
      return Outputs.none();
    }
  }

  static Node node(String id, String type, Map<String, ?> config) {
    return new Node(id, null, id, type, JsonMapper.shared().valueToTree(config), null, null);
  }

  static Connection wire(String from, String out, String to) {
    return new Connection(from + "-" + out + "-" + to, new Connection.From(from, out), new Connection.To(to));
  }

  /** What a run gave: what arrived, or the draft check's words when the deploy was refused. */
  public record Run(List<JsonNode> arrived, String refused) {
    public JsonNode collected() {
      return find("collected");
    }

    public JsonNode result() {
      return find("reply");
    }

    public JsonNode error() {
      return find("refused");
    }

    public JsonNode ended() {
      return arrived.stream().filter(p -> p.has("status") && p.has("durationMs")).findFirst().orElse(null);
    }

    public JsonNode find(String field) {
      return arrived.stream().filter(p -> p.has(field)).findFirst().orElse(null);
    }

    public int indexOf(JsonNode p) {
      return arrived.indexOf(p);
    }
  }

  /**
   * Runs Ask -> LLM Completion (Answer as: stream) -> Catch, 'reply' to Drain (unless {@code
   * connect} is false), until {@code expect} messages arrived or {@code wait} has passed.
   */
  static Run run(LlmProvider p, Map<String, Object> config, int expect, boolean connect, Duration wait)
      throws Exception {
    Map<String, Object> c = new HashMap<>();
    c.put("model", "m-1");
    c.put("userPrompt", "Hello {{payload.name}}");
    c.put("answerAs", "stream");
    c.putAll(config);
    return run(LlmCompletion.class, "llm-completion", LlmCompletion.REPLY, p, c, expect, connect, wait);
  }

  /**
   * Runs Ask -> the node of {@code type} (its class {@code node}) -> Catch, its stream output
   * {@code output} to Drain (unless {@code connect} is false). Ask's message is {"name": "Ada",
   * "text": "Ada"}.
   */
  public static Run run(
      Class<?> nodeClass,
      String type,
      String output,
      LlmProvider p,
      Map<String, Object> config,
      int expect,
      boolean connect,
      Duration wait)
      throws Exception {
    return run(nodeClass, type, output, p, config, expect, connect, wait, 1);
  }

  /** As above with {@code copies} such nodes side by side, each with its own Drain, Ask feeding all. */
  public static Run run(
      Class<?> nodeClass,
      String type,
      String output,
      LlmProvider p,
      Map<String, Object> config,
      int expect,
      boolean connect,
      Duration wait,
      int copies)
      throws Exception {
    ARRIVED.clear();
    Ask.GO = new java.util.concurrent.CountDownLatch(1);
    try (SmallServer server =
        SmallServer.start(nodeClass, LlmProvider.class, Ask.class, Drain.class, Catch.class)) {
      server.service("p", p);
      server.deploy();
      Map<String, Object> c = new HashMap<>(config);
      c.put("provider", "p");
      List<Node> nodes = new ArrayList<>(List.of(node("ask", "llm-test-ask", Map.of()), node("catch", "llm-test-catch", Map.of())));
      List<Connection> wires = new ArrayList<>();
      List<StreamConnection> streams = new ArrayList<>();
      for (int k = 0; k < copies; k++) {
        String llm = k == 0 ? "llm" : "llm" + k;
        String drain = k == 0 ? "drain" : "drain" + k;
        nodes.add(node(llm, type, c));
        nodes.add(node(drain, "llm-test-drain", Map.of()));
        wires.addAll(
            List.of(
                wire("ask", "out", llm),
                wire(llm, "out", "catch"),
                wire(llm, "error", "catch"),
                wire(llm, "ended", "catch"),
                wire(drain, "out", "catch")));
        if (connect) {
          streams.add(
              new StreamConnection(
                  llm + "-reply-" + drain,
                  new StreamConnection.From(llm, output),
                  new StreamConnection.To(drain, "in"),
                  null));
        }
      }
      server
          .engine()
          .configure()
          .putFlow(new Flow("ask", "default", "ask", "", nodes, wires, List.of(), List.of(), null, "", streams));
      try {
        server.engine().configure().deploy("test");
      } catch (com.modcron.engine.DraftInvalid e) {
        return new Run(List.of(), e.problems().toString());
      }
      Ask.GO.countDown();
      long end = System.nanoTime() + wait.toNanos();
      while (ARRIVED.size() < expect && System.nanoTime() < end) {
        Thread.sleep(20);
      }
      Thread.sleep(200);
      return new Run(List.copyOf(ARRIVED), null);
    }
  }
}
