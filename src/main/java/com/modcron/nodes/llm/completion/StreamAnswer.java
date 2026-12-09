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
 * The reply's text is held under a working-memory lease that grows with it, up to {@link
 * LlmCompletion#ANSWER_CAP}; more is an error in words.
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

  /**
   * Reads the answer to its end.
   *
   * @param out the stream output; a write throws once the readers are gone, which ends the read and
   *     (as the caller closes the upstream) cuts the provider's answer
   */
  static Reply pump(
      ApiStyle api, Style style, InputStream upstream, OutputStream out, Mode mode, MemoryLease lease)
      throws NodeError, IOException {
    Style.StreamReader reader = style.streamReader();
    MemoryLease buffers = lease; // the event in hand is counted with the reply's text
    InputStream in = mode == Mode.PROVIDER ? new Tee(upstream, out) : upstream;
    long[] held = {0, lease.bytes()};
    if (api == ApiStyle.BEDROCK) {
      EventStream events = new EventStream(in, buffers);
      for (EventStream.Event e = events.next(); e != null; e = events.next()) {
        JsonNode data = e.payload().length == 0 ? JSON.createObjectNode() : parse(e.payload());
        deliver(reader.event(e.type(), data), out, mode, held, lease);
      }
    } else {
      new Sse(in, buffers)
          .read(
              (name, data) -> {
                if (data.equals("[DONE]")) {
                  return false; // OpenAI's end
                }
                deliver(reader.event(name, parse(data.getBytes(StandardCharsets.UTF_8))), out, mode, held, lease);
                return true;
              });
      if (mode == Mode.PROVIDER) {
        ((Tee) in).drain(); // what came after [DONE] is passed on too
      }
    }
    return reader.end();
  }

  private static void deliver(
      String piece, OutputStream out, Mode mode, long[] held, MemoryLease lease)
      throws NodeError, IOException {
    if (piece.isEmpty()) {
      return;
    }
    held[0] += 2L * piece.length(); // the reply's text, as held
    if (held[0] > 2 * LlmCompletion.ANSWER_CAP) {
      throw new NodeError("The reply is longer than 10 MB of text; the stream was ended");
    }
    if (held[0] > held[1]) {
      long more = Math.max(STEP, held[0] - held[1]);
      lease.grow(more);
      held[1] += more;
    }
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
