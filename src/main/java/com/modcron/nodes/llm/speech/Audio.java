// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.node.Attachment;
import java.util.Locale;
import java.util.Map;

/** Audio formats: the ones Text to Speech offers, and recognising the audio Speech to Text is given. */
final class Audio {
  private Audio() {}

  /** The formats Text to Speech offers, as the form lists them. */
  static final String MP3 = "mp3";

  static final String WAV = "wav";
  static final String OPUS = "opus";
  static final String AAC = "aac";
  static final String FLAC = "flac";
  static final String PCM = "pcm";

  /** The media type of a format Text to Speech makes. */
  static String contentType(String format) {
    return switch (format) {
      case MP3 -> "audio/mpeg";
      case WAV -> "audio/wav";
      case OPUS -> "audio/ogg";
      case AAC -> "audio/aac";
      case FLAC -> "audio/flac";
      case PCM -> "audio/pcm";
      default -> "application/octet-stream";
    };
  }

  /** Media types by file extension, for audio whose attachment says no useful type. */
  private static final Map<String, String> BY_EXTENSION =
      Map.ofEntries(
          Map.entry("mp3", "audio/mpeg"),
          Map.entry("mpga", "audio/mpeg"),
          Map.entry("mpeg", "audio/mpeg"),
          Map.entry("wav", "audio/wav"),
          Map.entry("ogg", "audio/ogg"),
          Map.entry("oga", "audio/ogg"),
          Map.entry("opus", "audio/opus"),
          Map.entry("flac", "audio/flac"),
          Map.entry("aac", "audio/aac"),
          Map.entry("m4a", "audio/mp4"),
          Map.entry("mp4", "audio/mp4"),
          Map.entry("webm", "audio/webm"),
          Map.entry("aiff", "audio/aiff"),
          Map.entry("aif", "audio/aiff"));

  /**
   * The media type of an attachment to transcribe: its own if it says audio or video, else one
   * from its file name's extension, else null (not recognised as audio).
   */
  static String typeOf(Attachment a) {
    String t = a.contentType();
    if (t != null) {
      String bare = t.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
      if (bare.startsWith("audio/") || bare.startsWith("video/")) {
        return bare;
      }
    }
    String name = a.name() == null ? "" : a.name();
    int dot = name.lastIndexOf('.');
    if (dot < 0) {
      return null;
    }
    return BY_EXTENSION.get(name.substring(dot + 1).toLowerCase(Locale.ROOT));
  }

  /** The size in words people read: "3.2 MB", "820 KB", "12 bytes". */
  static String size(long bytes) {
    if (bytes >= 1_000_000) {
      return String.format(Locale.ROOT, "%.1f MB", bytes / 1_000_000.0);
    }
    if (bytes >= 1_000) {
      return (bytes / 1_000) + " KB";
    }
    return bytes + (bytes == 1 ? " byte" : " bytes");
  }
}
