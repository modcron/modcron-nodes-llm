// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static com.modcron.nodes.llm.completion.AgentFlowTest.JSON;
import static com.modcron.nodes.llm.completion.AgentFlowTest.agent;
import static com.modcron.nodes.llm.completion.AgentFlowTest.answer;
import static com.modcron.nodes.llm.completion.AgentFlowTest.calls;
import static com.modcron.nodes.llm.completion.AgentFlowTest.chat;
import static com.modcron.nodes.llm.completion.AgentFlowTest.node;
import static com.modcron.nodes.llm.completion.AgentFlowTest.seen;
import static com.modcron.nodes.llm.completion.AgentFlowTest.wire;
import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.configuration.Flow;
import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.nodes.llm.provider.LlmProvider;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * At a small server's memory (own JVM, 128 MB heap, Serial; see the pom's small-heap
 * run): two tools at once each ending with a large result (8 MiB of text in an object, as an HTTP
 * Request's answer would be) give the model the first 64 KB of each, told it was cut; the server
 * stays up and the run answers.
 */
class ToolResultSmallHeapTest {

  /** Makes a large result: {"body": 8 MiB of text}. */
  @NodeType(id = "t-big", name = "Big", workers = 32) // results made at once, as a busy server would
  public static class Big implements ProcessNode<Big.Config> {
    public record Config(@Field(label = "MiB") Integer mib, @Field(label = "KiB") Integer kib) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      Config c = host.config();
      String body = "x".repeat(c.kib() != null ? c.kib() * 1024 : c.mib() * 1024 * 1024);
      return Outputs.to("out", in.withPayload(JSON.createObjectNode().put("body", body)));
    }
  }

  @Test
  void twoLargeResultsAtOnceAreCutAndTheRunAnswers() throws Exception {
    AgentFlowTest.SEEN.clear();
    try (FakeService fake = FakeService.start()) {
      AtomicInteger n = new AtomicInteger();
      String[] script = {
        calls("c1", "fetch", "{}", "c2", "fetch", "{}"), answer("Both were long.")
      };
      fake.on("POST", "/v1/chat/completions",
          s -> Answer.json(script[Math.min(n.getAndIncrement(), 1)].replace('\'', '"')));
      Engine engine =
          Engine.builder()
              .classPathNodeTypes(false)
              .nodeTypes(Agent.class, AgentTool.class, ToolResult.class, LlmProvider.class,
                  AgentFlowTest.Manual.class, AgentFlowTest.Collect.class, Big.class)
              .workBytes(48L * 1024 * 1024, 16L * 1024 * 1024)
              .build();
      try {
        engine.start();
        engine.configure().putService("default", "llm", "llm-provider", JSON.readTree(
            "{\"preset\":\"custom\",\"style\":\"openai\",\"baseUrl\":\"" + fake.base() + "/v1\"}"));
        engine.configure().putFlow(chat("default", agent("['tb']", "")));
        engine.configure().putFlow(new Flow(
            "f-tb", "default", "tool fetch", "",
            List.of(
                node("tb", "agent-tool", "{'name':'fetch','description':'A long page'}"),
                node("tb-big", "t-big", "{'mib':8}"),
                node("tb-r", "tool-result", "{}")),
            List.of(wire("tb", "out", "tb-big"), wire("tb-big", "out", "tb-r")),
            List.of()));
        engine.configure().deploy("test");
        engine.operate().trigger("default", "m", JSON.readTree("{\"question\":\"Read both\"}"), null, null);

        Message got = seen("got").poll(60, TimeUnit.SECONDS);
        assertThat(got).as("err: %s", seen("err").peek()).isNotNull();
        assertThat(got.payload().path("answer").asString()).isEqualTo("Both were long.");
        JsonNode second = JSON.readTree(fake.seen().get(1).text());
        int tools = 0;
        for (JsonNode m : second.path("messages")) {
          if (m.path("role").asString().equals("tool")) {
            tools++;
            String content = m.path("content").asString();
            assertThat(content).endsWith("\n(cut at 64.0 KB of 8.0 MB)");
            assertThat(content.length()).isLessThan(70 * 1024);
          }
        }
        assertThat(tools).isEqualTo(2);
      } finally {
        engine.close();
      }
    }
  }

  /**
   * The Agent's 16 workers at once, each sixteen calls in one round, each result kept
   * whole up to Largest result (1,024 KB): 256 MiB of results against 48 MiB of working memory and
   * a 128 MB heap. Every result is held in working memory from its arrival; what does not fit is
   * told to the model in words, or the run ends in words about memory; the server stays up (this
   * JVM exits on OutOfMemoryError, which fails the run; without the holds it does). Prints how each
   * run ended and what the model saw.
   */
  @Test
  void sixteenRunsOfSixteenOneMiBResultsAtOnceEndInWordsAndNeverEndTheServer() throws Exception {
    // the worst case: the Agent's 16 workers, each a round of 16 results of 1 MiB:
    // 256 MiB of text against a 128 MB heap, so without the holds this JVM ends (OutOfMemoryError)
    java.util.Map<String, Integer> kinds = runs(16, 1024, 1024);
    // 16 × 16 × 1 MiB cannot be held: what the model saw (if anything) is whole or in words
    assertThat(kinds.keySet()).isSubsetOf("whole", "no room", "no result in time", "lost, may have acted");
  }

  /**
   * As above with 256 KiB results (4 × 16 × 256 KiB = 16 MiB of results): at least one run gets
   * its round to the model, each result whole or "no room" in words, never lost silently.
   */
  @Test
  void fourRunsOfSixteenQuarterMiBResultsAtOnceReachTheModelWholeOrInWords() throws Exception {
    java.util.Map<String, Integer> kinds = runs(4, 256, 256);
    assertThat(kinds.values().stream().mapToInt(Integer::intValue).sum())
        .as("the model saw the results of at least one run: %s", kinds)
        .isGreaterThanOrEqualTo(16);
  }

  private static java.util.Map<String, Integer> runs(int runs, int kib, int maxKb) throws Exception {
    AgentFlowTest.SEEN.clear();
    try (FakeService fake = FakeService.start()) {
      String[] ids = new String[48];
      for (int i = 0; i < 16; i++) {
        ids[3 * i] = "c" + i;
        ids[3 * i + 1] = "fetch";
        ids[3 * i + 2] = "{}";
      }
      String first = calls(ids);
      // per run: the sixteen calls first, the answer once the request carries tool results
      fake.on("POST", "/v1/chat/completions",
          r -> Answer.json((r.text().contains("\"role\":\"tool\"") ? answer("Read them.") : first)
              .replace('\'', '"')));
      Engine engine =
          Engine.builder()
              .classPathNodeTypes(false)
              .nodeTypes(Agent.class, AgentTool.class, ToolResult.class, LlmProvider.class,
                  AgentFlowTest.Manual.class, AgentFlowTest.Collect.class, Big.class)
              .workBytes(48L * 1024 * 1024, 16L * 1024 * 1024)
              .build();
      try {
        engine.start();
        engine.configure().putService("default", "llm", "llm-provider", JSON.readTree(
            "{\"preset\":\"custom\",\"style\":\"openai\",\"baseUrl\":\"" + fake.base() + "/v1\"}"));
        engine.configure().putFlow(chat("default", agent("['tb']", "")));
        engine.configure().putFlow(new Flow(
            "f-tb", "default", "tool fetch", "",
            List.of(
                node("tb", "agent-tool", "{'name':'fetch','description':'A long page'}"),
                node("tb-big", "t-big", "{'kib':" + kib + "}"),
                node("tb-r", "tool-result", "{'maxKb':" + maxKb + "}")),
            List.of(wire("tb", "out", "tb-big"), wire("tb-big", "out", "tb-r")),
            List.of()));
        engine.configure().deploy("test");
        long start = System.nanoTime();
        for (int i = 0; i < runs; i++) {
          engine.operate().trigger("default", "m", JSON.readTree("{\"question\":\"Read all\"}"), null, null);
        }

        long until = start + TimeUnit.SECONDS.toNanos(150);
        List<String> endings = new java.util.ArrayList<>();
        while (endings.size() < runs && System.nanoTime() < until) {
          Message got = seen("got").poll(200, TimeUnit.MILLISECONDS);
          Message err = seen("err").poll();
          long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
          if (err != null) {
            endings.add(ms + " ms, error: " + err.error().what());
            assertThat(err.error().what()).as("a run that ends, ends in words about memory").containsIgnoringCase("memory");
          }
          if (got != null) {
            endings.add(ms + " ms, answer: " + got.payload().path("answer").asString());
          }
        }
        System.out.println(runs + " runs × 16 results of " + kib + " KiB, how they ended:");
        endings.forEach(e -> System.out.println("  " + e));
        assertThat(endings).as("all runs ended").hasSize(runs);
        // every request that carried results carried each whole, or in words why not
        java.util.Map<String, Integer> kinds = new java.util.TreeMap<>();
        for (var req : fake.seen()) {
          JsonNode body = JSON.readTree(req.text());
          int tools = 0;
          for (JsonNode m : body.path("messages")) {
            if (m.path("role").asString().equals("tool")) {
              tools++;
              String content = m.path("content").asString();
              String kind = content.length() >= kib * 1024 ? "whole"
                  : content.toLowerCase(java.util.Locale.ROOT).contains("working memory") ? "no room"
                  : content.contains("gave no result within") ? "no result in time"
                  // lost after it was handed over: said so, never sent again
                  : content.contains("may have been carried out") ? "lost, may have acted"
                  : null;
              assertThat(kind)
                  .as("a result whole, or in words why not: %s", content.substring(0, Math.min(300, content.length())))
                  .isNotNull();
              kinds.merge(kind, 1, Integer::sum);
            }
          }
          assertThat(tools).isIn(0, 16);
        }
        System.out.println("  the results the model saw: " + kinds + " (requests: " + fake.seen().size() + ")");
        // the server is still up: a small run goes through
        engine.configure().putFlow(chat("default", agent("[]", "")));
        engine.configure().deploy("test");
        fake.on("POST", "/v1/chat/completions", s -> Answer.json(answer("Up.").replace('\'', '"')));
        engine.operate().trigger("default", "m", JSON.readTree("{\"question\":\"Up?\"}"), null, null);
        Message up = seen("got").poll(30, TimeUnit.SECONDS);
        assertThat(up).as("the server still answers a small run").isNotNull();
        assertThat(up.payload().path("answer").asString()).isEqualTo("Up.");
        return kinds;
      } finally {
        engine.close();
      }
    }
  }
}
