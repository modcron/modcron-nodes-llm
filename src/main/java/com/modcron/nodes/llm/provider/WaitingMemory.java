// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import com.modcron.node.Attachment;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import java.time.Duration;

/**
 * Working memory for reading an answer once its call was sent. A first reservation, made while the
 * node holds none, waits up to {@code wait} for room (alone past the share once nothing else is
 * held), since the call is already carried out and its answer must not be dropped only because
 * other nodes hold the memory at that moment. A lease that holds memory never waits to grow: it is
 * given more at once or refused, so two nodes never each wait for what the other holds.
 */
public final class WaitingMemory implements NodeMemory {
  private final NodeMemory server;
  private final Duration wait;

  public WaitingMemory(NodeMemory server, Duration wait) {
    this.server = server;
    this.wait = wait;
  }

  @Override
  public MemoryLease reserve(long bytes) throws Overloaded {
    MemoryLease l;
    try {
      l = server.reserve(bytes);
    } catch (Overloaded noRoomNow) {
      l = server.reserve(bytes, wait);
    }
    return lease(l, wait, server);
  }

  @Override
  public MemoryLease reserve(long bytes, Duration w) throws Overloaded {
    return lease(server.reserve(bytes, w), wait, server);
  }



  @Override
  public long share() {
    return server.share();
  }

  /** {@code lease}, which grows at once or not at all, whatever its caller asks. */
  public static MemoryLease lease(MemoryLease lease, Duration wait, NodeMemory server) {
    return new MemoryLease() {
      @Override
      public long bytes() {
        return lease.bytes();
      }

      @Override
      public void grow(long more) throws Overloaded {
        lease.grow(more); // it holds memory: never waits for more
      }

      @Override
      public void grow(long more, Duration ignored) throws Overloaded {
        grow(more);
      }

      @Override
      public Attachment attachment(String name, String contentType, byte[] bytes) {
        return lease.attachment(name, contentType, bytes);
      }

      @Override
      public void close() {
        lease.close();
      }
    };
  }
}
