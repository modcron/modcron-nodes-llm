// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.Outputs;
import com.modcron.node.Overloaded;
import com.modcron.node.ResultWriter;
import com.modcron.node.StreamFailed;
import com.modcron.node.WriterContext;
import com.modcron.nodes.llm.provider.ApiStyle;
import com.modcron.nodes.llm.provider.StreamCall;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;

/**
 * The writer of a streamed reply: it takes over the call opened in the handler, writes the reply to
 * the 'reply' stream output as it arrives, and returns the result, sent on 'out' after the stream's
 * end. The reply's text is counted in the writer's own working memory. Every failure here comes after
 * the call was sent, and says so.
 */
final class StreamedReply implements ResultWriter {
  private final LlmCompletion.Config config;
  private final Message message;
  private final ApiStyle api;
  private final Style style;
  private final StreamCall call;
  private final StreamAnswer.Mode mode;
  private final Duration idle;

  StreamedReply(
      LlmCompletion.Config config,
      Message message,
      ApiStyle api,
      Style style,
      StreamCall call,
      StreamAnswer.Mode mode,
      Duration idle) {
    this.config = config;
    this.message = message;
    this.api = api;
    this.style = style;
    this.call = call;
    this.mode = mode;
    this.idle = idle;
  }

  @Override
  public Outputs write(OutputStream out, WriterContext ctx) throws Exception {
    StreamAnswer.Pumped pumped;
    // Both reserved before the first byte is read, holding nothing yet, so they may wait for room;
    // once read, they grow at once or not at all (a node holding memory never waits for more).
    try (StreamCall c = call;
        MemoryLease buffers = ctx.memory().reserve(StreamAnswer.STEP, idle);
        MemoryLease text = textLease(ctx)) {
      pumped = StreamAnswer.pump(api, style, c.body(idle), out, mode, buffers, text);
    } catch (StreamFailed readersGone) {
      throw readersGone; // the stream was taken down: its words are the engine's
    } catch (Overloaded o) {
      throw new NodeError(
          "No working memory for the rest of the reply: " + com.modcron.nodes.llm.provider.HeldMemory.afterSent(o) + LlmCompletion.AFTER_SENT, o);
    } catch (NodeError e) {
      throw new NodeError(afterSent(e.getMessage()), e);
    } catch (IOException e) {
      String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
      throw new NodeError("The provider's stream broke off: " + why + LlmCompletion.AFTER_SENT, e);
    }
    Reply reply = pumped.reply();
    if (!pumped.collected()) {
      return Outputs.to("out", Calls.resultWithoutText(config, message, reply, NOT_COLLECTED + pumped.whyNot()
          + ", so the node stopped keeping a copy of it"));
    }
    try {
      return Outputs.to("out", Calls.result(config, message, reply, null));
    } catch (NodeError notAResult) {
      // the stream carried what came; the reply itself cannot be used (a refusal, bad JSON)
      return Outputs.error(message, notAResult.getMessage() + LlmCompletion.AFTER_SENT);
    }
  }

  /** Words that say the call was carried out, once. */
  static String afterSent(String words) {
    return words != null && words.contains("may have been charged") ? words : words + LlmCompletion.AFTER_SENT;
  }

  /** Why a result has no text: said in the result, on 'out'. */
  static final String NOT_COLLECTED =
      "The reply was sent on the 'reply' stream output, but its text is not in this result: ";

  /** The reply's text lease: none to begin with when there is no room now (it is not waited for). */
  private static MemoryLease textLease(WriterContext ctx) {
    try {
      return ctx.memory().reserve(StreamAnswer.STEP);
    } catch (Overloaded noRoom) {
      return new MemoryLease() {
        @Override
        public long bytes() {
          return 0;
        }

        @Override
        public void grow(long more) throws Overloaded {
          throw noRoom;
        }

        @Override
        public com.modcron.node.Attachment attachment(String n, String t, byte[] b) {
          throw new UnsupportedOperationException();
        }

        @Override
        public void close() {}
      };
    }
  }

  /**
   * The stream was not opened: the call is cut. With nothing connected (a deploy between the
   * handler's check and now) the message goes to the error output here; otherwise the engine sends
   * it there in its own words, and the log says the call was made.
   */
  @Override
  public Outputs refused(String why, WriterContext ctx) {
    call.close();
    String words = "The reply was not streamed: " + why + LlmCompletion.AFTER_SENT;
    if (why != null && why.startsWith("nothing is connected")) {
      return Outputs.error(message, words);
    }
    ctx.log().warn(words);
    return Outputs.none();
  }
}
