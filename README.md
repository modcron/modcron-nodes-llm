# Modcron LLM nodes

LLM and speech nodes for [Modcron](https://github.com/modcron), on one shared service type, **LLM provider**
(`llm-provider`):

- **LLM Completion** (`llm-completion`): one call to a chat model of an OpenAI-compatible server, Anthropic,
  Google Gemini or AWS Bedrock, answered as one message or as a stream. LLM Completion replaces the standard
  nodes' LLM node; a flow that used it needs the node replaced, and its LLM endpoint service added again as an
  LLM provider.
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
The sent attachments are left off the result unless *Keep sent attachments* is on.

**Errors in words.** A 429 is waited out as the provider asks (at most 5 tries). A call is never sent again once it
may have reached the provider; an answer that came but cannot be read says the call was carried out and may have
been charged. Before a call, "Nothing was sent: …" when the server has no working memory for it.

LLM Completion replaces the standard nodes' LLM node: a flow that used it needs the node replaced, and its LLM
endpoint service added again as an LLM provider.

**Streaming** ("Answer as: stream", the text as it arrives on a stream output) comes with Modcron's Node API 0.8.

## Speech

| | OpenAI and compatible servers (Groq, Mistral, local) | Google Gemini | ElevenLabs |
|---|---|---|---|
| Text to Speech | `/audio/speech`; streamed | Interactions API (beta); streamed | `/v1/text-to-speech/{voice}`; streamed |
| Speech to Text | `/audio/transcriptions`, up to 25 MB | audio inline, up to 20 MB per request | Scribe, `/v1/speech-to-text` |
| Voices | OpenAI's built-in list | live list | live list |

- **Text to Speech** puts the audio on the message as an attachment, or, with *Stream the audio*, sends it on the
  `audio` stream output as it is made. Connect `audio` when streaming: the call is made when the message is
  handled, and audio no stream takes is given up after 30 seconds.
- **Speech to Text** writes the transcript of an audio attachment to the result path. The recording is dropped
  from the message that goes on unless *Keep the audio* is on. Uploads are streamed from the attachment.
- **OpenAI Realtime Speech** speaks text through OpenAI's Realtime API, one WebSocket session per message. A
  voice model is not a reader: it usually says the text as written, but may change, add or leave out words. The
  node compares OpenAI's transcript with the text and writes `match` (1: every word) and the differences;
  *Refuse below match* sends weaker speech to the error output.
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

- Audio is held in the server's working memory: a 128 MB server gives nodes 16 MiB, and a larger answer waits
  to be given its memory alone. Realtime Speech caps the audio at *Longest speech* (120 s by default, about
  5.8 MB of wav).
- **Known limit:** on a small server, a transcript can still count the recording it came from (through the
  message's history) even when *Keep the audio* is off. With another large message held at the same time, its
  delivery may then be refused with a memory alarm in words. A fix in the engine is coming: removing an
  attachment will release it from the message's history.
- Not yet tried against the real services: the tests run against stand-ins with the providers' documented
  answer shapes.

## What was tried

None of the providers yet. Every API style and endpoint was tested only against stand-in servers answering with
the shapes in each provider's API reference: OpenAI chat completions, Anthropic Messages, Gemini generateContent,
the Bedrock Converse API with AWS's signing (also checked against AWS's published signing example), and their
streamed answers, and every speech endpoint, OpenAI Realtime included. The first real sign-ins are yours: please report what differs.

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
