// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The limit test: on the smallest server (a 128 MB heap, working memory as a server sizes it), two
 * at once, a 24 MB recording transcribed and 20 MiB of speech read, end in results or refusals in
 * words, never an exit.
 */
class LimitTest {

  /** How long the 128 MB JVM may live: beyond its own failure bound (600 s), so it fails in words. */
  static final long CHILD_LIMIT_SECONDS = 900;

  @Test
  void a24MbRecordingAnd20MbOfSpeechAtOnceOnAHeapAt512Megabytes() throws Exception {
    SmallHeap.Result r = Heap512.run(CHILD_LIMIT_SECONDS, TwoAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  /** The smaller-server case: best effort. */
  @Tag("below-floor")
  @Test
  void a24MbRecordingAnd20MibOfSpeechAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(SmallHeap.HEAP, CHILD_LIMIT_SECONDS, TwoAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Test
  void aLongStreamOfGeminiSpeechPassesWholeOnAHeapAt512Megabytes() throws Exception {
    SmallHeap.Result r = Heap512.run(CHILD_LIMIT_SECONDS, LongSpeechStream.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
    assertThat(r.output()).contains("long speech:");
  }

  /** The smaller-server case: best effort. */
  @Tag("below-floor")
  @Test
  void aLongStreamOfGeminiSpeechPassesWholeOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(SmallHeap.HEAP, CHILD_LIMIT_SECONDS, LongSpeechStream.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
    assertThat(r.output()).contains("long speech:");
  }

  @Test
  void twoRealtimeSessionsOf110SecondsAtOnceOnAHeapAt512Megabytes() throws Exception {
    SmallHeap.Result r = Heap512.run(CHILD_LIMIT_SECONDS, RealtimeTwoAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  /** The smaller-server case: best effort. */
  @Tag("below-floor")
  @Test
  void twoRealtimeSessionsOf110SecondsAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(SmallHeap.HEAP, CHILD_LIMIT_SECONDS, RealtimeTwoAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
