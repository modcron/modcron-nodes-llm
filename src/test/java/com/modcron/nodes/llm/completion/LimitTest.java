// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Test;

/** LLM Completion at the smallest server's heap: large images give answers or refusals in words. */
class LimitTest {
  @Test
  void twoTwelveMegabyteImagesAtOnceAreAnsweredOrRefusedInWordsAt128Megabytes() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoLargeImages.class);
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
    assertThat(r.output()).contains("answered");
    System.out.println(r.output());
  }
}
