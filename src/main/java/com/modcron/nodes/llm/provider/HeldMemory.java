// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import com.modcron.node.Attachment;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeError;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import java.time.Duration;

/**
 * Working memory for an answer, held from before its request is sent: the kit's client is given
 * this in place of the node's memory, so reading the answer is served from what is held, and what
 * goes beyond it is asked of the server without any wait. So once a call is sent, its answer is
 * read or refused at once, never waited for.
 */
public final class HeldMemory implements NodeMemory, AutoCloseable {
  private final NodeMemory server;
  private MemoryLease held;
  private long free;

  public HeldMemory(NodeMemory server) {
    this.server = server;
  }

  /**
   * Takes {@code bytes} now, before anything is sent.
   *
   * @throws NodeError "Nothing was sent: …" when the server has no room for it
   */
  public void hold(long bytes) throws NodeError {
    try {
      held = server.reserve(bytes);
      free = bytes;
    } catch (Overloaded o) {
      throw new NodeError("Nothing was sent: no working memory to read the answer: " + o.getMessage(), o);
    }
  }

  @Override
  public MemoryLease reserve(long bytes) throws Overloaded {
    return new Part(bytes);
  }

  /** Never waits: a call is already sent when its answer asks for memory. */
  @Override
  public MemoryLease reserve(long bytes, Duration wait) throws Overloaded {
    return new Part(bytes);
  }

  @Override
  public long share() {
    return server.share();
  }

  @Override
  public synchronized void close() {
    if (held != null) {
      held.close();
      held = null;
      free = 0;
    }
  }

  /** A part of what is held, or beyond it a reservation of the server's, taken at once. */
  private final class Part implements MemoryLease {
    private long fromHeld;
    private MemoryLease extra;

    Part(long bytes) {
      grow(bytes);
    }

    @Override
    public long bytes() {
      return fromHeld + (extra == null ? 0 : extra.bytes());
    }

    @Override
    public void grow(long more) throws Overloaded {
      synchronized (HeldMemory.this) {
        long take = Math.min(free, more);
        free -= take;
        fromHeld += take;
        more -= take;
      }
      if (more > 0) {
        if (extra == null) {
          extra = server.reserve(more);
        } else {
          extra.grow(more);
        }
      }
    }

    @Override
    public void grow(long more, Duration wait) throws Overloaded {
      grow(more);
    }

    @Override
    public Attachment attachment(String name, String contentType, byte[] bytes) {
      throw new UnsupportedOperationException("An answer read for an LLM call is not an attachment");
    }

    @Override
    public void close() {
      synchronized (HeldMemory.this) {
        if (held != null) {
          free += fromHeld;
        }
        fromHeld = 0;
      }
      if (extra != null) {
        extra.close();
        extra = null;
      }
    }
  }
}
