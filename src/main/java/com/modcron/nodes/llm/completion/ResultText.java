// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import java.io.Writer;
import java.util.Locale;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A tool's result as the model reads it, built only up to a limit: a large value is
 * never copied whole. Text is kept up to the limit and the rest only counted; JSON is written to a
 * writer that keeps the first part and counts the rest, so at most {@code mostBytes} of new text
 * is made, whatever the value's size.
 */
final class ResultText {
  static final JsonMapper JSON = JsonMapper.shared();

  /** The text kept, the whole value's size in UTF-8 bytes, and whether it was cut. */
  record Cut(String text, long totalBytes, boolean cut) {
    /** The text, with the model told when it was cut. */
    String told() {
      return cut ? text + "\n(cut at " + size(utf8(text)) + " of " + size(totalBytes) + ")" : text;
    }
  }

  private ResultText() {}

  /** A value as text: a text value as itself unless {@code asJson}, anything else as its JSON. */
  static Cut of(JsonNode v, boolean asJson, long mostBytes) {
    if (v == null || v.isNull() || v.isMissingNode()) {
      return new Cut("", 0, false);
    }
    if (v.isString() && !asJson) {
      return of(v.asString(), mostBytes);
    }
    Kept w = new Kept(mostBytes);
    JSON.writeValue(w, v);
    return new Cut(w.kept.toString(), w.bytes, w.bytes > mostBytes);
  }

  /** A text kept up to {@code mostBytes} of UTF-8, cut on a character; the rest only counted. */
  static Cut of(String s, long mostBytes) {
    long bytes = 0;
    int end = -1;
    for (int i = 0; i < s.length(); ) {
      int cp = s.codePointAt(i);
      int n = bytes(cp);
      if (end < 0 && bytes + n > mostBytes) {
        end = i;
      }
      bytes += n;
      i += Character.charCount(cp);
    }
    return end < 0 ? new Cut(s, bytes, false) : new Cut(s.substring(0, end), bytes, true);
  }

  static int bytes(int cp) {
    return cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
  }

  static long utf8(String s) {
    long n = 0;
    for (int i = 0; i < s.length(); ) {
      int cp = s.codePointAt(i);
      n += bytes(cp);
      i += Character.charCount(cp);
    }
    return n;
  }

  static String size(long bytes) {
    if (bytes < 1024) {
      return bytes + " bytes";
    }
    if (bytes < 1024 * 1024) {
      return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
    }
    return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
  }

  /** Keeps the first {@code most} bytes' worth of characters (whole characters), counts all. */
  private static final class Kept extends Writer {
    final StringBuilder kept = new StringBuilder();
    final long most;
    long bytes;
    boolean full;
    char high; // a high surrogate waiting for its low one

    Kept(long most) {
      this.most = most;
    }

    @Override
    public void write(char[] buf, int off, int len) {
      for (int i = off; i < off + len; i++) {
        char c = buf[i];
        if (high != 0 && !Character.isLowSurrogate(c)) {
          // a lone high surrogate: UTF-8 writes it as '?', one byte; counted, not kept
          bytes += 1;
          full |= bytes > most;
          high = 0;
        }
        if (Character.isHighSurrogate(c)) {
          high = c;
          continue;
        }
        int n;
        if (Character.isLowSurrogate(c) && high != 0) {
          n = 4;
        } else {
          n = c < 0x80 ? 1 : c < 0x800 ? 2 : 3;
        }
        if (!full && bytes + n <= most) {
          if (n == 4) {
            kept.append(high);
          }
          kept.append(c);
        } else {
          full = true;
        }
        high = 0;
        bytes += n;
      }
    }

    @Override
    public void flush() {}

    @Override
    public void close() {}
  }
}
