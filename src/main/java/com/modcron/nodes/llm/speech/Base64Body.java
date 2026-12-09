// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

/**
 * A JSON request body with a file in the middle as base64, written as it is sent: the text before
 * it, the file encoded a few bytes at a time from its stream, the text after it. The file is never
 * held whole as base64 (a third larger than the file), so sending it costs no working memory beyond
 * the attachment the message already carries.
 */
final class Base64Body {
  private final byte[] before;
  private final byte[] after;
  private final Supplier<InputStream> file;
  private final long fileLength;

  /**
   * @param before the JSON up to the opening quote of the base64 string
   * @param after the JSON from its closing quote
   */
  Base64Body(String before, Supplier<InputStream> file, long fileLength, String after) {
    this.before = before.getBytes(StandardCharsets.UTF_8);
    this.after = after.getBytes(StandardCharsets.UTF_8);
    this.file = file;
    this.fileLength = fileLength;
  }

  /** The length of base64 text for this many bytes, with padding. */
  static long encodedLength(long bytes) {
    return 4 * ((bytes + 2) / 3);
  }

  /** The whole body's length in bytes. */
  long length() {
    return before.length + encodedLength(fileLength) + after.length;
  }

  /** A fresh stream of the whole body. */
  InputStream open() {
    return new SequenceInputStream(
        Collections.enumeration(
            List.of(
                new ByteArrayInputStream(before),
                new Encoding(file.get()),
                new ByteArrayInputStream(after))));
  }

  /** Base64 of a stream, read as it is asked for. */
  static final class Encoding extends InputStream {
    private static final int CHUNK = 3 * 4096;
    private final InputStream in;
    private final byte[] raw = new byte[CHUNK];
    private byte[] out = new byte[0];
    private int pos;
    private boolean done;

    Encoding(InputStream in) {
      this.in = in;
    }

    private boolean fill() throws IOException {
      if (done) {
        return false;
      }
      int n = 0;
      while (n < CHUNK) {
        int r = in.read(raw, n, CHUNK - n);
        if (r < 0) {
          done = true;
          break;
        }
        n += r;
      }
      if (n == 0) {
        return false;
      }
      // Whole groups of three keep the pieces joinable: only the last piece is padded.
      out = Base64.getEncoder().encode(n == CHUNK ? raw : java.util.Arrays.copyOf(raw, n));
      pos = 0;
      return true;
    }

    @Override
    public int read() throws IOException {
      if (pos >= out.length && !fill()) {
        return -1;
      }
      return out[pos++] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) {
        return 0;
      }
      if (pos >= out.length && !fill()) {
        return -1;
      }
      int n = Math.min(len, out.length - pos);
      System.arraycopy(out, pos, b, off, n);
      pos += n;
      return n;
    }

    @Override
    public void close() throws IOException {
      in.close();
    }
  }
}
