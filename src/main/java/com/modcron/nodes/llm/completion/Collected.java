// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

/**
 * Text a streamed reply puts together for its result, which can stop collecting: the reply has
 * gone out on the stream already, so when working memory is short the node lets go of it here and
 * keeps streaming, and the result says so.
 */
final class Collected {
  private StringBuilder text = new StringBuilder();

  Collected append(CharSequence s) {
    if (text != null) {
      text.append(s);
    }
    return this;
  }

  /** Lets go of what was collected; later appends are dropped. */
  void stop() {
    text = null;
  }

  boolean stopped() {
    return text == null;
  }

  boolean isEmpty() {
    return text == null || text.isEmpty();
  }

  @Override
  public String toString() {
    return text == null ? "" : text.toString();
  }
}
