// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.node.MemoryEstimate;
import com.modcron.node.NodeError;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The words to get right of Speech to Text (the config field {@code keywords}): names and terms the
 * transcript should get right, one per line. Each provider takes them its own way; the limits a
 * provider states are checked here, before anything is sent, and refused in words naming the word and
 * the limit.
 */
final class Keywords {
  private Keywords() {}

  /** ElevenLabs: the most keyterms in one request. */
  static final int ELEVENLABS_MOST = 1000;

  /** ElevenLabs: the longest keyterm, in characters. */
  static final int ELEVENLABS_LONGEST = 50;

  /** ElevenLabs: the most words in one keyterm. */
  static final int ELEVENLABS_WORDS = 5;

  /** ElevenLabs: characters a keyterm cannot hold. */
  static final String ELEVENLABS_REFUSES = "<>{}[]\\";

  /** OpenAI's keywords: characters a keyword cannot hold (the whole request is refused). */
  static final String OPENAI_REFUSES = "<>";

  /** The prompt of Whisper-style models: the most tokens, as OpenAI and Groq state it. */
  static final int PROMPT_TOKENS = 224;

  /** Tokens are counted, without the model's tokenizer, at one for each 3 bytes (names take many). */
  static final int BYTES_PER_TOKEN = 3;

  /** The keywords of a rendered field: one per line, blanks and repeats dropped, order kept. */
  static List<String> parse(String rendered) {
    if (rendered == null || rendered.isBlank()) {
      return List.of();
    }
    LinkedHashSet<String> all = new LinkedHashSet<>();
    for (String line : rendered.split("\\R")) {
      String k = line.strip();
      if (!k.isEmpty()) {
        all.add(k);
      }
    }
    return List.copyOf(all);
  }

  /**
   * Refuses in words, before the text is split into words and before anything is sent, a field text
   * that could not be held in this server's working memory.
   */
  static void requireRoom(String text, com.modcron.node.NodeHost<?> host) throws NodeError {
    if (text == null) {
      return;
    }
    long need = MemoryEstimate.text(text.length());
    long share = host.memory().share();
    if (share > 0 && need > share) {
      throw new NodeError(
          "Nothing was sent: the words to get right hold "
              + text.length()
              + " characters, which take about "
              + Audio.size(need)
              + " of working memory, more than this server's "
              + Audio.size(share)
              + ". Shorten the list");
    }
  }

  /** What the words take of working memory: their text, as the form or the prompt holds it. */
  static long memory(List<String> keywords) {
    long n = 0;
    for (String k : keywords) {
      n += k.length() + 1;
    }
    return MemoryEstimate.text(n);
  }

  /** ElevenLabs' stated limits, each refused in words naming the keyword. */
  static void checkElevenLabs(List<String> keywords) throws NodeError {
    if (keywords.size() > ELEVENLABS_MOST) {
      throw new NodeError(
          "There are "
              + keywords.size()
              + " words to get right; ElevenLabs takes at most "
              + ELEVENLABS_MOST
              + ". Remove "
              + (keywords.size() - ELEVENLABS_MOST));
    }
    for (String k : keywords) {
      int length = k.codePointCount(0, k.length());
      if (length > ELEVENLABS_LONGEST) {
        throw new NodeError(
            "The word '"
                + shown(k)
                + "' has "
                + length
                + " characters; ElevenLabs takes at most "
                + ELEVENLABS_LONGEST
                + " in one word or phrase");
      }
      int words = k.split("\\s+").length;
      if (words > ELEVENLABS_WORDS) {
        throw new NodeError(
            "The word '"
                + shown(k)
                + "' has "
                + words
                + " words; ElevenLabs takes at most "
                + ELEVENLABS_WORDS
                + " in one phrase");
      }
      refuseCharacters(k, ELEVENLABS_REFUSES, "ElevenLabs");
    }
  }

  /** OpenAI's keywords: none may hold the characters it refuses the request for. */
  static void checkOpenAi(List<String> keywords) throws NodeError {
    for (String k : keywords) {
      refuseCharacters(k, OPENAI_REFUSES, "OpenAI");
    }
  }

  private static void refuseCharacters(String keyword, String refused, String who)
      throws NodeError {
    for (int i = 0; i < keyword.length(); i++) {
      char c = keyword.charAt(i);
      if (refused.indexOf(c) >= 0) {
        StringBuilder all = new StringBuilder();
        for (char r : refused.toCharArray()) {
          all.append(all.isEmpty() ? "" : " ").append(r);
        }
        throw new NodeError(
            "The word '"
                + shown(keyword)
                + "' holds '"
                + c
                + "', which "
                + who
                + " does not take (not allowed: "
                + all
                + "). Take it out");
      }
    }
  }

  /** The keywords as a short sentence, for a prompt or an instruction. */
  static String sentence(String lead, List<String> keywords) {
    return lead + String.join(", ", keywords) + ".";
  }

  /**
   * The prompt with the keywords added after its own text; when the model is {@code limited}
   * (Whisper-style), refused in words if the two are more than its prompt takes.
   */
  static String intoPrompt(String prompt, List<String> keywords, String who, boolean limited)
      throws NodeError {
    String glossary = sentence("Spellings: ", keywords);
    String all = prompt == null ? glossary : prompt + " " + glossary;
    if (!limited) {
      return all;
    }
    long tokens = tokens(all);
    if (tokens > PROMPT_TOKENS) {
      throw new NodeError(
          "The prompt and the words to get right together come to about "
              + tokens
              + " tokens; "
              + who
              + " takes a prompt of at most "
              + PROMPT_TOKENS
              + " tokens, and the words to get right go into it. Shorten the words to get right or the prompt");
    }
    return all;
  }

  /** An estimate of the tokens of {@code text}: no tokenizer is bundled. */
  static long tokens(String text) {
    long bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    return (bytes + BYTES_PER_TOKEN - 1) / BYTES_PER_TOKEN;
  }

  private static String shown(String keyword) {
    return keyword.length() <= 60 ? keyword : keyword.substring(0, 57) + "...";
  }
}
