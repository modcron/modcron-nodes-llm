// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * How closely what a voice model said matches the text it was asked to say, word by word: 1 is
 * every word as written, 0 none. Case, punctuation and accents are left out of the comparison; a
 * word added, left out or changed counts as one difference.
 */
final class Match {
  private Match() {}

  /** The comparison: the share of words matched, and a few of the differences, in words. */
  record Result(double match, int differences, List<String> examples) {}

  /** The most differences named in a result. */
  static final int EXAMPLES = 10;

  /** Above this many cells the differences are not named, only counted (two rows, little memory). */
  static final long PATH_CELLS = 250_000;

  private static double round(double v) {
    return Math.round(v * 1000) / 1000.0;
  }

  /** The edit distance alone, in two rows. */
  static int distance(List<String> a, List<String> b) {
    int[] prev = new int[b.size() + 1];
    int[] cur = new int[b.size() + 1];
    for (int j = 0; j <= b.size(); j++) {
      prev[j] = j;
    }
    for (int i = 1; i <= a.size(); i++) {
      cur[0] = i;
      for (int j = 1; j <= b.size(); j++) {
        int same = a.get(i - 1).equals(b.get(j - 1)) ? 0 : 1;
        cur[j] = Math.min(Math.min(prev[j] + 1, cur[j - 1] + 1), prev[j - 1] + same);
      }
      int[] t = prev;
      prev = cur;
      cur = t;
    }
    return prev[b.size()];
  }

  static List<String> words(String text) {
    String plain =
        Normalizer.normalize(text == null ? "" : text, Normalizer.Form.NFD)
            .replaceAll("\\p{M}+", "")
            .toLowerCase(Locale.ROOT)
            .replaceAll("[^\\p{L}\\p{N}]+", " ")
            .strip();
    return plain.isEmpty() ? List.of() : List.of(plain.split(" "));
  }

  static Result compare(String asked, String said) {
    List<String> a = words(asked);
    List<String> b = words(said);
    int n = a.size();
    int m = b.size();
    if (n == 0 && m == 0) {
      return new Result(1, 0, List.of());
    }
    if ((long) n * m > PATH_CELLS) {
      int diff = distance(a, b);
      return new Result(round(1.0 - (double) diff / Math.max(n, m)), diff, List.of());
    }
    // Edit distance on words, with the path kept to name the differences
    int[][] d = new int[n + 1][m + 1];
    for (int i = 0; i <= n; i++) {
      d[i][0] = i;
    }
    for (int j = 0; j <= m; j++) {
      d[0][j] = j;
    }
    for (int i = 1; i <= n; i++) {
      for (int j = 1; j <= m; j++) {
        int same = a.get(i - 1).equals(b.get(j - 1)) ? 0 : 1;
        d[i][j] = Math.min(Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + same);
      }
    }
    List<String> examples = new ArrayList<>();
    int i = n;
    int j = m;
    while (i > 0 || j > 0) {
      if (i > 0 && j > 0 && a.get(i - 1).equals(b.get(j - 1)) && d[i][j] == d[i - 1][j - 1]) {
        i--;
        j--;
      } else if (i > 0 && j > 0 && d[i][j] == d[i - 1][j - 1] + 1) {
        examples.add("'" + a.get(i - 1) + "' said as '" + b.get(j - 1) + "'");
        i--;
        j--;
      } else if (i > 0 && d[i][j] == d[i - 1][j] + 1) {
        examples.add("'" + a.get(i - 1) + "' left out");
        i--;
      } else {
        examples.add("'" + b.get(j - 1) + "' added");
        j--;
      }
    }
    java.util.Collections.reverse(examples);
    int diff = d[n][m];
    return new Result(
        round(1.0 - (double) diff / Math.max(n, m)),
        diff,
        examples.size() > EXAMPLES ? List.copyOf(examples.subList(0, EXAMPLES)) : List.copyOf(examples));
  }
}
