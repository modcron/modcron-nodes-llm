// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** What to ask, whatever the API style. Built from the node's settings and the message. */
record Call(
    String model,
    String system,
    List<Turn> turns,
    Double temperature,
    Double topP,
    Integer topK,
    Integer maxTokens,
    String tokenField,
    List<String> stop,
    Long seed,
    Format format,
    JsonNode schema,
    String reasoning,
    Integer thinkingBudget,
    ObjectNode other) {

  /** How the reply is to be given. */
  enum Format {
    TEXT,
    JSON,
    SCHEMA
  }

  /**
   * One turn of the conversation: text, and media from attachments. {@code raw}, when set, is the
   * turn already in the API style's own shape (an Agent's tool calls and results, or a reply sent
   * back as it came, with the provider's replay data): it is sent as it is.
   */
  record Turn(String role, String text, List<Media> media, JsonNode raw) {
    Turn(String role, String text) {
      this(role, text, List.of(), null);
    }

    Turn(String role, String text, List<Media> media) {
      this(role, text, media, null);
    }

    /** A turn in the API style's own shape, sent as it is. */
    static Turn raw(String role, JsonNode raw) {
      return new Turn(role, "", List.of(), raw);
    }
  }

  /**
   * An image or a document sent with a turn. The bytes are the attachment's own (never copied); in
   * a request they are written as base64 straight into the body, see {@link Body}.
   */
  record Media(String name, String type, byte[] bytes) {
    boolean isImage() {
      return type.startsWith("image/");
    }

    boolean isPdf() {
      return type.equals("application/pdf");
    }

    /** The format word Bedrock wants: png, jpeg, gif, webp, pdf. */
    String shortType() {
      int slash = type.indexOf('/');
      return type.substring(slash + 1);
    }
  }
}
