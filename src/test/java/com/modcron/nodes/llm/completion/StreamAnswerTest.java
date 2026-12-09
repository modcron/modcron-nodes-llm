// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import static com.modcron.nodes.llm.completion.EventStreamTest.event;
import static com.modcron.nodes.llm.completion.LlmCompletionTest.recorded;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.NodeMemory;
import com.modcron.nodes.llm.provider.ApiStyle;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** A streamed answer read per style: the text as it comes, or the bytes as sent, and the whole reply. */
class StreamAnswerTest {
  record Run(Reply reply, String out) {}

  static Run pump(ApiStyle api, Style style, byte[] answer, StreamAnswer.Mode mode) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    Reply r =
        StreamAnswer.pump(api, style, new ByteArrayInputStream(answer), out, mode, NodeMemory.UNCOUNTED.reserve(0));
    return new Run(r, out.toString(StandardCharsets.UTF_8));
  }

  static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void openAiDeltasAreTheTextAndTheLastChunkCarriesTheUsage() throws Exception {
    Run r = pump(ApiStyle.OPENAI, new OpenAiStyle(), bytes(recorded("openai/stream.sse")), StreamAnswer.Mode.TEXT);
    assertThat(r.out()).isEqualTo("Hello there");
    assertThat(r.reply().text()).isEqualTo("Hello there");
    assertThat(r.reply().stopReason()).isEqualTo("stop");
    assertThat(r.reply().inputTokens()).isEqualTo(9);
    assertThat(r.reply().outputTokens()).isEqualTo(2);
    assertThat(r.reply().model()).isEqualTo("gpt-4o-mini");
  }

  @Test
  void asSentByTheProviderPassesEveryByteOnUnchanged() throws Exception {
    byte[] sse = bytes(recorded("openai/stream.sse"));
    Run r = pump(ApiStyle.OPENAI, new OpenAiStyle(), sse, StreamAnswer.Mode.PROVIDER);
    assertThat(r.out()).isEqualTo(new String(sse, StandardCharsets.UTF_8));
    assertThat(r.reply().text()).isEqualTo("Hello there");
  }

  @Test
  void anthropicEventsGiveTheTextStopReasonAndUsage() throws Exception {
    Run r = pump(ApiStyle.ANTHROPIC, new AnthropicStyle(), bytes(recorded("anthropic/stream.sse")), StreamAnswer.Mode.TEXT);
    assertThat(r.out()).isEqualTo("Hello!");
    assertThat(r.reply().stopReason()).isEqualTo("end_turn");
    assertThat(r.reply().inputTokens()).isEqualTo(25);
    assertThat(r.reply().outputTokens()).isEqualTo(15);
  }

  @Test
  void anErrorEventInTheStreamIsAnErrorInTheProvidersWords() {
    String sse = "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}\n\n";
    assertThatThrownBy(() -> pump(ApiStyle.ANTHROPIC, new AnthropicStyle(), bytes(sse), StreamAnswer.Mode.TEXT))
        .hasMessage("The provider reported an error in the stream: Overloaded");
  }

  @Test
  void geminiChunksAreJoinedAndTheLastCarriesTheFinish() throws Exception {
    Run r = pump(ApiStyle.GEMINI, new GeminiStyle(), bytes(recorded("gemini/stream.sse")), StreamAnswer.Mode.TEXT);
    assertThat(r.out()).isEqualTo("Hello world");
    assertThat(r.reply().stopReason()).isEqualTo("STOP");
    assertThat(r.reply().outputTokens()).isEqualTo(2);
  }

  @Test
  void bedrockEventStreamGivesTheTextStopReasonAndUsage() throws Exception {
    ByteArrayOutputStream all = new ByteArrayOutputStream();
    all.writeBytes(event("messageStart", "{\"role\":\"assistant\"}"));
    all.writeBytes(event("contentBlockDelta", "{\"contentBlockIndex\":0,\"delta\":{\"text\":\"Bon\"}}"));
    all.writeBytes(event("contentBlockDelta", "{\"contentBlockIndex\":0,\"delta\":{\"text\":\"jour\"}}"));
    all.writeBytes(event("messageStop", "{\"stopReason\":\"end_turn\"}"));
    all.writeBytes(event("metadata", "{\"usage\":{\"inputTokens\":5,\"outputTokens\":2,\"totalTokens\":7}}"));
    byte[] answer = all.toByteArray();
    Run text = pump(ApiStyle.BEDROCK, new BedrockStyle(), answer, StreamAnswer.Mode.TEXT);
    assertThat(text.out()).isEqualTo("Bonjour");
    assertThat(text.reply().stopReason()).isEqualTo("end_turn");
    assertThat(text.reply().outputTokens()).isEqualTo(2);
    ByteArrayOutputStream raw = new ByteArrayOutputStream();
    StreamAnswer.pump(ApiStyle.BEDROCK, new BedrockStyle(), new ByteArrayInputStream(answer), raw,
        StreamAnswer.Mode.PROVIDER, NodeMemory.UNCOUNTED.reserve(0));
    assertThat(raw.toByteArray()).isEqualTo(answer);
  }

  @Test
  void aReaderThatGoesAwayEndsTheReadAtItsNextWrite() {
    OutputStream gone =
        new OutputStream() {
          @Override
          public void write(int b) throws IOException {
            throw new IOException("the readers have gone");
          }

          @Override
          public void write(byte[] b, int off, int len) throws IOException {
            throw new IOException("the readers have gone");
          }
        };
    assertThatThrownBy(
            () ->
                StreamAnswer.pump(ApiStyle.OPENAI, new OpenAiStyle(),
                    new ByteArrayInputStream(bytes(recorded("openai/stream.sse"))), gone,
                    StreamAnswer.Mode.TEXT, NodeMemory.UNCOUNTED.reserve(0)))
        .isInstanceOf(IOException.class)
        .hasMessage("the readers have gone");
  }
}
