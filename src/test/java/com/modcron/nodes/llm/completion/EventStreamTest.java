// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/** AWS's event stream framing: messages read, and what is wrong refused in words. */
class EventStreamTest {
  /** A header of type string. */
  static byte[] header(String name, String value) {
    byte[] n = name.getBytes(StandardCharsets.UTF_8);
    byte[] v = value.getBytes(StandardCharsets.UTF_8);
    ByteBuffer b = ByteBuffer.allocate(1 + n.length + 1 + 2 + v.length);
    b.put((byte) n.length).put(n).put((byte) 7).putShort((short) v.length).put(v);
    return b.array();
  }

  /** A message as AWS frames it: prelude, its CRC, headers, payload, the message's CRC. */
  static byte[] message(byte[] headers, byte[] payload) {
    int total = 12 + headers.length + payload.length + 4;
    ByteBuffer b = ByteBuffer.allocate(total);
    b.putInt(total).putInt(headers.length);
    CRC32 c = new CRC32();
    c.update(b.array(), 0, 8);
    b.putInt((int) c.getValue());
    b.put(headers).put(payload);
    CRC32 m = new CRC32();
    m.update(b.array(), 0, total - 4);
    b.putInt((int) m.getValue());
    return b.array();
  }

  static byte[] event(String type, String json) {
    ByteArrayOutputStream h = new ByteArrayOutputStream();
    h.writeBytes(header(":event-type", type));
    h.writeBytes(header(":content-type", "application/json"));
    h.writeBytes(header(":message-type", "event"));
    return message(h.toByteArray(), json.getBytes(StandardCharsets.UTF_8));
  }

  static EventStream of(byte[]... messages) {
    ByteArrayOutputStream all = new ByteArrayOutputStream();
    for (byte[] m : messages) {
      all.writeBytes(m);
    }
    return new EventStream(new ByteArrayInputStream(all.toByteArray()));
  }

  @Test
  void messagesAreReadWithTheirTypeAndPayloadToTheCleanEnd() throws Exception {
    EventStream s = of(event("messageStart", "{\"role\":\"assistant\"}"), event("contentBlockDelta", "{\"delta\":{\"text\":\"Hi\"}}"));
    EventStream.Event a = s.next();
    assertThat(a.type()).isEqualTo("messageStart");
    assertThat(new String(a.payload(), StandardCharsets.UTF_8)).isEqualTo("{\"role\":\"assistant\"}");
    assertThat(s.next().type()).isEqualTo("contentBlockDelta");
    assertThat(s.next()).isNull();
  }

  @Test
  void anExceptionMessageIsTypedByItsExceptionType() throws Exception {
    ByteArrayOutputStream h = new ByteArrayOutputStream();
    h.writeBytes(header(":message-type", "exception"));
    h.writeBytes(header(":exception-type", "throttlingException"));
    assertThat(of(message(h.toByteArray(), "{\"message\":\"slow\"}".getBytes())).next().type())
        .isEqualTo("throttlingException");
  }

  @Test
  void headersOfEveryTypeAreReadPastAndStringsKept() throws Exception {
    ByteBuffer b = ByteBuffer.allocate(200);
    b.put((byte) 1).put((byte) 't').put((byte) 0); // true
    b.put((byte) 1).put((byte) 'f').put((byte) 1); // false
    b.put((byte) 1).put((byte) 'b').put((byte) 2).put((byte) 7); // byte
    b.put((byte) 1).put((byte) 's').put((byte) 3).putShort((short) 7); // short
    b.put((byte) 1).put((byte) 'i').put((byte) 4).putInt(7); // int
    b.put((byte) 1).put((byte) 'l').put((byte) 5).putLong(7); // long
    b.put((byte) 1).put((byte) 'y').put((byte) 6).putShort((short) 2).put(new byte[] {1, 2}); // bytes
    b.put((byte) 1).put((byte) 'd').put((byte) 8).putLong(7); // timestamp
    b.put((byte) 1).put((byte) 'u').put((byte) 9).put(new byte[16]); // uuid
    b.put(header(":event-type", "metadata"));
    byte[] h = new byte[b.position()];
    b.flip().get(h);
    EventStream.Event e = of(message(h, "{}".getBytes())).next();
    assertThat(e.type()).isEqualTo("metadata");
    assertThat(e.headers()).containsOnlyKeys(":event-type");
  }

  @Test
  void aWrongPreludeChecksumIsRefusedInWords() {
    byte[] m = event("x", "{}");
    m[8] ^= 1;
    assertThatThrownBy(() -> of(m).next()).hasMessageContaining("prelude checksum is wrong");
  }

  @Test
  void aWrongMessageChecksumIsRefusedInWords() {
    byte[] m = event("x", "{}");
    m[m.length - 6] ^= 1; // in the payload
    assertThatThrownBy(() -> of(m).next()).hasMessageContaining("a message's checksum is wrong");
  }

  @Test
  void aStreamThatEndsInsideAMessageIsRefusedInWords() {
    byte[] m = event("x", "{}");
    byte[] cut = java.util.Arrays.copyOf(m, m.length - 3);
    assertThatThrownBy(() -> of(cut).next()).hasMessageContaining("ended inside a message");
    assertThatThrownBy(() -> of(new byte[] {0, 0, 0}).next()).hasMessageContaining("ended inside a message");
  }

  @Test
  void headersLongerThanTheMessageAreRefusedInWords() {
    ByteBuffer b = ByteBuffer.allocate(16);
    b.putInt(16).putInt(100);
    CRC32 c = new CRC32();
    c.update(b.array(), 0, 8);
    b.putInt((int) c.getValue());
    assertThatThrownBy(() -> of(b.array()).next()).hasMessageContaining("says its headers take 100");
  }

  @Test
  void aMessageOverOneMebibyteIsRefusedBeforeItIsRead() {
    ByteBuffer b = ByteBuffer.allocate(12);
    b.putInt(2 * 1024 * 1024).putInt(0);
    CRC32 c = new CRC32();
    c.update(b.array(), 0, 8);
    b.putInt((int) c.getValue());
    assertThatThrownBy(() -> of(b.array()).next()).hasMessageContaining("larger than 1 MiB");
  }
}
