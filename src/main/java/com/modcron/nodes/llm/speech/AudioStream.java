// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.node.NodeMemory;
import java.io.OutputStream;
import java.time.Duration;

/**
 * A provider's speech call opened in the message handler (its status and headers are in, so a
 * refusal went to the error output), whose audio is written out later by the stream's writer.
 * Closing it cuts the call; closing again does nothing.
 */
interface AudioStream extends AutoCloseable {
  /**
   * Writes the audio to {@code out} as it arrives; no byte for {@code idle}: an error in words. What
   * it holds is counted in {@code memory}, the writer's own.
   */
  void writeTo(OutputStream out, Duration idle, NodeMemory memory) throws Exception;

  @Override
  void close();
}
