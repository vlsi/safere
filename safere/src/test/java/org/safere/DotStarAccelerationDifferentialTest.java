// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Differential tests against {@link java.util.regex} covering non-DOTALL {@code .}, match-state
 * acceleration, nested {@code .*} simplification, line terminators ({@code \n}, {@code \r}, {@code
 * \r\n}, {@code \u0085}, {@code \u2028}, {@code \u2029}), {@code UNIX_LINES}, greedy vs. reluctant
 * quantifiers, captures, regions, and repeated {@code find()} sequences.
 */
@DisabledForCrosscheck(
    "differential test already compares SafeRE String and UTF-8 matchers with java.util.regex")
class DotStarAccelerationDifferentialTest {

  private static final List<String> PATTERNS =
      List.of(
          ".*",
          "(?d).*",
          "(?s).*",
          ".*?",
          "(?s).*?",
          ".*=.*",
          ".*(?:.*=.*)",
          "(?d).*(?:.*=.*)",
          "(?s).*(?:.*=.*)",
          "(?s).*(?:[\\s\\S]*=.*)",
          ".*(.*=.*)",
          "(.*)=(.*)",
          "foo=.*",
          "(?d)foo=.*",
          "(?s)foo=.*",
          "foo=.*?",
          "(?s)foo=.*?",
          "foo.*$",
          "(?d)foo.*$",
          "(?s)foo.*$",
          "foo[^\\n]*$",
          "foo[^\\r\\n]*$",
          "foo.*\\z",
          "(?s)foo.*\\z",
          "(?m)^foo.*",
          "(?md)^foo.*",
          "(?ms)^foo.*",
          "(?m)^.*=.*$",
          "\\bfoo.*",
          "foo.*bar\\b",
          "foo[^\\u2028]*",
          ".*foo");

  private static final List<String> INPUTS =
      List.of(
          "",
          "=",
          "foo=",
          "foo=bar",
          "a".repeat(200) + "=" + "b".repeat(200),
          "foo=" + "x".repeat(300),
          "foo=" + "x".repeat(100) + "\n" + "y".repeat(100),
          "foo=" + "x".repeat(100) + "\r" + "y".repeat(100),
          "foo=" + "x".repeat(100) + "\r\n" + "y".repeat(100),
          "foo=" + "x".repeat(100) + "\u0085" + "y".repeat(100),
          "foo=" + "x".repeat(100) + "\u2028" + "y".repeat(100),
          "foo=" + "x".repeat(100) + "\u2029" + "y".repeat(100),
          "foo=" + "x".repeat(100) + "\r\n",
          "foo=" + "x".repeat(100) + "\n",
          "foo=" + "x".repeat(100) + "\r",
          "foo=" + "x".repeat(100) + "\u0085",
          "foo=" + "x".repeat(100) + "\u2028",
          "foo=" + "x".repeat(100) + "\u2029",
          "x".repeat(80) + "\u00e9" + "y".repeat(80) + "=" + "z".repeat(80) + "\u2028tail",
          "x".repeat(80)
              + "\u4e2d\ud83d\ude00"
              + "y".repeat(80)
              + "="
              + "z".repeat(80)
              + "\r\nfoo=bar",
          "foo=" + "a\u00e9".repeat(120) + "\nfoo=end",
          "line1=a\nline2=b\rline3=c\r\nline4=d\u0085line5=e\u2028line6=f\u2029line7=g",
          "prefix foo=" + "x".repeat(200) + "bar\nfoo=" + "y".repeat(200) + "bar!");

