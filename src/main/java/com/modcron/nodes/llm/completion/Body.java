// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Supplier;

/**
 * A request body whose media are written as base64 while it is sent, never held: the styles put a
 * marker where each medium's base64 goes, and {@link #generate} gives the body as a stream that
 * encodes the attachment's own bytes piece by piece. So a 12 MB image costs no more memory than
 * the image itself, which the message holds anyway, and the answer always has room to be read.
 */
final class Body {
  private static final SecureRandom RANDOM = new SecureRandom();

  /** A marker no prompt can hold by chance: it carries a random part made for each request. */
  private final String nonce;

  private final List<Call.Media> media;

  Body(List<Call.Media> media) {
    byte[] r = new byte[12];
    RANDOM.nextBytes(r);
    this.nonce = HexFormat.of().formatHex(r);
    this.media = media;
  }

  /** The marker for a medium, to put in a JSON string where its base64 goes. */
  String marker(Call.Media m) {
    int i = media.indexOf(m);
    if (i < 0) {
      throw new IllegalArgumentException("not a medium of this call");
    }
    return "~media-" + nonce + "-" + i + "~";
  }

  /** The body to send: its exact length, and a new stream of it each time it is asked. */
  record Generated(long length, Supplier<InputStream> open) {
    /** The whole body, for tests. */
    byte[] bytes() {
      try (InputStream in = open.get()) {
        return in.readAllBytes();
      } catch (java.io.IOException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /** A piece of the body: text bytes, or the base64 of one medium. */
  private record Piece(byte[] text, byte[] medium) {
    long length() {
      return text != null ? text.length : 4L * ((medium.length + 2) / 3);
    }
  }

  Generated generate(String json) {
    byte[] text = json.getBytes(StandardCharsets.UTF_8);
    List<Piece> pieces = new ArrayList<>();
    byte[] prefix = ("~media-" + nonce + "-").getBytes(StandardCharsets.US_ASCII);
    int src = 0;
    for (int i = indexOf(text, prefix, 0); i >= 0; i = indexOf(text, prefix, i + 1)) {
      int j = i + prefix.length;
      int k = j;
      while (k < text.length && text[k] >= '0' && text[k] <= '9' && k - j < 6) {
        k++;
      }
      if (k == j || k >= text.length || text[k] != '~') {
        continue;
      }
      int index = Integer.parseInt(new String(text, j, k - j, StandardCharsets.US_ASCII));
      if (index >= media.size()) {
        continue;
      }
      pieces.add(new Piece(slice(text, src, i), null));
      pieces.add(new Piece(null, media.get(index).bytes()));
      src = k + 1;
    }
    pieces.add(new Piece(slice(text, src, text.length), null));
    long length = 0;
    for (Piece p : pieces) {
      length += p.length();
    }
    List<Piece> fixed = List.copyOf(pieces);
    return new Generated(length, () -> new Stream(fixed));
  }

  private static byte[] slice(byte[] b, int from, int to) {
    byte[] out = new byte[to - from];
    System.arraycopy(b, from, out, 0, out.length);
    return out;
  }

  /** The body, piece by piece; a medium encoded 3 KiB at a time. */
  private static final class Stream extends InputStream {
    private static final int GROUP = 3 * 1024;
    private final List<Piece> pieces;
    private int piece;
    private int offset; // in the piece's text or medium
    private final byte[] coded = new byte[4 * GROUP / 3];
    private int codedLength;
    private int codedAt;
    private final Base64.Encoder enc = Base64.getEncoder();

    Stream(List<Piece> pieces) {
      this.pieces = pieces;
    }

    @Override
    public int read() {
      byte[] one = new byte[1];
      int n = read(one, 0, 1);
      return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (len == 0) {
        return 0;
      }
      while (piece < pieces.size()) {
        Piece p = pieces.get(piece);
        if (p.text() != null) {
          int left = p.text().length - offset;
          if (left > 0) {
            int n = Math.min(left, len);
            System.arraycopy(p.text(), offset, b, off, n);
            offset += n;
            return n;
          }
        } else {
          if (codedAt == codedLength && offset < p.medium().length) {
            int take = Math.min(GROUP, p.medium().length - offset);
            byte[] group = take == GROUP ? groupBuffer() : new byte[take];
            System.arraycopy(p.medium(), offset, group, 0, take);
            offset += take;
            codedLength = enc.encode(group, coded);
            codedAt = 0;
          }
          if (codedAt < codedLength) {
            int n = Math.min(codedLength - codedAt, len);
            System.arraycopy(coded, codedAt, b, off, n);
            codedAt += n;
            return n;
          }
        }
        piece++;
        offset = 0;
        codedAt = codedLength = 0;
      }
      return -1;
    }

    private byte[] buffer;

    private byte[] groupBuffer() {
      if (buffer == null) {
        buffer = new byte[GROUP];
      }
      return buffer;
    }
  }

  private static int indexOf(byte[] hay, byte[] needle, int from) {
    outer:
    for (int i = from; i <= hay.length - needle.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (hay[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }
}
