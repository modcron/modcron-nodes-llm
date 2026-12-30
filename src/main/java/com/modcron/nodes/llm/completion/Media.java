// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.completion;

import com.modcron.node.Attachment;
import com.modcron.node.FileRef;
import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.Path;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The images and PDFs a call sends: the message's attachments (their own bytes, not copied) and
 * files read under a working-memory lease. Anything else, or more than the limit, is refused in
 * words before any call.
 */
final class Media {
  private Media() {}

  static final Set<String> TYPES =
      Set.of("image/png", "image/jpeg", "image/gif", "image/webp", "application/pdf");

  /**
   * Collects the media into {@code out}; the lease holds what files were read into (close it when
   * the call is done).
   */
  static MemoryLease collect(
      LlmCompletion.Config c, Message in, NodeHost<?> host, long limit, List<Call.Media> out)
      throws NodeError {
    long total = 0;
    String which = c.attachments() == null ? "none" : c.attachments();
    Map<String, Attachment> atts = in.attachments();
    List<Attachment> chosen = new ArrayList<>();
    switch (which) {
      case "all" -> chosen.addAll(atts.values());
      case "named" -> {
        for (String name : names(render(c.attachmentNames(), in))) {
          Attachment a = atts.get(name);
          if (a == null) {
            throw new NodeError(
                "The message has no attachment named '"
                    + name
                    + "'"
                    + (atts.isEmpty() ? " (it has none)" : "; it has " + String.join(", ", atts.keySet())));
          }
          chosen.add(a);
        }
      }
      case "none" -> {}
      default -> throw new NodeError("Attachments is none, all or named, not '" + which + "'");
    }
    for (Attachment a : chosen) {
      total += a.size();
      if (total > limit) {
        throw tooLarge(limit, a.name());
      }
      byte[] b = a.bytesDoNotModify();
      out.add(new Call.Media(a.name(), typeOf(a.name(), a.contentType(), b), b));
    }
    List<String> files;
    try {
      files = MessagePath.files("Files", c.files(), in);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad template: " + e.getMessage(), e);
    }
    if (files.isEmpty()) {
      return LlmCompletion.reserveBeforeSending(host, 0, 0);
    }
    List<FileRef> refs = new ArrayList<>();
    List<Long> counted = new ArrayList<>();
    long fileBytes = 0;
    for (String f : files) {
      FileRef r = host.files().file(f);
      if (!r.exists() || r.isDirectory()) {
        throw new NodeError("There is no file " + r.text());
      }
      long size = r.size();
      total += size;
      fileBytes += size;
      if (total > limit) {
        throw tooLarge(limit, r.text());
      }
      refs.add(r);
      counted.add(size);
    }
    int timeout = c.timeoutSeconds() == null ? 120 : Math.max(1, c.timeoutSeconds());
    MemoryLease lease = LlmCompletion.reserveBeforeSending(host, fileBytes, timeout);
    try {
      Iterator<Long> sizes = counted.iterator();
      for (FileRef r : refs) {
        byte[] b = read(r, sizes.next());
        String name = r.path().substring(r.path().lastIndexOf('/') + 1);
        out.add(new Call.Media(name, typeOf(name, null, b), b));
      }
      return lease;
    } catch (NodeError | RuntimeException e) {
      lease.close();
      throw e;
    }
  }

  /**
   * The file's bytes, read into one array of the size it was counted at: read in pieces and joined,
   * they would take twice the memory reserved for them.
   */
  static byte[] read(FileRef r, long size) throws NodeError {
    try (InputStream s = r.read()) {
      byte[] b = new byte[Math.toIntExact(size)];
      int n = s.readNBytes(b, 0, b.length);
      if (n == b.length && s.read() >= 0) {
        throw new NodeError(
            r.text() + " grew while it was read. Nothing was sent: send the message again once the file is whole.");
      }
      return n == b.length ? b : Arrays.copyOf(b, n);
    } catch (IOException e) {
      throw new NodeError("Could not read " + r.text() + ": " + e.getMessage(), e);
    }
  }

  private static NodeError tooLarge(long limit, String name) {
    return new NodeError(
        "The attachments and files come to more than "
            + limit / (1024 * 1024)
            + " MB with "
            + name
            + " (Largest attachments): send fewer or smaller ones, or raise the limit");
  }

  /** The content type: as given when it is one of ours, else from the first bytes. */
  static String typeOf(String name, String given, byte[] b) throws NodeError {
    String g = given == null ? "" : given.toLowerCase(Locale.ROOT).replaceAll(";.*", "").strip();
    if (g.equals("image/jpg")) {
      g = "image/jpeg";
    }
    if (TYPES.contains(g)) {
      return g;
    }
    String sniffed = sniff(b);
    if (sniffed != null) {
      return sniffed;
    }
    throw new NodeError(
        name
            + " is "
            + (g.isEmpty() ? "of no known type" : g)
            + ": only PNG, JPEG, GIF and WebP images and PDFs can be sent");
  }

  static String sniff(byte[] b) {
    if (starts(b, 0x89, 'P', 'N', 'G')) {
      return "image/png";
    }
    if (starts(b, 0xFF, 0xD8, 0xFF)) {
      return "image/jpeg";
    }
    if (starts(b, 'G', 'I', 'F', '8')) {
      return "image/gif";
    }
    if (b.length >= 12 && starts(b, 'R', 'I', 'F', 'F') && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
      return "image/webp";
    }
    if (starts(b, '%', 'P', 'D', 'F', '-')) {
      return "application/pdf";
    }
    return null;
  }

  private static boolean starts(byte[] b, int... magic) {
    if (b.length < magic.length) {
      return false;
    }
    for (int i = 0; i < magic.length; i++) {
      if ((b[i] & 0xff) != magic[i]) {
        return false;
      }
    }
    return true;
  }

  private static String render(String template, Message in) throws NodeError {
    if (template == null || template.isBlank()) {
      return "";
    }
    try {
      return Path.render(template, in);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad template: " + e.getMessage(), e);
    }
  }

  static List<String> names(String s) {
    Set<String> out = new LinkedHashSet<>();
    for (String n : s.split(",")) {
      if (!n.isBlank()) {
        out.add(n.strip());
      }
    }
    return List.copyOf(out);
  }

  static List<String> lines(String s) {
    List<String> out = new ArrayList<>();
    for (String n : s.split("\\R")) {
      if (!n.isBlank()) {
        out.add(n.strip());
      }
    }
    return out;
  }
}
