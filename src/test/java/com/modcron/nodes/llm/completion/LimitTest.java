// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** LLM Completion at the smallest server's heap: large images give answers or refusals in words. */
class LimitTest {
  /** How long the 128 MB JVM may live: beyond its own failure bound (600 s), so it fails in words. */
  static final long CHILD_LIMIT_SECONDS = 900;

  @Test
  void twoTwelveMegabyteImagesAtOnceAreAnsweredOrRefusedInWordsAt512Megabytes() throws Exception {
    SmallHeap.Result r = Heap512.run(CHILD_LIMIT_SECONDS, TwoLargeImages.class);
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
    assertThat(r.output()).contains("answered");
    System.out.println(r.output());
  }

  /** The smaller-server case: best effort. */
  @Tag("below-floor")
  @Test
  void twoTwelveMegabyteImagesAtOnceAreAnsweredOrRefusedInWordsAt128Megabytes() throws Exception {
    SmallHeap.Result r = SmallHeap.run(SmallHeap.HEAP, CHILD_LIMIT_SECONDS, TwoLargeImages.class);
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
    assertThat(r.output()).contains("answered");
    System.out.println(r.output());
  }

  @Test
  void aLongStreamedReplyEndsInAResultOrInWordsAt512Megabytes() throws Exception {
    SmallHeap.Result r = Heap512.run(CHILD_LIMIT_SECONDS, LongReplyStreams.class);
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
    assertThat(r.output()).contains("long stream:").contains("long text reply:").contains("two long replies: 2 results");
    System.out.println(r.output());
  }

  /** The smaller-server case: best effort. */
  @Tag("below-floor")
  @Test
  void aLongStreamedReplyEndsInAResultOrInWordsAt128Megabytes() throws Exception {
    SmallHeap.Result r = SmallHeap.run(SmallHeap.HEAP, CHILD_LIMIT_SECONDS, LongReplyStreams.class);
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
    assertThat(r.output()).contains("long stream:").contains("long text reply:").contains("two long replies: 2 results");
    System.out.println(r.output());
  }
}
