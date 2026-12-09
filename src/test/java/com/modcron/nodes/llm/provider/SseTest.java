// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Server-sent events as the providers send them. */
class SseTest {
  static List<String> read(String text) throws Exception {
    List<String> out = new ArrayList<>();
    new Sse(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)))
        .read((name, data) -> out.add(name + "|" + data) || true);
    return out;
  }

  @Test
  void eventsEndAtABlankLineWhateverTheLineEndings() throws Exception {
    assertThat(read("event: a\ndata: 1\n\ndata: 2\r\n\r\ndata: 3\r\rdata:4\n\n"))
        .containsExactly("a|1", "null|2", "null|3", "null|4");
  }

  @Test
  void dataOnSeveralLinesIsJoinedAndCommentsAndOtherFieldsAreSkipped() throws Exception {
    assertThat(read(": keep-alive\nid: 7\nretry: 100\ndata: {\"a\":\ndata: 1}\n\n"))
        .containsExactly("null|{\"a\":\n1}");
  }

  @Test
  void aLastEventWithoutItsBlankLineIsStillDelivered() throws Exception {
    assertThat(read("data: last")).containsExactly("null|last");
  }

  @Test
  void anEventWithNoDataIsNotDelivered() throws Exception {
    assertThat(read("event: ping\n\ndata: x\n\n")).containsExactly("null|x");
  }

  @Test
  void theHandlerCanStopTheRead() throws Exception {
    List<String> out = new ArrayList<>();
    new Sse(new ByteArrayInputStream("data: 1\n\ndata: [DONE]\n\ndata: 2\n\n".getBytes()))
        .read((n, d) -> out.add(d) && !d.equals("[DONE]"));
    assertThat(out).containsExactly("1", "[DONE]");
  }

  @Test
  void theEventInHandIsCountedAndNoRoomForItIsAnErrorInWords() throws Exception {
    long[] given = {0};
    com.modcron.node.MemoryLease lease =
        new com.modcron.node.MemoryLease() {
          public long bytes() {
            return given[0];
          }

          public void grow(long more) {
            if (given[0] + more > 512 * 1024) {
              throw new com.modcron.node.Overloaded("no room for " + more + " bytes");
            }
            given[0] += more;
          }

          public com.modcron.node.Attachment attachment(String n, String t, byte[] b) {
            throw new UnsupportedOperationException();
          }

          public void close() {}
        };
    String small = "data: " + "x".repeat(100_000) + "\n\n";
    new Sse(new ByteArrayInputStream(small.getBytes()), lease).read((n, d) -> true);
    assertThat(given[0]).isGreaterThanOrEqualTo(3L * 65536).isLessThanOrEqualTo(512 * 1024);
    String large = "data: " + "x".repeat(400_000) + "\n\n";
    assertThatThrownBy(() -> new Sse(new ByteArrayInputStream(large.getBytes()), lease).read((n, d) -> true))
        .hasMessageStartingWith("No working memory to read the provider's stream: no room")
        .hasMessageContaining("was carried out");
  }

  @Test
  void anEventOverOneMebibyteIsRefusedInWords() {
    String big = "data: " + "x".repeat(Sse.MAX_EVENT + 1) + "\n\n";
    assertThatThrownBy(() -> read(big)).hasMessage("The provider sent an event larger than 1 MiB in its stream");
  }
}
