// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.node.NodeError;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Reads AWS's binary event stream ({@code application/vnd.amazon.eventstream}), as Bedrock's
 * ConverseStream sends it, from AWS's published description of the format: each message is a
 * prelude (total length, headers length, the prelude's CRC32), headers, a payload and the message's
 * CRC32, all big-endian. Both checksums are checked; a message larger than {@link #MAX_MESSAGE} is
 * an error in words.
 */
final class EventStream {
  static final int MAX_MESSAGE = 1024 * 1024;

  /** The media type AWS gives this stream. */
  static final String TYPE = "application/vnd.amazon.eventstream";

  /** One message: its headers (string values only; others are skipped) and its payload. */
  record Event(Map<String, String> headers, byte[] payload) {
    String type() {
      String t = headers.get(":message-type");
      if ("exception".equals(t)) {
        return headers.getOrDefault(":exception-type", "exception");
      }
      if ("error".equals(t)) {
        return headers.getOrDefault(":error-code", "error");
      }
      return headers.get(":event-type");
    }
  }

  private final InputStream in;
  private final com.modcron.node.MemoryLease lease;

  /** @param lease counts the message in hand (twice: as read and its payload); null: uncounted */
  EventStream(InputStream in, com.modcron.node.MemoryLease lease) {
    this.in = in;
    this.lease = lease;
  }

  EventStream(InputStream in) {
    this(in, null);
  }

  /** The next message, or null at the clean end of the stream. */
  Event next() throws NodeError, IOException {
    byte[] prelude = in.readNBytes(12);
    if (prelude.length == 0) {
      return null;
    }
    if (prelude.length < 12) {
      throw new NodeError("Bedrock's stream ended inside a message");
    }
    ByteBuffer p = ByteBuffer.wrap(prelude);
    long total = Integer.toUnsignedLong(p.getInt(0));
    long headersLength = Integer.toUnsignedLong(p.getInt(4));
    long preludeCrc = Integer.toUnsignedLong(p.getInt(8));
    if (crc(prelude, 0, 8, null) != preludeCrc) {
      throw new NodeError("Bedrock's stream is not understood: a message's prelude checksum is wrong");
    }
    if (total > MAX_MESSAGE) {
      throw new NodeError("Bedrock sent a message larger than 1 MiB in its stream (" + total + " bytes)");
    }
    if (total < 16 || headersLength > total - 16) {
      throw new NodeError(
          "Bedrock's stream is not understood: a message of " + total + " bytes says its headers take " + headersLength);
    }
    if (lease != null && 2 * total > lease.bytes()) {
      try {
        lease.grow(2 * total - lease.bytes());
      } catch (com.modcron.node.Overloaded o) {
        throw new NodeError(
            "No working memory to read Bedrock's stream: "
                + com.modcron.nodes.llm.provider.HeldMemory.afterSent(o)
                + " (the call reached the provider and was carried out, so it may have been charged)",
            o);
      }
    }
    byte[] rest = in.readNBytes((int) total - 12);
    if (rest.length < total - 12) {
      throw new NodeError("Bedrock's stream ended inside a message");
    }
    long messageCrc = Integer.toUnsignedLong(ByteBuffer.wrap(rest).getInt(rest.length - 4));
    if (crc(rest, 0, rest.length - 4, prelude) != messageCrc) {
      throw new NodeError("Bedrock's stream is not understood: a message's checksum is wrong");
    }
    Map<String, String> headers = headers(ByteBuffer.wrap(rest, 0, (int) headersLength));
    byte[] payload = new byte[rest.length - 4 - (int) headersLength];
    System.arraycopy(rest, (int) headersLength, payload, 0, payload.length);
    return new Event(headers, payload);
  }

  private static long crc(byte[] b, int off, int len, byte[] before) {
    CRC32 c = new CRC32();
    if (before != null) {
      c.update(before);
    }
    c.update(b, off, len);
    return c.getValue();
  }

  /** The headers; values of types other than string are read past. */
  static Map<String, String> headers(ByteBuffer b) throws NodeError {
    Map<String, String> out = new HashMap<>();
    try {
      while (b.hasRemaining()) {
        int nameLength = b.get() & 0xff;
        byte[] name = new byte[nameLength];
        b.get(name);
        int type = b.get() & 0xff;
        switch (type) {
          case 0, 1 -> {} // true, false
          case 2 -> b.get();
          case 3 -> b.getShort();
          case 4 -> b.getInt();
          case 5, 8 -> b.getLong(); // long, timestamp
          case 6, 7 -> { // bytes, string
            int len = b.getShort() & 0xffff;
            byte[] v = new byte[len];
            b.get(v);
            if (type == 7) {
              out.put(new String(name, StandardCharsets.UTF_8), new String(v, StandardCharsets.UTF_8));
            }
          }
          case 9 -> b.position(b.position() + 16); // uuid
          default -> throw new NodeError("Bedrock's stream is not understood: a header of type " + type);
        }
      }
    } catch (java.nio.BufferUnderflowException e) {
      throw new NodeError("Bedrock's stream is not understood: a message's headers are cut short", e);
    }
    return out;
  }
}
