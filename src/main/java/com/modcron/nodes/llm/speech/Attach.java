// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.kit.KitAnswer;
import com.modcron.node.Attachment;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import java.util.Locale;

/** Audio from a provider's answer as an attachment, without copying it where that can be helped. */
final class Attach {
  private Attach() {}

  /**
   * The answer's body as an attachment. When the answer says an audio type it is kept and nothing
   * is copied; otherwise (many providers say application/octet-stream) the attachment gets {@code
   * type}, its bytes shared with the answer.
   */
  static Attachment answer(KitAnswer a, String name, String type, NodeHost<?> host)
      throws NodeError {
    String said = a.contentType().split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
    if (said.startsWith("audio/")) {
      return a.attachment(name);
    }
    return bytes(a.bytes(), name, type, host, null); // the answer's memory is held: at once
  }

  /**
   * Bytes the node made (decoded base64 of an answer already paid for) as an attachment, counted in
   * working memory: waiting up to {@code wait} for room when the node holds no other memory, at once
   * ({@code wait} null) when it does.
   */
  static Attachment bytes(byte[] audio, String name, String type, NodeHost<?> host, java.time.Duration wait)
      throws NodeError {
    long need = MemoryEstimate.bytes(audio.length);
    MemoryLease lease = wait == null ? host.memory().reserve(need) : host.memory().reserve(need, wait);
    try {
      return lease.attachment(name, type, audio);
    } catch (UnsupportedOperationException noServer) {
      lease.close();
      return new Plain(name, type, audio);
    }
  }

  /** An attachment on a host without a server (a hand-written test host). */
  record Plain(String name, String contentType, byte[] data) implements Attachment {
    @Override
    public long size() {
      return data.length;
    }

    @Override
    public String checksum() {
      try {
        byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(data);
        return java.util.HexFormat.of().formatHex(d);
      } catch (java.security.NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public java.io.InputStream openStream() {
      return new java.io.ByteArrayInputStream(data);
    }

    @Override
    public java.nio.ByteBuffer asReadOnlyBuffer() {
      return java.nio.ByteBuffer.wrap(data).asReadOnlyBuffer();
    }

    @Override
    public byte[] copyBytes() {
      return data.clone();
    }

    @Override
    public byte[] bytesDoNotModify() {
      return data;
    }
  }
}
