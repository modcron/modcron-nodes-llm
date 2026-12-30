// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.FileRef;
import com.modcron.node.NodeError;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A file to send was read in pieces and joined: twice the memory reserved for it, for a moment. */
class FileInOneArrayTest {
  /** The length of each array the file was read into. */
  final List<Integer> arrays = new ArrayList<>();

  FileRef file(int length) {
    InputStream in =
        new FilterInputStream(new ByteArrayInputStream(new byte[length])) {
          @Override
          public int read(byte[] b, int off, int len) throws IOException {
            arrays.add(b.length);
            return super.read(b, off, Math.min(len, 10_000)); // as a disk may: less than asked
          }
        };
    return (FileRef)
        Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] {FileRef.class},
            (p, m, a) ->
                switch (m.getName()) {
                  case "read" -> in;
                  case "text" -> "files:a.png";
                  default -> throw new UnsupportedOperationException(m.getName());
                });
  }

  @Test
  void aFileIsReadIntoOneArrayOfItsSize() throws Exception {
    assertThat(Media.read(file(100_000), 100_000)).hasSize(100_000);
    assertThat(arrays).isNotEmpty().containsOnly(100_000);
  }

  @Test
  void aFileThatGrewIsRefusedAndOneThatShrankIsReadAsItIs() throws Exception {
    assertThatThrownBy(() -> Media.read(file(100_001), 100_000))
        .isInstanceOf(NodeError.class)
        .hasMessageStartingWith("files:a.png grew while it was read. Nothing was sent");
    assertThat(Media.read(file(99_999), 100_000)).hasSize(99_999);
  }
}
