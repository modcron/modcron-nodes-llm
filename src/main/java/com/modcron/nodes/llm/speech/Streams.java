// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.nodes.llm.provider.StreamCall;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;

/** Audio streams over opened provider calls. */
final class Streams {
  private Streams() {}

  /**
   * Copies with plain reads, never {@code transferTo}: a filtering stream's transferTo may go
   * straight to the stream underneath and pass by the reads that keep its idle limit.
   */
  static void copy(InputStream in, OutputStream out) throws java.io.IOException {
    byte[] buf = new byte[64 * 1024];
    long done = 0;
    while (true) {
      int n;
      try {
        n = in.read(buf);
      } catch (java.io.IOException e) {
        String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        throw new java.io.IOException(
            why + "; the audio so far was " + Audio.size(done) + " (the call was carried out)", e);
      }
      if (n < 0) {
        return;
      }
      out.write(buf, 0, n);
      done += n;
    }
  }

  /** The call's body copied out as it comes (OpenAI's chunked speech, ElevenLabs' stream). */
  static AudioStream copying(StreamCall call) {
    return new AudioStream() {
      @Override
      public void writeTo(OutputStream out, Duration idle, com.modcron.node.NodeMemory memory)
          throws Exception {
        // one 64 KiB buffer, the stream's own: small enough to leave uncounted
        try (InputStream in = call.body(idle)) {
          copy(in, out);
        }
      }

      @Override
      public void close() {
        call.close();
      }
    };
  }
}
