// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.node.NodeError;
import java.time.Duration;

/**
 * One WebSocket session with a provider, as the Realtime node uses it: send a text message,
 * receive the next whole one, close. A seam, so the kit's WebSocket client can replace {@link
 * JdkSession} without touching the node.
 */
interface Session extends AutoCloseable {
  /** Sends one text message. */
  void sendText(String text) throws NodeError;

  /**
   * The next whole text message, waiting at most {@code idle} for it.
   *
   * @throws NodeError in words when nothing comes in time, the connection is lost or closed, or a
   *     message is larger than the session takes
   */
  String receive(Duration idle) throws NodeError;

  /** Closes the session; closing again does nothing. */
  @Override
  void close();
}
