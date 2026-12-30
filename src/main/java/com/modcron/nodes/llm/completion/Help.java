// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

/** LLM Completion's help texts, with what each field becomes in each API style. */
final class Help {
  private Help() {}

  static final String DESCRIPTION =
      "Makes one call to a chat model and puts the reply into the message. LLM Completion replaces"
          + " the standard nodes' LLM node (flows saved with that node keep running as 'LLM (before"
          + " 0.5)'). It works"
          + " with an LLM provider service of the openai style (OpenAI and the servers that copy its"
          + " chat completions: Azure OpenAI, Mistral, Groq, OpenRouter, DeepSeek, xAI, Ollama, LM"
          + " Studio, vLLM, LiteLLM...), the anthropic style (Messages API), the gemini style"
          + " (generateContent) or the bedrock style (Converse API). The prompts may use {{path}};"
          + " images and PDFs can be sent from the message's attachments or from files. Each"
          + " setting's help says what it becomes in each style; 'Other parameters' adds anything"
          + " else the provider takes. The result is written to the result path as an object:"
          + " content (the reply text, or the parsed JSON for a JSON reply), thinking (the model's"
          + " reasoning, where the provider returns it), model, stopReason, usage (inputTokens,"
          + " outputTokens, totalTokens, reasoningTokens where given) and, if asked, raw (the"
          + " provider's whole answer). With 'Answer as' stream, the reply also goes out on the"
          + " 'reply' stream output as it arrives, and the result follows on 'out' when it has"
          + " ended. A 429 (too many requests) is waited out as the provider"
          + " asks and tried again, at most 5 tries. A call is never sent again once it may have"
          + " reached the provider (after a 5xx, a lost connection or the time limit), so a reply is"
          + " never paid for twice. These go to the error output in words, with the message"
          + " unchanged and the provider's own words: a network failure or the time limit; a status"
          + " outside 200 to 299; an answer that is not understood; a refusal by the model or a"
          + " withheld reply; for a JSON reply, one cut off by the token limit or one that is not"
          + " valid JSON; and, before any call, settings or attachments that cannot work, or no"
          + " working memory for the request. The call really happens, and may cost money, so this"
          + " node is not safe to simulate.";

  static final String MODEL =
      "The model name as the provider knows it, for example gpt-5.1, claude-sonnet-4-5,"
          + " gemini-2.5-flash or (Bedrock) an inference profile id such as"
          + " us.anthropic.claude-sonnet-4-5-20250929-v1:0. May use {{path}}. The list offered comes"
          + " from the provider (not for Bedrock); any other name works too.";

  static final String SYSTEM =
      "Instructions for the model. May use {{path}}. Leave empty for none. openai: a system"
          + " message; anthropic: system; gemini: systemInstruction; bedrock: system.";

  static final String MESSAGES =
      "Optional. A path to a list of {role, content} entries (role user, assistant or system) for"
          + " a conversation, sent before the user prompt. content is text (anything else is sent"
          + " as its JSON text). Where the API has no system turns (anthropic, gemini, bedrock),"
          + " system entries are added to the system prompt.";

  static final String ATTACHMENTS =
      "Which of the message's attachments go with the user prompt: none, all, or those named"
          + " below. Images (PNG, JPEG, GIF, WebP) and PDFs only: another kind is refused in words."
          + " openai: image_url and file content parts (data URLs; PDFs need a model that reads"
          + " files); anthropic: image and document blocks; gemini: inlineData parts; bedrock:"
          + " image and document blocks. Each provider has limits of its own (Anthropic about 5"
          + " MB an image, Bedrock 3.75 MB an image and 4.5 MB a document); a file over them is"
          + " refused by the provider, in its words.";

  static final String KEEP_ATTACHMENTS =
      "Off (the default): the attachments sent to the model are left off the result message, so a"
          + " large image is not carried through the rest of the flow (on a small server, a result"
          + " still carrying it could find no room). On: the result keeps them.";

  static final String FILES =
      "Optional. Files to send as attachments too, one per line, as area:path (for example"
          + " uploads:scans/invoice.pdf). May use {{path}}. Images and PDFs only. A line that is one"
          + " placeholder, such as {{payload.path}}, and nothing else may give several files, one per"
          + " line. A line that is empty for a message sends no file. Refused: a value from"
          + " the message that brings a .. into the path or leaves the end of the path empty"
          + " ({{vars.x}} and {{secrets.x}} are not checked for these), and a line break inside a"
          + " path in any other line. A value such as C:/a or //host/a after other text stays inside the"
          + " folder.";

  static final String MEDIA_LIMIT =
      "The most bytes the attachments and files of one call may have together, in MB (default"
          + " 20, at most 200). They are sent as base64, a third larger, and the request is held in"
          + " working memory while it is sent: a call that does not fit waits for room up to the"
          + " time limit, then goes to the error output in words.";

  static final String TEMPERATURE =
      "Randomness, 0 to 2 (Gemini and Bedrock models may take less). Leave empty for the"
          + " default. openai: temperature; gemini: generationConfig.temperature; bedrock:"
          + " inferenceConfig.temperature. anthropic: not sent (Anthropic's current API takes no"
          + " temperature; use Other parameters for an older model that does).";

