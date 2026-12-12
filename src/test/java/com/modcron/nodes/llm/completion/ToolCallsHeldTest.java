// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Attachment;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** A round's results held from arrival, handed over, and nothing held after the run. */
class ToolCallsHeldTest {

  /** A working memory of {@code room} bytes that counts what is held. */
  static final class Counted implements NodeMemory {
    final AtomicLong held = new AtomicLong();
    final long room;

    Counted(long room) {
      this.room = room;
    }

    @Override
    public MemoryLease reserve(long bytes) throws Overloaded {
      if (held.get() + bytes > room) {
        throw new Overloaded("no room for " + bytes + " bytes");
      }
      held.addAndGet(bytes);
      return new MemoryLease() {
        long mine = bytes;

        @Override
        public long bytes() {
          return mine;
        }

        @Override
        public void grow(long more) {
          held.addAndGet(more);
          mine += more;
        }

        @Override
        public Attachment attachment(String name, String contentType, byte[] b) {
          throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
          held.addAndGet(-mine);
          mine = 0;
        }
      };
    }

    @Override
    public MemoryLease reserve(long bytes, Duration wait) throws Overloaded {
      return reserve(bytes);
    }
  }

  @Test
  void resultsAreHeldUntilSettledAndALateAnswerAfterTheRunHoldsNothing() {
    Counted memory = new Counted(1_000_000);
    ToolCalls.Held held = new ToolCalls.Held(memory);

    assertThat(held.hold("x".repeat(1000))).isTrue();
    assertThat(memory.held.get()).isGreaterThan(0);
    held.release(); // handed to the conversation before the next model call
    assertThat(memory.held.get()).isZero();

    assertThat(held.hold("y".repeat(1000))).isTrue();
    held.close(); // the run ended, a call still out
    assertThat(memory.held.get()).isZero();

    // the late answer of that call: read by nobody, so nothing is held, and nothing is left behind
    assertThat(held.hold("z".repeat(100_000))).isTrue();
    assertThat(memory.held.get()).isZero();
    assertThat(held.bytes()).isZero();
  }

  @Test
  void aResultWithNoRoomIsNotHeldAndSaysSo() {
    Counted memory = new Counted(10_000);
    ToolCalls.Held held = new ToolCalls.Held(memory);
    assertThat(held.hold("x".repeat(100_000))).isFalse();
    assertThat(memory.held.get()).isZero();
    assertThat(ToolCalls.noRoomWords("fetch", 100_000))
        .isEqualTo("fetch's result (97.7 KB) could not be taken: there is no room in this server's working"
            + " memory now. It was carried out; ask for less, or for a part of it.");
  }
}
