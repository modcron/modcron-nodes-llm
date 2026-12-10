// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.nodes.llm.provider.LlmProvider;
import java.time.Duration;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The long-stream limit test's work, run by {@link LimitTest} in a JVM of its own at 128 MB on the
 * smallest server: LLM Completion with Answer as stream, in a real engine, the 'reply' stream read
 * by a node that counts it and holds none of it.
 *
 * <ol>
 *   <li>256 MiB of provider events, each with 16 KiB of fields the reply does not use and one
 *       character of text: every byte passes through, and the result (16 384 characters) follows
 *       the end.
 *   <li>A reply whose text never stops (16 KiB of text per event, 256 MiB offered): it is ended in
 *       words (the 10 MB reply limit, or no working memory for more), the stream fails, the message
 *       goes to the error output saying the call may have been charged, and the provider is cut.
 * </ol>
 *
 * Never an out-of-memory, never a hang. Exits 0 when so, 1 otherwise. {@link #FAILURE_BOUND} only
 * says when a missing result counts as a failure; it is not a time the work must beat.
 */
public final class LongReplyStreams {
  static final Duration FAILURE_BOUND = Duration.ofSeconds(600);

  static final int PAD = 16 * 1024;
  static final long EVENTS = 256L * 1024 * 1024 / PAD;

  private LongReplyStreams() {}

  static String chunk(String content, String pad) {
    return "data: {\"model\":\"m-1\",\"pad\":\""
        + pad
        + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\""
        + content
        + "\"}}]}\n\n";
  }

  static final String END =
      "data: {\"model\":\"m-1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
          + "data: {\"model\":\"m-1\",\"choices\":[],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":"
          + EVENTS
          + "}}\n\n"
          + "data: [DONE]\n\n";

  static void fail(String why) {
    System.out.println("FAIL: " + why);
    System.exit(1);
  }

  public static void main(String[] args) throws Exception {
    long start = System.nanoTime();
    String pad = "p".repeat(PAD);
    // 1. long, the reply small
    try (LongStandIn s = new LongStandIn("/v1/chat/completions", EVENTS, i -> chunk("x", pad), END)) {
      LlmProvider p = new LlmProvider("custom", "openai", s.base("/v1"), "k", null, null, null, null, null);
      StreamRig.Run r =
          StreamRig.run(p, Map.of("streamCarries", "provider events", "timeoutSeconds", 60), 3, true, FAILURE_BOUND);
      JsonNode result = r.result();
      if (result == null) fail("no result after the long stream: " + r.arrived());
      long collected = r.collected() == null ? -1 : r.collected().path("collected").asLong();
      int length = result.path("reply").path("content").asString("").length();
      System.out.println(
          "long stream: " + collected + " bytes passed on of " + s.sent.get() + " sent; reply " + length
              + " characters; " + (System.nanoTime() - start) / 1_000_000L + " ms");
      if (collected != s.sent.get() || length != EVENTS) fail("not every byte, or not the whole reply");
      if (r.indexOf(result) < r.indexOf(r.ended())) fail("the result came before the stream's end");
    }
    // 2. a reply of 256 MiB of text, longer than the 10 MB a result keeps: streamed whole, the
    // result says its text was not kept
    long second = System.nanoTime();
    String text = "t".repeat(PAD);
    try (LongStandIn s = new LongStandIn("/v1/chat/completions", EVENTS, i -> chunk(text, ""), END)) {
      LlmProvider p = new LlmProvider("custom", "openai", s.base("/v1"), "k", null, null, null, null, null);
      StreamRig.Run r = StreamRig.run(p, Map.of("timeoutSeconds", 60), 3, true, FAILURE_BOUND);
      JsonNode result = r.result();
      long collected = r.collected() == null ? -1 : r.collected().path("collected").asLong();
      System.out.println(
          "long text reply: " + collected + " bytes streamed of " + EVENTS * PAD + ", "
              + (System.nanoTime() - second) / 1_000_000L + " ms: "
              + (result == null ? r.arrived() : result.path("reply").path("note").asString()));
      if (result == null) fail("no result on out: " + r.arrived());
      if (collected != EVENTS * PAD) fail("not streamed whole");
      if (result.path("reply").path("textKept").asBoolean(true)) fail("the result says it kept 256 MiB of text");
      if (!result.path("reply").path("note").asString().contains("longer than the 10 MB")) fail("the words do not name the length");
    }
    // 3. two long text replies at once (64 MiB of text each, on a 16 MiB share): each keeps its
    // text while it can and never waits for the other's memory. Both stream whole; a result
    // whose text was not kept says so in words.
    long third = System.nanoTime();
    long events = 64L * 1024 * 1024 / PAD;
    try (LongStandIn s = new LongStandIn("/v1/chat/completions", events, i -> chunk(text, ""), END)) {
      LlmProvider p = new LlmProvider("custom", "openai", s.base("/v1"), "k", null, null, null, null, null);
      java.util.Map<String, Object> c = new java.util.HashMap<>();
      c.put("model", "m-1");
      c.put("userPrompt", "Hello");
      c.put("answerAs", "stream");
      c.put("timeoutSeconds", 60);
      StreamRig.Run r =
          StreamRig.run(LlmCompletion.class, "llm-completion", LlmCompletion.REPLY, p, c, 6, true, FAILURE_BOUND, 2);
      long seconds = (System.nanoTime() - third) / 1_000_000_000L;
      java.util.List<JsonNode> results = r.arrived().stream().filter(x -> x.has("reply")).toList();
      java.util.List<Long> streamed =
          r.arrived().stream().filter(x -> x.has("collected")).map(x -> x.path("collected").asLong()).toList();
      long notKept = results.stream().filter(x -> !x.path("reply").path("textKept").asBoolean(true)).count();
      System.out.println(
          "two long replies: " + results.size() + " results (" + notKept + " without their text), streamed "
              + streamed + " bytes, in " + seconds + " s"
              + (notKept > 0 ? ": " + results.stream().filter(x -> x.path("reply").has("note")).findFirst().orElseThrow().path("reply").path("note").asString() : ""));
      if (results.size() != 2) fail("not both results on out: " + r.arrived());
      if (streamed.size() != 2 || streamed.stream().anyMatch(n -> n != events * PAD)) fail("not both streamed whole: " + streamed);
      if (notKept != 2) fail("a result says it kept 64 MiB of text");
      if (seconds >= 30) fail("they waited for each other: " + seconds + " s (time limit 60 s)");
      if (r.arrived().toString().contains("No byte came")) fail("the words blame the provider: " + r.arrived());
    }
    System.out.println("streamed: " + (System.nanoTime() - start) / 1_000_000_000L + " s");
    System.exit(0);
  }
}
