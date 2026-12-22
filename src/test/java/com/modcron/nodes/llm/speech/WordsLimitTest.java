// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The words-to-get-right limit test: on the smallest server (a 128 MB heap), two Speech to Text
 * nodes at once with the most words ElevenLabs takes and with a million characters of words and a
 * long prompt for a model that has them in the prompt, end in transcripts or refusals in words,
 * never an exit.
 */
class WordsLimitTest {
  @Test
  void twoWithTheirWordsAtOnceOnAHeapAt512Megabytes() throws Exception {
    SmallHeap.Result r = Heap512.run(LimitTest.CHILD_LIMIT_SECONDS, TwoWithWordsAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  /** The smaller-server case: best effort. */
  @Tag("below-floor")
  @Test
  void twoWithTheirWordsAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(SmallHeap.HEAP, LimitTest.CHILD_LIMIT_SECONDS, TwoWithWordsAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
