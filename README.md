# Modcron LLM nodes

LLM and speech nodes for [Modcron](https://github.com/modcron), on one shared service type, **LLM provider**
(`llm-provider`):

- **LLM Completion** (`llm-completion`): one call to a chat model of an OpenAI-compatible server, Anthropic,
  Google Gemini or AWS Bedrock, answered as one message or streamed as it arrives. LLM Completion replaces the standard nodes' LLM node;
  flows saved with that node run unchanged once this plugin is installed (see "Upgrading from standard nodes
  before 0.5").
- **Agent** (`agent`), **Agent Tool** (`agent-tool`) and **Tool Result** (`tool-result`): a chat model that
  works in rounds with tools you build as ordinary flows (see [Agent](#agent)). Needs Node API 0.10.
- **Text to Speech** (`text-to-speech`), **Speech to Text** (`speech-to-text`) and **OpenAI Realtime Speech**
  (`openai-realtime-speech`): see [Speech](#speech).

## The LLM provider service

| Provider | API style | Base URL | Key sent as |
|---|---|---|---|
| OpenAI | openai | `https://api.openai.com/v1` | `Authorization: Bearer` |
| Azure OpenAI | openai | `https://YOUR-RESOURCE.openai.azure.com/openai/v1` | `api-key` |
| Anthropic | anthropic | `https://api.anthropic.com/v1` | `x-api-key` (+ `anthropic-version`) |
| Google Gemini | gemini | `https://generativelanguage.googleapis.com/v1beta` | `x-goog-api-key` |
| AWS Bedrock | bedrock | `https://bedrock-runtime.{region}.amazonaws.com` | AWS Signature V4, or a Bedrock API key as Bearer |
| Mistral | openai | `https://api.mistral.ai/v1` | Bearer |
| Groq | openai | `https://api.groq.com/openai/v1` | Bearer |
| OpenRouter | openai | `https://openrouter.ai/api/v1` | Bearer |
| DeepSeek | openai | `https://api.deepseek.com` | Bearer |
| xAI | openai | `https://api.x.ai/v1` | Bearer |
| Ollama | openai | `http://localhost:11434/v1` | Bearer (optional) |
| LM Studio | openai | `http://localhost:1234/v1` | Bearer (optional) |
| vLLM | openai | `http://localhost:8000/v1` | Bearer (optional, `--api-key`) |
| ElevenLabs (speech only) | elevenlabs | `https://api.elevenlabs.io` (or a residency address) | `xi-api-key` |
| custom | any | your own | the style's |

The base URL carries the API's version part. An openai or anthropic base URL typed with no path at all gets
`/v1` added, as the standard nodes' LLM endpoint service had it.

## LLM Completion

One call to a chat model per message; the result goes to `payload.reply` (or the result path):
`{content, thinking?, model, stopReason, usage: {inputTokens, outputTokens, totalTokens, reasoningTokens?}, raw?}`.
With *Reply format* json or json-schema, `content` is the parsed JSON.

**What each setting becomes**, per API style (checked against each provider's current API reference):

| Setting | openai | anthropic | gemini | bedrock |
|---|---|---|---|---|
| System prompt | `system` message | `system` | `systemInstruction` | `system` |
| Temperature | `temperature` | not sent (not in the current API) | `generationConfig.temperature` | `inferenceConfig.temperature` |
| Top P | `top_p` | not sent | `generationConfig.topP` | `inferenceConfig.topP` |
| Top K | not sent | not sent | `generationConfig.topK` | `additionalModelRequestFields.top_k` |
| Max tokens | `max_completion_tokens` (OpenAI, Azure) or `max_tokens` | `max_tokens` (4096 + budget when empty) | `generationConfig.maxOutputTokens` | `inferenceConfig.maxTokens` |
| Stop sequences | `stop` | `stop_sequences` | `generationConfig.stopSequences` | `inferenceConfig.stopSequences` |
| Seed | `seed` | not sent | `generationConfig.seed` | not sent |
| Reply format json | `response_format: json_object` | instruction in the system prompt | `responseMimeType: application/json` | instruction in the system prompt |
| Reply format json-schema | `response_format: json_schema` (strict) | `output_config.format` | `responseJsonSchema` | `outputConfig.textFormat` |
| Reasoning effort | `reasoning_effort` | `output_config.effort`; none: thinking off | `thinkingConfig.thinkingLevel`; none: budget 0 | `outputConfig.effort` |
| Thinking budget | not sent | `thinking: {type: enabled, budget_tokens}` | `thinkingConfig.thinkingBudget` | `additionalModelRequestFields.thinking` |
| Attachments (images, PDFs) | `image_url` / `file` parts | `image` / `document` blocks | `inlineData` parts | `image` / `document` blocks |

**Other parameters** is a JSON object merged into the request body last: it adds fields and replaces the ones above,
and an object is merged into an object of the same name field by field. Anything else is refused in words.

**Attachments and files** (PNG, JPEG, GIF, WebP, PDF) are sent as base64 written while the request is sent, so an
image costs no memory beyond the message that carries it; *Largest attachments* (20 MB by default) bounds a call.
The sent attachments are left off the result unless *Keep sent attachments* is on. In *Files*, a value from the
message that brings a `..` into a path, or that leaves the end of a path empty, is refused in words. A line that is one
placeholder and nothing else (`{{payload.files}}`) may give several files, one per line; in any other line a line break
inside a path is refused (one at its end is left off).

**Errors in words.** A 429 is waited out as the provider asks (at most 5 tries). A call is never sent again once it
may have reached the provider; an answer that came but cannot be read says the call was carried out and may have
been charged. Before a call, "Nothing was sent: …" when the server has no working memory for it.

**Streaming.** With *Answer as* `stream`, the reply goes out on the `reply` stream output as it arrives, and the
result follows on `out` once the stream has ended, as with `message`. *Stream carries* `text` (the reply's text,
UTF-8) or `provider events` (the answer exactly as the provider sends it: server-sent events, or AWS's event
stream for Bedrock). Connect `reply` when streaming: the draft check refuses it otherwise.

- The call is made when the message is handled: a refusal (a status outside 200 to 299) goes to the error output
  and nothing is streamed.
- A stream that breaks off midway ends as failed, and the message goes to the error output saying the call may
  have been charged. A reply that arrived whole but cannot be used (a refusal, a JSON reply that is not JSON) is
  streamed, then goes to the error output in words.
- The time limit bounds the start of the answer, then how long the provider may send nothing; a steady reply is
  never cut by it. The reply's text is also kept for the result, up to 10 MB. A longer
  reply, or one the server has no working memory to keep, is still streamed whole: the node stops keeping its
  copy, and the result on `out` says in words that the text went out on `reply` and is not in the result. Only
  when the server cannot give even the small buffer to read the stream is it ended, in words.
  *Keep the raw answer* gives nothing when streaming.
- Known limit: right after a deploy a stream may be refused in words if the next node hasn't started yet; nothing is sent.

## Agent

An Agent runs a chat model in **rounds**. In each round the model answers, or asks for **tools**. Each tool is
an ordinary flow that starts with an **Agent Tool** trigger and ends in a **Tool Result**; the Agent hands the
**tool call** to that flow and sends what comes back to the model. No lines are drawn between an Agent and its
tools: you pick them in the Agent's *Tools* list.

**A worked example: a chat that can look up the weather.**

```
HTTP In /chat (Reply: connector) ─► Agent ──┐
                  Tools: get_weather        └─► HTTP In's reply connector

Agent Tool get_weather ─► HTTP Request (api…/{{payload.city}}) ─► Tool Result
  parameter city: string, required
```

HTTP In answers through its reply connector (*Reply: connector*, what a new HTTP In gets): the Agent's `out` is wired
back to it, and *Answer body* `{{payload.answer}}` sends the model's words. A question comes in. In round 1 the model asks for `get_weather({"city":"Hamburg"})`. The Agent hands the message
to the tool's flow, with the payload replaced by the arguments and the same trace. HTTP Request fetches the
weather and Tool Result sends it back. In round 2 the model answers in words, and the answer leaves by `out`
and goes back to the caller.
The debug view shows the whole run as one trace.

**Agent Tool** (trigger)

| Setting | |
|---|---|
| Tool name | What the model calls it: a letter or `_` first, then letters, digits, `_` or `-`, 64 at most (every provider takes it). |
| Description | What the model reads to choose it. |
| Parameters | Rows of name, type, required, description: the JSON Schema the model is given. Arguments are checked before the flow runs; a call that does not fit is answered to the model in words, and the flow never runs. |
| Time limit | 60 s unless set (at most 1 hour). After it the model is told the tool gave no result within that time. |
| Also from other namespaces | Ticked, Agents in other namespaces can pick it. |

Trigger it by hand to run one call with typed arguments.

**Tool Result** answers the call its message carries, then sends the message on by `answered`, or by
`nobody-waiting` when no Agent waits for it any more (the Agent gave up, or the message came from no Agent).
*Result* (default `payload`) is what goes back, *Send as* auto, text or JSON. *This is an error* (never, always,
when a path is true) makes the model read it as an error: wire a node's error output into a Tool Result set to
*always*, and the model reads the error's words. *Largest result* (64 KB unless set, at most 1,024 KB) cuts a
longer result, and the model is told: "(cut at 64.0 KB of 8.0 MB)".

**Agent**

| Setting | |
|---|---|
| Provider, Model, System prompt, Prompt, Messages path | As LLM Completion. *Messages path* reads an earlier conversation in. |
| Tools | The Agent Tools it may use, kept by node id (a renamed tool keeps working). |
| Most rounds | 10 unless set. One round is one model call. |
| Time limit | 300 s unless set: the whole run, tool waits included. |
| Token budget | Optional: stops after the round that passes it. |
| Answer as, Temperature, Max tokens, Reasoning effort, Other parameters | As LLM Completion. |
| Workers | How many runs it does at once, 16 unless set; more wait in its inbox. A run holds one worker while its tools work. |

On `out`: `{answer, rounds, toolCalls: [{round, tool, arguments, result or error, ms}], usage, model, messages}`.
`messages` is the conversation including this run, for the next turn: keep it where you like (context, a store)
and give it back by *Messages path*. A run that reaches a bound (rounds, time, tokens) leaves by the error output
in words, with the tool calls so far.

**What the model is told, in words.** A tool's error is a result, so one failing tool does not end the run. So
are "no result within 60 s", "may have been carried out; its result was lost" and "no room in this server's
working memory" for a result that does not fit. The model decides what to do next.

**Never called twice.** A tool call is handed over once and never sent again by the Agent or the engine: a tool may
already have acted. A run cut short by a deploy, a stop or a reset is not run again; its message leaves by the error
output in words.

**Several calls in one round** go out together (up to 16) and are told apart by their call id, since they share
the run's trace.

**Memory.** Each result is held in the server's working memory from the moment it arrives, and the conversation is
held for the run and grown before each model call, with the request's own copy. When the memory is short, a result
that does not fit is told to the model in words, or the run ends in words; the server is never stopped by it.
Under heavy load a round may end only at its tools' time limit.

**How each API style is sent tools** (checked against each provider's API reference):

| | openai | anthropic | gemini | bedrock |
|---|---|---|---|---|
| Tools offered | `tools[].function` (`parameters`) | `tools[]` (`input_schema`) | `tools[].functionDeclarations` (`parametersJsonSchema`) | `toolConfig.tools[].toolSpec` (`inputSchema.json`) |
| A call | `tool_calls[]` (arguments as JSON text) | `tool_use` block | `functionCall` part | `toolUse` block |
| A result | `role: tool` message, `tool_call_id` | `tool_result` block, `is_error` | `functionResponse` part, `output` or `error` | `toolResult` block, `status: error` for an error |

The model's own turn is sent back as it came: Anthropic thinking blocks, Gemini thought signatures and DeepSeek
reasoning, which some providers need for the next round.

**Not yet tried against a real provider.** The Agent was tested only against stand-in model servers answering in
each API style's shapes (openai, anthropic, gemini, bedrock), and in flows on a real Modcron engine with Agent
Tool flows; no real model has picked a tool yet.

## Upgrading from standard nodes before 0.5

Standard nodes 0.5 no longer have the LLM node. Flows made with it keep running once this plugin is installed:
it also has the node type `llm`, **LLM (before 0.5)**, and the service type `llm-endpoint`, **LLM endpoint (before
0.5)**. They read the settings exactly as they were saved, with the API key still in its secret field, and run as
LLM Completion against the same address.

- Install LLM (Settings › Browse plugins). The LLM nodes start then; nothing needs redoing or deploying again.
- Until it is installed, those nodes are not started ("node type 'llm' is not installed") and the rest of the
  flow runs; the draft check refuses a deploy until the plugin is installed.
- What differs from the standard node: a 5xx or a time-out is no longer sent again, since the call may have
  reached the provider (a 429 is still waited out), so *Retries* is kept but unused; the result also has
  `thinking` where the provider gives it.
- For new flows use LLM Completion with an LLM provider service: more settings, attachments and providers. The
  two old types are not offered for new nodes and services.

## Speech

| | OpenAI and compatible servers (Groq, Mistral, local) | Google Gemini | ElevenLabs |
|---|---|---|---|
| Text to Speech | `/audio/speech`; streamed | Interactions API (beta); streamed | `/v1/text-to-speech/{voice}`; streamed |
| Speech to Text | `/audio/transcriptions`, up to 25 MB | audio inline, up to 20 MB per request | Scribe, `/v1/speech-to-text` |
| Voices | OpenAI's built-in list | live list | live list |

- **Text to Speech** puts the audio on the message as an attachment, or, with *Stream the audio*, sends it on the
  `audio` stream output as it is made, the result following on `out` once the audio has ended. Connect `audio`
  when streaming: the call is made when the message is handled.
- **Speech to Text** writes the transcript of an audio attachment to the result path. The recording is dropped
  from the message that goes on unless *Keep the audio* is on. Uploads are streamed from the attachment. Before
  the upload, the node sets aside the memory to read the longest transcript the recording could bring, so a
  transcript is never lost once the recording is sent; if the server cannot give it, nothing is sent.
- **Words to get right** (Speech to Text) are names, product names and technical terms the transcript should get
  right, one per line, each provider getting them its own way: ElevenLabs as `keyterms` (at most 1000, each at most 50 characters and 5
  words, none with `< > { } [ ] \`), Mistral as `context_bias`, OpenAI's gpt-transcribe as `keywords`. For other
  OpenAI models, Groq and compatible servers they are added to the prompt after its own text (those models take
  a prompt of at most 224 tokens), and for Gemini to the instruction. A limit a provider states is checked
  before anything is sent. Empty: the request is the same as without the field.
- **OpenAI Realtime Speech** speaks text through OpenAI's Realtime API, one WebSocket session per message. A
  voice model is not a reader: it usually says the text as written, but may change, add or leave out words. The
  node compares OpenAI's transcript with the text and writes `match` (1: every word) and the differences;
  *Refuse below match* sends weaker speech to the error output. With *Stream the audio*, the speech goes out
  on the `audio` stream output as it is spoken and is not held; the result, with the match, follows on `out`.
- **OpenAI's text-to-speech models** (tts-1, tts-1-hd, gpt-4o-mini-tts) shut down on 6 January 2027; whisper-1
  and the gpt-4o transcribe models on 26 February 2027 (use gpt-transcribe). After that, OpenAI's refusal is said
  in plain words with where to go instead. Compatible servers are not affected.
- **Gemini** is used through Google's beta Interactions API (`v1beta`), which may change.
- **Not offered yet:** Google Cloud Speech-to-Text and Text-to-Speech (service-account sign-in), Deepgram, a
  long-lived two-way Realtime conversation, and streaming of transcripts. **Anthropic** offers neither text to
  speech nor speech to text.
- A call is never sent again once it may have arrived. An answer that came but cannot be used says the call was
  carried out and may have been charged. Simulate sends nothing.

### Limits

- Audio is held in the server's working memory: a server with little memory gives each node a small share, and a larger answer waits
  to be given its memory alone. Realtime Speech caps the audio at *Longest speech* (120 s by default, about
  5.8 MB of wav).
- A transcript does not count the recording it came from once *Keep the audio* is off: the message's history
  keeps only a description of the removed attachment.
- Large messages share what all the inboxes may hold in memory: on a server with little memory a 24 MB recording and 20 MB of
  speech may not fit together, and the second is then refused in words.
- Streamed speech: right after a deploy a stream may be refused in words if the next node hasn't started yet; nothing is sent.
- Not yet tried against the real services: the tests run against stand-ins with the providers' documented
  answer shapes.

## What was tried

None of the providers yet. Every API style and endpoint was tested only against stand-in servers answering with
the shapes in each provider's API reference: OpenAI chat completions, Anthropic Messages, Gemini generateContent,
the Bedrock Converse API with AWS's signing (also checked against AWS's published signing example), and their
streamed answers, every speech endpoint, OpenAI Realtime included, and the Agent's tool calls and results in
all four API styles. The first real sign-ins are yours: please report what differs.

Using a provider is between you and it; its terms: [OpenAI](https://openai.com/policies/),
[Azure OpenAI](https://learn.microsoft.com/en-us/legal/cognitive-services/openai/code-of-conduct),
[Anthropic](https://www.anthropic.com/legal/commercial-terms), [Google Gemini API](https://ai.google.dev/gemini-api/terms),
[AWS](https://aws.amazon.com/service-terms/), [Mistral](https://mistral.ai/terms), [Groq](https://groq.com/terms-of-use),
[OpenRouter](https://openrouter.ai/terms),
[DeepSeek](https://cdn.deepseek.com/policies/en-US/deepseek-open-platform-terms-of-service.html),
[xAI](https://x.ai/legal/terms-of-service), [ElevenLabs](https://elevenlabs.io/terms-of-use).

## Building

`mvn verify` builds the plugin jar in `target/`. The tests call no provider: they run against stand-in
servers with the providers' recorded answer shapes.

## Licence

Apache License 2.0; see LICENSE and NOTICE.
