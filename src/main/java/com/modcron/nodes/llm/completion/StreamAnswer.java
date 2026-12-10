// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.node.MemoryLease;
import com.modcron.node.NodeError;
import com.modcron.nodes.llm.provider.ApiStyle;
import com.modcron.nodes.llm.provider.Sse;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads a streamed answer as it arrives: writes it to the node's stream output (the text deltas,
 * or the bytes as the provider sent them) and puts the whole reply together for the final message.
 * The reply's text is held under a working-memory lease that grows with it (never waiting), up to
 * {@link LlmCompletion#ANSWER_CAP}. Past that, or with no room to grow, the text is no
 * longer held: it has gone out on the stream, and the result says so.
 */
final class StreamAnswer {
  private StreamAnswer() {}

  /** What the stream output carries. */
  enum Mode {
    /** The reply's text, as UTF-8, piece by piece. */
    TEXT,
    /** The provider's answer as it sent it (server-sent events, or AWS's event stream). */
    PROVIDER
  }

  private static final JsonMapper JSON = JsonMapper.shared();

  /** Grows the lease in steps of this, as the reply's text grows. */
  static final int STEP = 64 * 1024;

  /** What was read: the reply, and whether its text was collected whole for the result. */
  record Pumped(Reply reply, boolean collected, String whyNot) {}

  /** Why a reply's text is not in the result. */
  static final String NO_ROOM = "the server's working memory was short";

  static final String TOO_LONG = "it is longer than the 10 MB of text a result keeps";

  /** As {@link #pump(ApiStyle, Style, InputStream, OutputStream, Mode, MemoryLease, MemoryLease)}, one lease. */
  static Reply pump(
      ApiStyle api, Style style, InputStream upstream, OutputStream out, Mode mode, MemoryLease lease)
      throws NodeError, IOException {
    return pump(api, style, upstream, out, mode, lease, lease).reply();
  }

  /**
   * Reads the answer to its end, writing it out as it comes.
   *
   * @param out the stream output; a write throws once the readers are gone, which ends the read and
   *     (as the caller closes the upstream) cuts the provider's answer
   * @param buffers counts the event in hand; no room for one is an error in words
   * @param text counts the reply's text held for the result; it never waits: with no room to
   *     grow, the text stops being collected (it has gone out on the stream) and the read goes on
   */
  static Pumped pump(
      ApiStyle api,
      Style style,
      InputStream upstream,
      OutputStream out,
      Mode mode,
      MemoryLease buffers,
      MemoryLease text)
      throws NodeError, IOException {
    Style.StreamReader reader = style.streamReader();
    InputStream in = mode == Mode.PROVIDER ? new Tee(upstream, out) : upstream;
    Collecting c = new Collecting(reader, text, buffers);
    if (api == ApiStyle.BEDROCK) {
      EventStream events = new EventStream(in, buffers);
      for (EventStream.Event e = events.next(); e != null; e = events.next()) {
        JsonNode data = e.payload().length == 0 ? JSON.createObjectNode() : parse(e.payload());
        deliver(reader.event(e.type(), data), out, mode, c);
      }
    } else {
      new Sse(in, buffers)
          .read(
              (name, data) -> {
                if (data.equals("[DONE]")) {
                  return false; // OpenAI's end
                }
                deliver(reader.event(name, parse(data.getBytes(StandardCharsets.UTF_8))), out, mode, c);
                return true;
              });
      if (mode == Mode.PROVIDER) {
        ((Tee) in).drain(); // what came after [DONE] is passed on too
      }
    }
    return new Pumped(reader.end(), c.collecting, c.why);
  }

  /** The reply's text as held for the result, and whether it still is. */
  private static final class Collecting {
    final Style.StreamReader reader;
    final MemoryLease lease;
    final MemoryLease buffers;
    long held; // the reply's text, as held (two bytes a character)
    long covered;
    long length; // the reply's text, in characters, whether held or not
    boolean collecting = true;

    Collecting(Style.StreamReader reader, MemoryLease lease, MemoryLease buffers) {
      this.reader = reader;
      this.lease = lease;
      this.buffers = buffers;
      this.covered = lease.bytes();
    }

    /** Why the text is not kept, or null while it is. */
    String why;

    void add(int chars) {
      length += chars;
      if (!collecting) {
        return;
      }
      if (length > LlmCompletion.ANSWER_CAP) {
        stop(TOO_LONG);
        return;
      }
      held += 2L * chars;
      if (held > covered) {
        long more = Math.max(STEP, held - covered);
        try {
          lease.grow(more); // at once: it holds memory, so it never waits for more
          covered += more;
        } catch (com.modcron.node.Overloaded noRoom) {
          stop(NO_ROOM);
        }
      }
    }

    /**
     * Stops keeping the text (it has gone out on the stream) and gives its memory back now, so
     * the read buffers and other nodes have it.
     */
    void stop(String reason) {
      collecting = false;
      why = reason;
      reader.stopCollecting();
      if (lease != buffers) {
        lease.close();
      }
    }
  }

  private static void deliver(String piece, OutputStream out, Mode mode, Collecting c)
      throws NodeError, IOException {
    if (piece.isEmpty()) {
      return;
    }
    c.add(piece.length());
    if (mode == Mode.TEXT) {
      out.write(piece.getBytes(StandardCharsets.UTF_8));
      out.flush();
    }
  }

  private static JsonNode parse(byte[] data) throws NodeError {
    try {
      return JSON.readTree(data);
    } catch (RuntimeException e) {
      throw new NodeError("The provider's stream is not understood: an event is not JSON", e);
    }
  }

  /** Passes every byte read on to the stream output, as it is read. */
  static final class Tee extends FilterInputStream {
    private final OutputStream out;

    Tee(InputStream in, OutputStream out) {
      super(in);
      this.out = out;
    }

    @Override
    public int read() throws IOException {
      int b = super.read();
      if (b >= 0) {
        out.write(b);
      }
      return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int n = super.read(b, off, len);
      if (n > 0) {
        out.write(b, off, n);
        out.flush();
      }
      return n;
    }

    /** Reads to the end, passing it on. */
    void drain() throws IOException {
      byte[] b = new byte[8192];
      while (read(b, 0, b.length) >= 0) {
        // passed on by read
      }
    }
  }
}
