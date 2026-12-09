// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import tools.jackson.databind.JsonNode;

/** What came back, whatever the API style. */
record Reply(
    String text,
    String thinking,
    String refusal,
    String model,
    String stopReason,
    boolean cutOff,
    Long inputTokens,
    Long outputTokens,
    Long reasoningTokens,
    JsonNode structured) {}