  static final String TOP_P =
      "Nucleus sampling, 0 to 1: only the most likely tokens making up this share are"
          + " considered. Leave empty for the default. openai: top_p; gemini:"
          + " generationConfig.topP; bedrock: inferenceConfig.topP; anthropic: not sent, as"
          + " temperature.";

  static final String TOP_K =
      "Only the K most likely tokens are considered. Leave empty for the default. gemini:"
          + " generationConfig.topK; bedrock: additionalModelRequestFields.top_k (Anthropic's"
          + " models on Bedrock); openai and anthropic: not sent (their APIs have none).";

  static final String MAX_TOKENS =
      "The most tokens the reply may have. Leave empty for the provider's default. openai: see"
          + " Token limit field; anthropic: max_tokens, which Anthropic needs: 4096 when empty,"
          + " plus the thinking budget; gemini: generationConfig.maxOutputTokens; bedrock:"
          + " inferenceConfig.maxTokens.";

  static final String TOKEN_FIELD =
      "Only for the openai style: the field that carries Max tokens. auto: max_completion_tokens"
          + " for OpenAI and Azure OpenAI (their reasoning models refuse max_tokens), max_tokens for"
          + " every other server (the field most of them take).";

  static final String STOP =
      "Optional. Text that ends the reply where it appears, one per line (OpenAI takes at most"
          + " 4, Gemini 5). openai: stop; anthropic: stop_sequences; gemini:"
          + " generationConfig.stopSequences; bedrock: inferenceConfig.stopSequences.";

  static final String SEED =
      "Optional. The same seed with the same settings gives the same reply where the model"
          + " allows it. openai: seed; gemini: generationConfig.seed; anthropic and bedrock: not"
          + " sent (their APIs have none).";

  static final String FORMAT =
      "text: the reply as it comes. json: a JSON reply, parsed into content (a reply that is not"
          + " JSON goes to the error output). json-schema: a JSON reply that follows the schema"
          + " below. openai: response_format json_object or json_schema (strict); anthropic:"
          + " output_config.format json_schema, and for plain json an instruction in the system"
          + " prompt; gemini: generationConfig.responseMimeType application/json and"
          + " responseJsonSchema; bedrock: outputConfig.textFormat json_schema, and for plain json"
          + " an instruction in the system prompt. The reply is not checked against the schema"
          + " here.";

  static final String SCHEMA =
      "The JSON Schema the reply must follow: an object, such as {\"type\": \"object\","
          + " \"properties\": {...}, \"required\": [...]}. OpenAI's strict mode wants every"
          + " property required and additionalProperties false.";

  static final String REASONING =
      "Optional. How much a reasoning model thinks before it answers. openai: reasoning_effort"
          + " (none, minimal, low, medium, high, xhigh, max, as the model takes them); anthropic:"
          + " output_config.effort (low to max), and none turns thinking off; gemini:"
          + " generationConfig.thinkingConfig.thinkingLevel (minimal to high, Gemini 3 and later),"
          + " and none sets thinkingBudget 0; bedrock: outputConfig.effort (low to max). A value"
          + " the style does not take is refused in words before the call.";

  static final String BUDGET =
      "Optional. The most tokens the model may spend thinking. anthropic: thinking {type:"
          + " enabled, budget_tokens} (at least 1024, less than Max tokens); gemini:"
          + " generationConfig.thinkingConfig.thinkingBudget (Gemini 2.5); bedrock:"
          + " additionalModelRequestFields.thinking (Anthropic's models on Bedrock); openai: not"
          + " sent (use Reasoning effort).";

  static final String OTHER =
      "Optional. A JSON object of anything else the provider's API takes, merged into the request"
          + " body last: it adds fields and replaces those the settings above made, and an object"
          + " is merged into an object of the same name field by field (so {\"generationConfig\":"
          + " {\"candidateCount\": 1}} keeps the rest of generationConfig). For example"
          + " {\"presence_penalty\": 0.5, \"user\": \"abc\"} (openai) or {\"metadata\": {\"user_id\":"
          + " \"abc\"}} (anthropic). Anything that is not a JSON object is refused in words.";

  static final String RESULT =
      "Where the result object (content, thinking, model, stopReason, usage) is written. Must be"
          + " under payload.";

  static final String TIME_LIMIT =
      "How long to wait for the answer, including reading it (default 120 seconds). A call over"
          + " the limit is not repeated: it may have reached the provider. Answer as stream: how"
          + " long to wait for the answer to start, and then the longest the provider may send"
          + " nothing; a long reply that keeps coming is never cut by it.";

  static final String ANSWER_AS =
      "message: the reply is read whole, then sent on 'out'. stream: the reply goes out on the"
          + " 'reply' stream output as it arrives (connect it to a node that reads streams), and"
          + " the result is sent on 'out' once the stream has ended, as with message. A reply that"
          + " breaks off midway ends the stream as failed and the message goes to the error output"
          + " in words. Keep the raw answer gives nothing when streaming.";

  static final String STREAM_CARRIES =
      "text: the reply's text as UTF-8, piece by piece (no reasoning, no JSON around it)."
          + " provider events: the answer exactly as the provider sends it: server-sent events"
          + " (text/event-stream), or AWS's binary event stream for bedrock.";
}
