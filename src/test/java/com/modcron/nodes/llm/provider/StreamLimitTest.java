// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Test;

/** Streamed calls at the smallest server's heap: events at the limit read, one over it refused. */
class StreamLimitTest {
  @Test
  void twoStreamsOfEventsAtTheLimitAndOneOverItAt128Megabytes() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoStreams.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
