// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.node.Message;
import com.modcron.nodes.llm.provider.LlmProvider;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.Map;

/**
 * The limit test's work, run by {@link LimitTest} in a JVM of its own at 128 MB on the smallest
 * server's working memory: two calls at once, each with a 12 MiB image (16.8 MB of base64 in its
 * request), against a stand-in that answers at once. Each must be answered, or refused in words
 * with nothing sent; never a wait for the time limit, never an exit. Exits 0 when so, 1 otherwise.
 *
 * <p>Each wait ends when a message arrives on either output. {@link #FAILURE_BOUND} only says when
 * to give up and fail; it is not how long the work may take: on a slow or loaded machine the
 * uploads and the base64 are just slower. A wait for the node's time limit shows in words (a
 * refusal that does not start "Nothing was sent"), which fails on its own.
 */
public final class TwoLargeImages {
  /** When a missing result counts as a failure: far beyond any real run, so never a race. */
  static final Duration FAILURE_BOUND = Duration.ofSeconds(600);

  private TwoLargeImages() {}

  /** The next message on 'out' or 'error', whichever comes first; null after the failure bound. */
  static Message next(NodeHarness h, long deadline) {
    while (System.nanoTime() < deadline) {
      Message m = h.poll("out", Duration.ofMillis(100));
      if (m != null) return m;
      m = h.poll("error", Duration.ofMillis(100));
      if (m != null) return m;
    }
    return null;
  }

  public static void main(String[] args) throws Exception {
    byte[] image = new byte[12 * 1024 * 1024];
    image[0] = (byte) 0x89;
    image[1] = 'P';
    image[2] = 'N';
    image[3] = 'G';
    long start = System.nanoTime();
    try (FakeService fake = FakeService.start()) {
      fake.keepBodies(1024);
      fake.on("POST", "/v1/chat/completions", s -> Answer.json(
          "{\"model\":\"m\",\"choices\":[{\"message\":{\"content\":\"seen " + s.size() + " bytes\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}"));
      LlmProvider p = new LlmProvider("custom", "openai", fake.base() + "/v1", "k", null, null, null, null, null);
      try (NodeHarness h =
          NodeHarness.of(LlmCompletion.class)
              .config(Map.of("provider", "llm", "model", "m", "userPrompt", "What is this?", "attachments", "all", "timeoutSeconds", 60))
              .service("llm", p)
              .smallestServer()
              .workers(2)
              .start()) {
        for (int i = 0; i < 2; i++) {
          Message m = h.message("{\"n\":" + i + "}").withAttachment("photo" + i, "image/png", image);
          h.send(m);
        }
        int answered = 0;
        int refused = 0;
        long deadline = System.nanoTime() + FAILURE_BOUND.toNanos();
        for (int i = 0; i < 2; i++) {
          Message m = next(h, deadline);
          long at = (System.nanoTime() - start) / 1_000_000L;
          if (m == null) {
            System.out.println("FAIL: neither an answer nor an error within " + FAILURE_BOUND.toSeconds() + " s");
            System.exit(1);
          }
          if (m.error() == null) {
            System.out.println("answered at " + at + " ms: " + m.payload().path("reply").path("content").asString());
            answered++;
            continue;
          }
          String w = m.error().what();
          System.out.println("refused at " + at + " ms: " + w);
          if (!w.startsWith("Nothing was sent") && !w.contains("inboxes")) {
            System.out.println("FAIL: a refusal that is neither the node's before sending nor the inbox's");
            System.exit(1);
          }
          refused++;
        }
        long seconds = (System.nanoTime() - start) / 1_000_000_000L;
        System.out.println("answered " + answered + ", refused " + refused + ", requests " + fake.seen().size() + ", " + seconds + " s");
        if (answered == 0 || fake.seen().size() != answered) {
          System.out.println("FAIL");
          System.exit(1);
        }
      }
    }
    System.exit(0);
  }
}
