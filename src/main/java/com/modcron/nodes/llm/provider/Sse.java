// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import com.modcron.node.NodeError;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Reads server-sent events (the WHATWG event stream format) from a provider's answer: {@code
 * event:} and {@code data:} lines, an event ending at a blank line. Comments and other fields are
 * skipped. One event is held at most {@link #MAX_EVENT} bytes; a larger one is an error in words.
 */
public final class Sse {
  /** The largest event read: providers send events of a few KB. */
  public static final int MAX_EVENT = 1024 * 1024;

  /** One event. */
  public interface Handler {
    /** @return false to stop reading (the stream's end was seen, such as OpenAI's [DONE]) */
    boolean event(String name, String data) throws NodeError, IOException;
  }

  private final InputStream in;
  private final ByteArrayOutputStream line = new ByteArrayOutputStream();
  private final StringBuilder data = new StringBuilder();
  private String name;
  private boolean hasData;
  private int held;

  /** Counts what an event holds; null: uncounted (a caller that counts it some other way). */
  private final com.modcron.node.MemoryLease lease;

  /** What one byte of an event costs as held: the line's byte, then up to two chars of data. */
  static final int COST = 3;

  /** The lease grows in steps of this. */
  public static final int STEP = 64 * 1024;

  /**
   * A reader whose event buffers are counted in a working-memory lease (it grows with the largest
   * event, up to about 3 MiB): no working memory for an event is an error in words that says the
   * call was carried out.
   */
  public Sse(InputStream in, com.modcron.node.MemoryLease lease) {
    this.in = in;
    this.lease = lease;
  }

  /** A reader whose buffers are not counted: for tests and callers that count them themselves. */
  public Sse(InputStream in) {
    this(in, null);
  }

  private void count() throws NodeError {
    if (lease == null) {
      return;
    }
    long need = (long) COST * held;
    if (need > lease.bytes()) {
      try {
        lease.grow(Math.max(STEP, need - lease.bytes()));
      } catch (com.modcron.node.Overloaded o) {
        throw new NodeError(
            "No working memory to read the provider's stream: "
                + HeldMemory.afterSent(o)
                + " (the call reached the provider and was carried out, so it may have been charged)",
            o);
      }
    }
  }

  /** Reads to the end of the stream (or until the handler says stop), event by event. */
  public void read(Handler h) throws NodeError, IOException {
    byte[] buf = new byte[8192];
    boolean lastCr = false;
    int n;
    while ((n = in.read(buf)) >= 0) {
      for (int i = 0; i < n; i++) {
        byte b = buf[i];
        if (b == '\n' && lastCr) {
          lastCr = false;
          continue; // the LF of a CRLF
        }
        lastCr = b == '\r';
        if (b == '\n' || b == '\r') {
          if (!line(h)) {
            return;
          }
        } else {
          line.write(b);
          if (++held > MAX_EVENT) {
            throw new NodeError("The provider sent an event larger than 1 MiB in its stream");
          }
          if ((held & (STEP - 1)) == 0) {
            count();
          }
        }
      }
    }
    line(h); // a last line without its end
    if (hasData) {
      dispatch(h);
    }
  }

  /** One line ended: false to stop. */
  private boolean line(Handler h) throws NodeError, IOException {
    String l = line.toString(StandardCharsets.UTF_8);
    line.reset();
    if (l.isEmpty()) {
      if (!hasData) {
        name = null; // an event with no data is dropped whole, its name too
        held = 0;
        return true;
      }
      return dispatch(h);
    }
    if (l.startsWith(":")) {
      return true;
    }
    int colon = l.indexOf(':');
    String field = colon < 0 ? l : l.substring(0, colon);
    String value = colon < 0 ? "" : l.substring(colon + 1);
    if (value.startsWith(" ")) {
      value = value.substring(1);
    }
    switch (field) {
      case "event" -> name = value;
      case "data" -> {
        if (hasData) {
          data.append('\n');
        }
        data.append(value);
        hasData = true;
      }
      default -> {}
    }
    return true;
  }

  private boolean dispatch(Handler h) throws NodeError, IOException {
    String n = name;
    String d = data.toString();
    name = null;
    data.setLength(0);
    hasData = false;
    held = 0;
    return h.event(n, d);
  }
}
