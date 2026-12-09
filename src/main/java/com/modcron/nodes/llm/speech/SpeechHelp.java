// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

/** Help texts the speech node types share. */
final class SpeechHelp {
  private SpeechHelp() {}

  static final String PROVIDER =
      "The LLM provider service to use: OpenAI or an OpenAI-compatible server (Groq, Mistral, a"
          + " local server), Google Gemini or ElevenLabs. It holds the address and the API key;"
          + " nodes hold no key. Anthropic, Azure OpenAI's own speech routes and AWS Bedrock are"
          + " refused in words.";

  static final String NOT_YET =
      " Not offered yet: Google Cloud Speech-to-Text and Text-to-Speech (they sign in with a"
          + " service account), Deepgram, and OpenAI's Realtime API. Anthropic offers neither text"
          + " to speech nor speech to text.";

  static final String GEMINI_BETA =
      " Gemini is used through Google's beta Interactions API (v1beta), which may change; the"
          + " provider service's base URL stays editable.";

  static final String NOT_TRIED =
      " Not yet tried against the real services: its tests run against stand-ins.";

  static final String RESULT_PATH = "Where the result object is written. Must be under payload.";

  static final String TIME_LIMIT =
      "How long to wait for the provider's answer, in seconds, including reading it.";
}
