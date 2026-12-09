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
 */
public final class TwoLargeImages {
  private TwoLargeImages() {}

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
        for (int i = 0; i < 2; i++) {
          Message out = h.poll("out", Duration.ofSeconds(1));
          if (out != null) {
            System.out.println("answered: " + out.payload().path("reply").path("content").asString());
            answered++;
            continue;
          }
          Message err = h.poll("error", Duration.ofSeconds(50));
          if (err == null) {
            out = h.poll("out", Duration.ofSeconds(10));
            if (out == null) {
              System.out.println("FAIL: neither an answer nor an error");
              System.exit(1);
            }
            answered++;
            continue;
          }
          System.out.println("refused: " + err.error().what());
          String w = err.error().what();
          if (!w.startsWith("Nothing was sent") && !w.contains("inboxes")) {
            System.out.println("FAIL: a refusal that is neither the node's before sending nor the inbox's");
            System.exit(1);
          }
          refused++;
        }
        long seconds = (System.nanoTime() - start) / 1_000_000_000L;
        System.out.println("answered " + answered + ", refused " + refused + ", requests " + fake.seen().size() + ", " + seconds + " s");
        if (answered == 0 || fake.seen().size() != answered || seconds > 45) {
          System.out.println("FAIL");
          System.exit(1);
        }
      }
    }
    System.exit(0);
  }
}
