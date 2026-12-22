// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Streamed calls at the smallest server's heap: events at the limit read, one over it refused. */
class StreamLimitTest {
  /** How long the 128 MB JVM may live: beyond its own failure bound (600 s), so it fails in words. */
  static final long CHILD_LIMIT_SECONDS = 900;

  @Test
  void twoStreamsOfEventsAtTheLimitAndOneOverItAt512Megabytes() throws Exception {
    SmallHeap.Result r = Heap512.run(CHILD_LIMIT_SECONDS, TwoStreams.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  /** The smaller-server case: best effort. */
  @Tag("below-floor")
  @Test
  void twoStreamsOfEventsAtTheLimitAndOneOverItAt128Megabytes() throws Exception {
    SmallHeap.Result r = SmallHeap.run(SmallHeap.HEAP, CHILD_LIMIT_SECONDS, TwoStreams.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
