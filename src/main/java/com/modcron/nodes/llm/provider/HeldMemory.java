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
 * this in place of the node's memory, so reading the answer is served from what is held. What goes
 * beyond it, what is held grows at once, or is given back and asked for whole again, waiting while
 * nothing is held (alone past the share once no other node holds memory): an answer already paid
 * for waits to be read, and a node never waits for memory while it holds some.
 */
public final class HeldMemory implements NodeMemory, AutoCloseable {
  private final NodeMemory server;
  private final Duration wait;
  private MemoryLease held;
  private long free;

  /** @param wait how long what goes beyond what is held may wait for room (the call's time limit) */
  public HeldMemory(NodeMemory server, Duration wait) {
    this.server = server;
    this.wait = wait;
  }

  /**
   * When {@code t} is a refusal for want of working memory (the server's, or the kit's failure
   * that carries it), the server's words without their advice to try again; else null.
   */
  public static String noMemoryWords(Throwable t) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (c instanceof Overloaded o) {
        return afterSent(o);
      }
    }
    String m = t == null ? null : t.getMessage();
    int at = m == null ? -1 : m.indexOf("no working memory to read it now: ");
    if (at < 0) {
      return null;
    }
    String w = m.substring(at + "no working memory to read it now: ".length());
    int end = w.indexOf("); check");
    return afterSent(new Overloaded(end < 0 ? w : w.substring(0, end)));
  }

  /**
   * The server's words for no working memory, said after a call was sent: without its advice to
   * try again (the call may have been carried out), keeping what else it says.
   */
  public static String afterSent(Overloaded o) {
    String w = o.getMessage() == null ? "the server has no room" : o.getMessage();
    return w.replace("Try again when they finish, or give", "Give")
        .replaceAll("\\s*Try again[^.]*\\.", "")
        .strip();
  }

  /**
   * Takes {@code bytes} before anything is sent, waiting up to {@code wait} for the server to have
   * room (nothing is sent meanwhile).
   *
   * @throws NodeError "Nothing was sent: …" when the server has no room for it in that time
   */
  public void hold(long bytes, Duration wait) throws NodeError {
    try {
      held = server.reserve(bytes, wait);
      free = bytes;
    } catch (Overloaded o) {
      throw new NodeError("Nothing was sent: no working memory to read the answer: " + o.getMessage(), o);
    }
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

  /** Waits as {@link #reserve(long)} does, up to this memory's own wait. */
  @Override
  public MemoryLease reserve(long bytes, Duration ignored) throws Overloaded {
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
  /**
   * Grows what is held by {@code more}: at once if there is room; else what is held is given back
   * and the whole asked for again, waiting while nothing is held. A node holding memory never
   * waits for more (two such would each wait for the other's).
   */
  private void growHeld(long more) throws Overloaded {
    MemoryLease h;
    synchronized (this) {
      h = held;
    }
    if (h == null) {
      MemoryLease taken;
      try {
        taken = server.reserve(more);
      } catch (Overloaded noRoomNow) {
        taken = server.reserve(more, wait);
      }
      synchronized (this) {
        held = taken;
      }
      return;
    }
    try {
      h.grow(more);
    } catch (Overloaded noRoomNow) {
      // Holding memory, it may not wait for more. It gives back what it holds and asks for the
      // whole again, waiting while it holds none (alone past the share once nothing else is
      // held): the answer is paid for, so it waits to be read rather than being dropped.
      long total = h.bytes() + more;
      synchronized (this) {
        held = null;
      }
      h.close();
      MemoryLease again = server.reserve(total, wait);
      synchronized (this) {
        held = again;
      }
    }
  }

  /** A part of what is held; beyond it, what is held grows. */
  private final class Part implements MemoryLease {
    private long fromHeld;

    Part(long bytes) throws Overloaded {
      grow(bytes);
    }

    @Override
    public long bytes() {
      return fromHeld;
    }

    @Override
    public void grow(long more) throws Overloaded {
      long beyond;
      synchronized (HeldMemory.this) {
        long take = Math.min(free, more);
        free -= take;
        fromHeld += take;
        beyond = more - take;
      }
      if (beyond > 0) {
        growHeld(beyond);
        synchronized (HeldMemory.this) {
          fromHeld += beyond;
        }
      }
    }

    @Override
    public void grow(long more, Duration ignored) throws Overloaded {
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
          free += fromHeld; // back to what is held, for the next part
        }
        fromHeld = 0;
      }
    }
  }
}
