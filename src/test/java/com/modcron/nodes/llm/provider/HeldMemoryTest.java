// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.MemoryLease;
import com.modcron.node.NodeError;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class HeldMemoryTest {
  static final String SERVER_WORDS =
      "stt in flow f asked for 0.0 MiB of working memory; 20.0 MiB is held by tts in flow f, given"
          + " alone past the 16.0 MiB share. Try again when they finish, or give the server more memory"
          + " (a larger container, or -Xmx).";

  /** A server with no room at all. */
  static final NodeMemory FULL =
      new NodeMemory() {
        @Override
        public MemoryLease reserve(long bytes) throws Overloaded {
          throw new Overloaded(SERVER_WORDS);
        }

        @Override
        public MemoryLease reserve(long bytes, Duration wait) throws Overloaded {
          throw new Overloaded(SERVER_WORDS);
        }

        @Override
        public long share() {
          return 16L << 20;
        }
      };

  @Test
  void afterASendTheServersWordsLoseTheirAdviceToTryAgain() {
    String w = HeldMemory.afterSent(new Overloaded(SERVER_WORDS));
    assertThat(w).doesNotContainIgnoringCase("try again").contains("held by tts").contains("Give the server more memory");
  }

  @Test
  void whatIsHeldBeforeTheSendServesTheAnswerWhenTheServerHasNoRoom() throws Exception {
    try (HeldMemory m = new HeldMemory(NodeMemory.UNCOUNTED, Duration.ofSeconds(1))) {
      m.hold(1024, Duration.ofSeconds(1));
      try (MemoryLease answer = m.reserve(1000)) {
        assertThat(answer.bytes()).isEqualTo(1000);
      }
    }
    try (HeldMemory m = new HeldMemory(FULL, Duration.ofSeconds(1))) {
      assertThatThrownBy(() -> m.hold(1024, Duration.ofSeconds(1)))
          .isInstanceOf(NodeError.class)
          .hasMessageStartingWith("Nothing was sent");
    }
  }
}
