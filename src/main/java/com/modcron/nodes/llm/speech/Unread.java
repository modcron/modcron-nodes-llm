// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.kit.CallFailed;
import com.modcron.node.NodeError;

/**
 * A provider's answer that came but could not be used (too large for working memory, not
 * understood, no audio in it): the call was carried out and may have been charged, and the words
 * say so, so nobody sends it again blindly.
 */
final class Unread {
  private Unread() {}

  static final String CARRIED_OUT =
      " The call reached %s and was carried out, so it may have been charged: check before"
          + " sending it again.";

  /** Whether a failure of the call itself means its answer came but could not be read. */
  static boolean answerCame(CallFailed f) {
    return f.kind() == CallFailed.Kind.TOO_LARGE || f.kind() == CallFailed.Kind.NOT_JSON;
  }

  /**
   * A failure of a call that was sent: as it is when the call failed on its way (refused, not
   * answered: the kit's words already say what is known), with the call said to be carried out
   * when its answer came but could not be used.
   */
  static NodeError after(String service, Exception e) {
    if (com.modcron.nodes.llm.provider.HeldMemory.noMemoryWords(e) != null) {
      return of(service, e); // the answer came, and there was no memory to read it
    }
    Throwable t = e;
    while (t != null) {
      if (t instanceof CallFailed f) {
        return answerCame(f) ? of(service, e) : (e instanceof NodeError n ? n : f);
      }
      t = t.getCause();
    }
    return of(service, e);
  }

  /** The failure's words with the call said to be carried out. Never for an {@link Error}. */
  static NodeError of(String service, Exception e) {
    String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().strip();
    // a send was made: never the advice to try again that the server's memory words carry
    why = why.replace("Try again when they finish, or give", "Give").replaceAll("\\s*Try again[^.]*\\.", "").strip();
    if (why.contains("may or may not have been carried out") || why.contains("was carried out")) {
      return e instanceof NodeError n ? n : new NodeError(why, e);
    }
    if (!why.endsWith(".")) {
      why += ".";
    }
    return new NodeError(why + String.format(CARRIED_OUT, service), e);
  }
}