  @Test
  void matchesLookingAtAndFindSequencesAgreeWithJdk() {
    for (String regex : PATTERNS) {
      Pattern saferePattern = Pattern.compile(regex);
      java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);
      for (String input : INPUTS) {
        assertMatchesAndLookingAtAgree(regex, saferePattern, jdkPattern, input);
        assertFindSequenceAgrees(regex, saferePattern, jdkPattern, input);
      }
    }
  }

  @Test
  void utf8FindSequencesAgreeWithJdk() {
    for (String regex : PATTERNS) {
      Pattern saferePattern = Pattern.compile(regex);
      java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);
      for (String input : INPUTS) {
        assertUtf8FindSequenceAgrees(regex, saferePattern, jdkPattern, input);
      }
    }
  }

  @Test
  void regionsAndBoundsAgreeWithJdk() {
    String text =
        "HEAD\nfoo="
            + "a".repeat(120)
            + "=\u00e9"
            + "b".repeat(120)
            + "\r\nfoo="
            + "c".repeat(120)
            + "\u2028foo="
            + "d".repeat(120)
            + "\r\nTAIL";
    List<int[]> regions =
        List.of(
            new int[] {0, text.length()},
            new int[] {5, text.length() - 4},
            new int[] {5, text.indexOf("\r\n") + 1},
            new int[] {5, text.indexOf("\r\n") + 2},
            new int[] {text.indexOf('\u00e9'), text.indexOf('\u2028') + 1},
            new int[] {text.indexOf('\u2028'), text.length()});

    for (String regex : PATTERNS) {
      Pattern saferePattern = Pattern.compile(regex);
      java.util.regex.Pattern jdkPattern = java.util.regex.Pattern.compile(regex);
      for (int[] region : regions) {
        for (boolean transparent : List.of(false, true)) {
          for (boolean anchoring : List.of(false, true)) {
            Matcher sm =
                saferePattern
                    .matcher(text)
                    .region(region[0], region[1])
                    .useTransparentBounds(transparent)
                    .useAnchoringBounds(anchoring);
            java.util.regex.Matcher jm =
                jdkPattern
                    .matcher(text)
                    .region(region[0], region[1])
                    .useTransparentBounds(transparent)
                    .useAnchoringBounds(anchoring);

            assertThat(sm.matches())
                .as(
                    "matches /%s/ region=[%d,%d) transparent=%s anchoring=%s",
                    regex, region[0], region[1], transparent, anchoring)
                .isEqualTo(jm.matches());
            if (jm.matches()) {
              assertGroupsMatch(regex, sm, jm);
            }

            sm.reset()
                .region(region[0], region[1])
                .useTransparentBounds(transparent)
                .useAnchoringBounds(anchoring);
            jm.reset()
                .region(region[0], region[1])
                .useTransparentBounds(transparent)
                .useAnchoringBounds(anchoring);
            while (true) {
              boolean sf = sm.find();
              boolean jf = jm.find();
              assertThat(sf)
                  .as(
                      "find /%s/ region=[%d,%d) transparent=%s anchoring=%s",
                      regex, region[0], region[1], transparent, anchoring)
                  .isEqualTo(jf);
              if (!jf) {
                break;
              }
              assertGroupsMatch(regex, sm, jm);
            }
          }
        }
      }
    }
  }

  private static void assertMatchesAndLookingAtAgree(
      String regex, Pattern saferePattern, java.util.regex.Pattern jdkPattern, String input) {
    Matcher sm = saferePattern.matcher(input);
    java.util.regex.Matcher jm = jdkPattern.matcher(input);
    assertThat(sm.matches())
        .as("matches /%s/ on len=%d", regex, input.length())
        .isEqualTo(jm.matches());
    if (jm.matches()) {
      assertGroupsMatch(regex, sm, jm);
    }
    sm.reset();
    jm.reset();
    assertThat(sm.lookingAt())
        .as("lookingAt /%s/ on len=%d", regex, input.length())
        .isEqualTo(jm.lookingAt());
    if (jm.lookingAt()) {
      assertGroupsMatch(regex, sm, jm);
    }
  }

  private static void assertFindSequenceAgrees(
      String regex, Pattern saferePattern, java.util.regex.Pattern jdkPattern, String input) {
    Matcher sm = saferePattern.matcher(input);
    java.util.regex.Matcher jm = jdkPattern.matcher(input);
    while (true) {
      boolean sf = sm.find();
      boolean jf = jm.find();
      assertThat(sf).as("find /%s/ on len=%d", regex, input.length()).isEqualTo(jf);
      if (!jf) {
        break;
      }
      assertGroupsMatch(regex, sm, jm);
    }
  }

  private static void assertUtf8FindSequenceAgrees(
      String regex, Pattern saferePattern, java.util.regex.Pattern jdkPattern, String input) {
    byte[] utf8 = input.getBytes(UTF_8);
    int[] charToByte = utf16ToUtf8Offsets(input);
    Utf8Matcher um = saferePattern.matcher(Utf8Input.trusted(utf8));
    java.util.regex.Matcher jm = jdkPattern.matcher(input);
    List<int[]> expected = new ArrayList<>();
    while (jm.find()) {
      // UTF-8 empty-match progress advances at scalar boundaries rather than stopping between
      // halves of an intact UTF-16 surrogate pair.
      if (jm.start() == jm.end()
          && jm.start() > 0
          && jm.start() < input.length()
          && Character.isLowSurrogate(input.charAt(jm.start()))
          && Character.isHighSurrogate(input.charAt(jm.start() - 1))) {
        continue;
      }
      expected.add(new int[] {charToByte[jm.start()], charToByte[jm.end()]});
    }
    List<int[]> actual = new ArrayList<>();
    while (um.find()) {
      actual.add(new int[] {um.start(), um.end()});
    }
    assertThat(actual)
        .as("utf8 find /%s/ on len=%d", regex, input.length())
        .usingRecursiveComparison()
        .isEqualTo(expected);
  }

  private static void assertGroupsMatch(String regex, Matcher sm, java.util.regex.Matcher jm) {
    assertThat(sm.start()).as("start /%s/", regex).isEqualTo(jm.start());
    assertThat(sm.end()).as("end /%s/", regex).isEqualTo(jm.end());
    for (int g = 1; g <= jm.groupCount(); g++) {
      assertThat(sm.start(g)).as("start(%d) /%s/", g, regex).isEqualTo(jm.start(g));
      assertThat(sm.end(g)).as("end(%d) /%s/", g, regex).isEqualTo(jm.end(g));
    }
  }

  private static int[] utf16ToUtf8Offsets(String s) {
    int[] map = new int[s.length() + 1];
    int bytePos = 0;
    for (int i = 0; i < s.length(); ) {
      map[i] = bytePos;
      int cp = s.codePointAt(i);
      int charCount = Character.charCount(cp);
      int utf8Len = cp <= 0x7F ? 1 : cp <= 0x7FF ? 2 : cp <= 0xFFFF ? 3 : 4;
      if (charCount == 2) {
        map[i + 1] = bytePos;
      }
      bytePos += utf8Len;
      i += charCount;
    }
    map[s.length()] = bytePos;
    return map;
  }
}
