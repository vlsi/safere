// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Whitebox tests for non-DOTALL and match-state {@link StateAccelerator} construction in {@link
 * Dfa} and {@link StartRegisterSearch}, and escape-scanner equivalence across {@link
 * StringInputScanner}, {@link StringRegionInputScanner}, {@link Utf8InputScanner}, {@link
 * ByteSwarScan}, and {@link ByteVectorScan}.
 */
@DisabledForCrosscheck("tests package-private SafeRE acceleration internals")
class StateAccelerationTest {

  @Test
  void dfaAcceleratesNonDotallAndMatchStates() {
    String input = "foo=" + "x".repeat(256);

    // Non-DOTALL trailing `.*`: accepting state accelerated with ('\n', '\r') and
    // skipsNonAscii=false
    Pattern nonDotall = Pattern.compile("foo=.*");
    Dfa dfa = nonDotall.forwardFirstMatchDfa();
    Dfa.SearchResult res = dfa.doSearch(input, 0, true, false);
    assertThat(res).isNotNull();
    assertThat(res.matched()).isTrue();
    assertThat(res.pos()).isEqualTo(input.length());
    DfaInvariants.check(dfa);
    Dfa.State matchState = findMatchStateWithAccelerator(dfa);
    assertThat(matchState).isNotNull();
    assertThat(matchState.accelerator).isEqualTo(new StateAccelerator.AsciiPairEscape('\n', '\r'));
    assertThat(matchState.accelSkipsNonAscii).isFalse();

    // UNIX_LINES trailing `.*`: accepting state accelerated with ('\n') and skipsNonAscii=true
    Pattern unixLines = Pattern.compile("(?d)foo=.*");
    Dfa unixDfa = unixLines.forwardFirstMatchDfa();
    Dfa.SearchResult unixRes = unixDfa.doSearch(input, 0, true, false);
    assertThat(unixRes).isNotNull();
    assertThat(unixRes.matched()).isTrue();
    assertThat(unixRes.pos()).isEqualTo(input.length());
    Dfa.State unixMatch = findMatchStateWithAccelerator(unixDfa);
    assertThat(unixMatch).isNotNull();
    assertThat(unixMatch.accelerator).isEqualTo(new StateAccelerator.SingleAsciiEscape('\n'));
    assertThat(unixMatch.accelSkipsNonAscii).isTrue();

    // DOTALL trailing `.*`: accepting state accelerated with NoAsciiEscape and skipsNonAscii=true
    Pattern dotall = Pattern.compile("(?s)foo=.*");
    Dfa dotallDfa = dotall.forwardFirstMatchDfa();
    Dfa.SearchResult dotallRes = dotallDfa.doSearch(input, 0, true, false);
    assertThat(dotallRes).isNotNull();
    assertThat(dotallRes.matched()).isTrue();
    assertThat(dotallRes.pos()).isEqualTo(input.length());
    Dfa.State dotallMatch = findMatchStateWithAccelerator(dotallDfa);
    assertThat(dotallMatch).isNotNull();
    assertThat(dotallMatch.accelerator).isSameAs(StateAccelerator.NoAsciiEscape.INSTANCE);
    assertThat(dotallMatch.accelSkipsNonAscii).isTrue();

    // Non-DOTALL non-match state (before '=' in `.*=.*`): accelerated with skipsNonAscii=false
    Pattern eq = Pattern.compile(".*=.*");
    Dfa eqDfa = eq.forwardFirstMatchDfa();
    Dfa.SearchResult eqRes =
        eqDfa.doSearch("x".repeat(256) + "=" + "y".repeat(256), 0, true, false);
    assertThat(eqRes).isNotNull();
    assertThat(eqRes.matched()).isTrue();
    assertThat(eqRes.pos()).isEqualTo(513);
    Dfa.State startState = eqDfa.startState(new StringInputScanner("x"), 0, true);
    assertThat(startState.accelerator)
        .isEqualTo(new StateAccelerator.AsciiTripleEscape('\n', '\r', '='));
    assertThat(startState.accelSkipsNonAscii).isFalse();
  }

  @Test
  void startRegisterSearchAcceleratesMatchStates() {
    String input = "prefix foo=" + "x".repeat(512) + "\ntrailing";
    for (String regex : List.of("foo=.*", "(?d)foo=.*", "(?s)foo=.*")) {
      Pattern pattern = Pattern.compile(regex);
      StartRegisterSearch search = pattern.startRegisterSearch(new Pattern.ThreadCache());
      assertThat(search).isNotNull();
      for (InputScanner scanner :
          List.of(new StringInputScanner(input), new Utf8InputScanner(input.getBytes(UTF_8)))) {
        long result = search.searchForTesting(scanner, 0);
        int expectedStart = input.indexOf("foo=");
        int expectedEnd = regex.startsWith("(?s)") ? input.length() : input.indexOf('\n');
        assertThat(result)
            .as("%s on %s", regex, scanner.getClass().getSimpleName())
            .isEqualTo(((long) expectedStart << 32) | expectedEnd);
      }
    }

    // Dense short skips trigger demotion and cooldown re-arm without changing match semantics.
    Pattern dotStar = Pattern.compile("foo=.*");
    String dense = "foo=" + "a\u00e9".repeat(200);
    Matcher denseMatcher = dotStar.matcher(dense);
    assertThat(denseMatcher.find()).isTrue();
    assertThat(denseMatcher.start()).isEqualTo(0);
    assertThat(denseMatcher.end()).isEqualTo(dense.length());
    for (int i = 0; i < 600; i++) {
      Matcher shortLines = dotStar.matcher("foo=ab\n");
      assertThat(shortLines.find()).isTrue();
      assertThat(shortLines.end()).isEqualTo(6);
    }
    Matcher longAfterCooldown = dotStar.matcher(input);
    assertThat(longAfterCooldown.find()).isTrue();
    assertThat(longAfterCooldown.start()).isEqualTo(input.indexOf("foo="));
    assertThat(longAfterCooldown.end()).isEqualTo(input.indexOf('\n'));
  }

  @Test
  void startRegisterSearchRecoversAccelerationWithinSingleSearchAndAcrossSearches() {
    // Single-search recovery: sustained short skips demote the state (>= ACCEL_SHORT_SKIP_LIMIT),
    // then position-based backoff re-arms it so the long span accelerates instead of staying scalar
    // for the rest of the search.
    // `x(?:[^x]*x)*y` has a single escape `'x'` (even unanchored), so nativeScanUnits tracks both
    // String and UTF-8; `foo(?:[^x]*x)*y` has pair escapes `('f','x')` (tracked on UTF-8 here and
    // via WorkCounter on both String and UTF-8 in StartRegisterWorkTest).
    Pattern singleEscapeNested = Pattern.compile("x(?:[^x]*x)*y");
    String singleEscapeInput = "x" + "abx".repeat(130) + "c".repeat(65_536) + "xy";
    for (InputScanner scanner :
        List.of(
            new StringInputScanner(singleEscapeInput),
            new Utf8InputScanner(singleEscapeInput.getBytes(UTF_8)))) {
      StartRegisterSearch search =
          singleEscapeNested.startRegisterSearch(new Pattern.ThreadCache());
      assertThat(search).isNotNull();
      long res = search.find(scanner, 0, AdaptiveBackoff.NEUTRAL);
      assertThat(res).isEqualTo(singleEscapeInput.length());
      assertThat(search.demotedAccelCountForTesting()).isZero();
      assertThat(search.nativeScanUnits())
          .as("single-search recovery (single escape) on %s", scanner.getClass().getSimpleName())
          .isGreaterThan(50_000);
    }

    Pattern nested = Pattern.compile("foo(?:[^x]*x)*y");
    String singleSearchInput = "foo" + "abx".repeat(130) + "c".repeat(65_536) + "xy";
    StartRegisterSearch nestedSearch = nested.startRegisterSearch(new Pattern.ThreadCache());
    assertThat(nestedSearch).isNotNull();
    assertThat(
            nestedSearch.find(
                new Utf8InputScanner(singleSearchInput.getBytes(UTF_8)),
                0,
                AdaptiveBackoff.NEUTRAL))
        .isEqualTo(singleSearchInput.length());
    assertThat(nestedSearch.demotedAccelCountForTesting()).isZero();
    assertThat(nestedSearch.nativeScanUnits())
        .as("single-search recovery on Utf8InputScanner")
        .isGreaterThan(50_000);

    // Cross-search recovery: sustained short searches demote the state, then a fresh long search
    // re-arms after the finite backoff window and accelerates the rest of the span.
    String shortInput = "xabxy";
    String longInput = "x" + "c".repeat(65_536) + "xy";
    for (boolean utf8 : new boolean[] {false, true}) {
      StartRegisterSearch search =
          singleEscapeNested.startRegisterSearch(new Pattern.ThreadCache());
      assertThat(search).isNotNull();
      InputScanner shortScanner =
          utf8
              ? new Utf8InputScanner(shortInput.getBytes(UTF_8))
              : new StringInputScanner(shortInput);
      for (int i = 0; i < 128; i++) {
        assertThat(search.find(shortScanner, 0, AdaptiveBackoff.NEUTRAL))
            .isEqualTo(shortInput.length());
      }
      assertThat(search.demotedAccelCountForTesting())
          .as("short warm-up must demote acceleration (utf8=%s)", utf8)
          .isPositive();
      InputScanner longScanner =
          utf8
              ? new Utf8InputScanner(longInput.getBytes(UTF_8))
              : new StringInputScanner(longInput);
      assertThat(search.find(longScanner, 0, AdaptiveBackoff.NEUTRAL))
          .isEqualTo(longInput.length());
      assertThat(search.demotedAccelCountForTesting())
          .as("long search must re-arm demoted acceleration (utf8=%s)", utf8)
          .isZero();
      assertThat(search.nativeScanUnits())
          .as("cross-search recovery (utf8=%s)", utf8)
          .isGreaterThan(50_000);
    }

    // Cross-search recovery when every subsequent find() is shorter than ACCEL_INITIAL_BACKOFF:
    // carried backoff distance across finds must still re-arm acceleration instead of leaving the
    // cached StartRegisterSearch permanently demoted.
    Pattern quoted = Pattern.compile("\"[^\"]*\"");
    String shortQuoted = "\"ab\"";
    String mediumQuoted = "\"" + "a".repeat(198) + "\"";
    for (boolean utf8 : new boolean[] {false, true}) {
      StartRegisterSearch search = quoted.startRegisterSearch(new Pattern.ThreadCache());
      if (search == null) {
        search = StartRegisterSearch.create(quoted.flatDfaProg(), null, null);
      }
      assertThat(search).isNotNull();
      InputScanner shortScanner =
          utf8
              ? new Utf8InputScanner(shortQuoted.getBytes(UTF_8))
              : new StringInputScanner(shortQuoted);
      for (int i = 0; i < 128; i++) {
        assertThat(search.find(shortScanner, 0, AdaptiveBackoff.NEUTRAL))
            .isEqualTo(shortQuoted.length());
      }
      assertThat(search.demotedAccelCountForTesting())
          .as("quoted short warm-up must demote acceleration (utf8=%s)", utf8)
          .isPositive();

      InputScanner mediumScanner =
          utf8
              ? new Utf8InputScanner(mediumQuoted.getBytes(UTF_8))
              : new StringInputScanner(mediumQuoted);
      long totalNativeUnits = 0;
      for (int i = 0; i < 500; i++) {
        assertThat(search.find(mediumScanner, 0, AdaptiveBackoff.NEUTRAL))
            .isEqualTo(mediumQuoted.length());
        totalNativeUnits += search.nativeScanUnits();
      }
      assertThat(search.demotedAccelCountForTesting())
          .as("sub-window finds must eventually re-arm acceleration (utf8=%s)", utf8)
          .isZero();
      assertThat(totalNativeUnits)
          .as("sub-window finds must accelerate after re-arming (utf8=%s)", utf8)
          .isGreaterThan(75_000L);
    }

    // Per-state isolation: demoting the first accelerated state must not demote a second distinct
    // accelerated state reached immediately afterwards.
    Pattern twoStates = Pattern.compile("foo(?:[^x]*x)*bar[^y]*y");
    String twoStateInput = "foo" + "abx".repeat(130) + "bar" + "z".repeat(2_048) + "y";
    StartRegisterSearch twoStateSearch = twoStates.startRegisterSearch(new Pattern.ThreadCache());
    assertThat(twoStateSearch).isNotNull();
    assertThat(
            twoStateSearch.find(
                new Utf8InputScanner(twoStateInput.getBytes(UTF_8)), 0, AdaptiveBackoff.NEUTRAL))
        .isEqualTo(twoStateInput.length());
    // Without per-state tracking, the second state would inherit the demotion and wait 256+
    // units before accelerating, leaving < 1,800 native scan units instead of ~2,030.
    assertThat(twoStateSearch.nativeScanUnits())
        .as("per-state isolation on Utf8InputScanner")
        .isGreaterThan(1_950);
  }

  @Test
  void dfaRecoversStateAccelerationWithinSingleSearchAndAfterCooldown() {
    // Single-search recovery in anchored Dfa: short skips back off by position, then resume on the
    // long span.
    Pattern nested = Pattern.compile("foo(?:[^x]*x)*y");
    String singleSearchInput = "foo" + "abx".repeat(5) + "c".repeat(65_536) + "xy";
    for (InputScanner scanner :
        List.of(
            new StringInputScanner(singleSearchInput),
            new Utf8InputScanner(singleSearchInput.getBytes(UTF_8)))) {
      Dfa dfa = nested.forwardFirstMatchDfa();
      Dfa.SearchResult res = dfa.doSearch(scanner, 0, true, false);
      assertThat(res).isNotNull();
      assertThat(res.matched()).isTrue();
      assertThat(res.pos()).isEqualTo(singleSearchInput.length());
      assertThat(dfa.nativeScanUnits())
          .as("Dfa single-search recovery on %s", scanner.getClass().getSimpleName())
          .isGreaterThan(50_000);
    }

    // Cross-search recovery after cooldown: pad warm-up inputs past the 16-unit minimum skip
    // threshold so tryStateAcceleration actually runs and enters cooldown, then verify a fresh long
    // search resumes state acceleration after the finite cooldown offset.
    Pattern anchored = Pattern.compile("foo[^x]*xy");
    String shortInput = "fooabxy" + " ".repeat(32);
    int expectedShortEnd = "fooabxy".length();
    String longInput = "foo" + "c".repeat(65_536) + "xy";
    for (boolean utf8 : new boolean[] {false, true}) {
      Dfa dfa = anchored.forwardFirstMatchDfa();
      InputScanner shortScanner =
          utf8
              ? new Utf8InputScanner(shortInput.getBytes(UTF_8))
              : new StringInputScanner(shortInput);
      for (int i = 0; i < 16; i++) {
        Dfa.SearchResult shortRes = dfa.doSearch(shortScanner, 0, true, false);
        assertThat(shortRes).isNotNull();
        assertThat(shortRes.matched()).isTrue();
        assertThat(shortRes.pos()).isEqualTo(expectedShortEnd);
      }
      assertThat(dfa.stateAccelCooldownForTesting())
          .as("short warm-up must enter DFA state-acceleration cooldown (utf8=%s)", utf8)
          .isPositive();
      InputScanner longScanner =
          utf8
              ? new Utf8InputScanner(longInput.getBytes(UTF_8))
              : new StringInputScanner(longInput);
      Dfa.SearchResult longRes = dfa.doSearch(longScanner, 0, true, false);
      assertThat(longRes).isNotNull();
      assertThat(longRes.matched()).isTrue();
      assertThat(longRes.pos()).isEqualTo(longInput.length());
      assertThat(dfa.stateAccelCooldownForTesting())
          .as("profitable long skip must clear DFA state-acceleration cooldown (utf8=%s)", utf8)
          .isZero();
      assertThat(dfa.nativeScanUnits())
          .as("Dfa cooldown recovery (utf8=%s)", utf8)
          .isGreaterThan(50_000);
    }
  }

  @Test
  void escapeScannersAgreeAcrossLengthsOffsetsAndNonAscii() {
    List<String> samples =
        List.of(
            "",
            "a",
            "\n",
            "\r",
            "\u0085",
            "\u2028",
            "é",
            "x".repeat(15) + "\n",
            "x".repeat(16) + "\r",
            "x".repeat(17) + "é",
            "x".repeat(63) + "=",
            "x".repeat(64) + "\u2029",
            "x".repeat(65) + "\n",
            "x".repeat(200) + "é" + "y".repeat(200) + "\n",
            "x".repeat(500) + "\n" + "y".repeat(100) + "é",
            "x".repeat(5000),
            "x".repeat(5000) + "\u00e9",
            "x".repeat(5000) + "=",
            "a\u00e9".repeat(200));

    for (String s : samples) {
      String padded = "<<<" + s + ">>>";
      StringInputScanner str = new StringInputScanner(s);
      StringRegionInputScanner reg = new StringRegionInputScanner(padded, 3, 3 + s.length());
      byte[] utf8Bytes = s.getBytes(UTF_8);
      byte[] paddedBytes = ("<<<" + s + ">>>").getBytes(UTF_8);
      Utf8InputScanner utf8 = new Utf8InputScanner(utf8Bytes);
      Utf8InputScanner utf8Offset = new Utf8InputScanner(paddedBytes, 3, utf8Bytes.length);

      for (int from : List.of(0, 1, 7, 15, 16, 17, 63, 64, Math.max(0, s.length() - 3))) {
        for (int limit :
            List.of(s.length(), Math.max(0, s.length() - 1), Math.min(s.length(), 80))) {
          assertThat(str.indexOfNonAscii(from, limit))
              .isEqualTo(scalarIndexOfNonAscii(s, from, limit))
              .isEqualTo(reg.indexOfNonAscii(from, limit));
          assertThat(str.indexOfAscii('\n', from, limit))
              .isEqualTo(scalarIndexOf(s, '\n', -1, -1, false, from, limit))
              .isEqualTo(reg.indexOfAscii('\n', from, limit));
          assertThat(str.indexOfAsciiOrNonAscii('\n', from, limit))
              .isEqualTo(scalarIndexOf(s, '\n', -1, -1, true, from, limit))
              .isEqualTo(reg.indexOfAsciiOrNonAscii('\n', from, limit));
          assertThat(str.indexOfAsciiPair('\n', '\r', from, limit))
              .isEqualTo(scalarIndexOf(s, '\n', '\r', -1, false, from, limit))
              .isEqualTo(reg.indexOfAsciiPair('\n', '\r', from, limit));
          assertThat(str.indexOfAsciiPairOrNonAscii('\n', '\r', from, limit))
              .isEqualTo(scalarIndexOf(s, '\n', '\r', -1, true, from, limit))
              .isEqualTo(reg.indexOfAsciiPairOrNonAscii('\n', '\r', from, limit));
          assertThat(str.indexOfAsciiTriple('\n', '\r', '=', from, limit))
              .isEqualTo(scalarIndexOf(s, '\n', '\r', '=', false, from, limit))
              .isEqualTo(reg.indexOfAsciiTriple('\n', '\r', '=', from, limit));
          assertThat(str.indexOfAsciiTripleOrNonAscii('\n', '\r', '=', from, limit))
              .isEqualTo(scalarIndexOf(s, '\n', '\r', '=', true, from, limit))
              .isEqualTo(reg.indexOfAsciiTripleOrNonAscii('\n', '\r', '=', from, limit));
        }
      }

      for (int from : List.of(0, 1, 7, 15, 16, 63, 64, Math.max(0, utf8Bytes.length - 3))) {
        for (int limit :
            List.of(
                utf8Bytes.length,
                Math.max(0, utf8Bytes.length - 1),
                Math.min(utf8Bytes.length, 80))) {
          int expNonAscii = scalarUtf8(utf8Bytes, -1, -1, -1, true, from, limit);
          assertThat(utf8.indexOfNonAscii(from, limit))
              .isEqualTo(expNonAscii)
              .isEqualTo(utf8Offset.indexOfNonAscii(from, limit));

          int expSingle = scalarUtf8(utf8Bytes, '\n', -1, -1, true, from, limit);
          assertThat(utf8.indexOfAsciiOrNonAscii('\n', from, limit))
              .isEqualTo(expSingle)
              .isEqualTo(utf8Offset.indexOfAsciiOrNonAscii('\n', from, limit));

          int expPair = scalarUtf8(utf8Bytes, '\n', '\r', -1, true, from, limit);
          assertThat(utf8.indexOfAsciiPairOrNonAscii('\n', '\r', from, limit))
              .isEqualTo(expPair)
              .isEqualTo(utf8Offset.indexOfAsciiPairOrNonAscii('\n', '\r', from, limit));

          int expTriple = scalarUtf8(utf8Bytes, '\n', '\r', '=', true, from, limit);
          assertThat(utf8.indexOfAsciiTripleOrNonAscii('\n', '\r', '=', from, limit))
              .isEqualTo(expTriple)
              .isEqualTo(utf8Offset.indexOfAsciiTripleOrNonAscii('\n', '\r', '=', from, limit));
        }
      }
    }
  }

  @Test
  void vectorEscapeScannersAgreeWithScalar() {
    assumeTrue(
        ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent(),
        "jdk.incubator.vector module not enabled");
    List<String> samples =
        List.of(
            "",
            "\n",
            "é",
            "x".repeat(7) + "\n",
            "x".repeat(8) + "é",
            "x".repeat(31) + "\r",
            "x".repeat(32) + "=",
            "x".repeat(64) + "\u2028",
            "x".repeat(200) + "é" + "y".repeat(200) + "\n",
            "x".repeat(500),
            "a\u00e9".repeat(64));
    for (String s : samples) {
      byte[] utf8Bytes = s.getBytes(UTF_8);
      byte[] paddedBytes = ("<<<" + s + ">>>").getBytes(UTF_8);
      for (int from : List.of(0, 1, 7, 8, 16, 32, 64, Math.max(0, utf8Bytes.length - 3))) {
        for (int limit :
            List.of(
                utf8Bytes.length,
                Math.max(0, utf8Bytes.length - 1),
                Math.min(utf8Bytes.length, 80))) {
          assertThat(ByteVectorScan.indexOfNonAscii(paddedBytes, 3, limit, from))
              .isEqualTo(scalarUtf8(utf8Bytes, -1, -1, -1, true, from, limit));
          assertThat(ByteVectorScan.indexOfByteOrNonAscii(paddedBytes, 3, limit, (byte) '\n', from))
              .isEqualTo(scalarUtf8(utf8Bytes, '\n', -1, -1, true, from, limit));
          assertThat(
                  ByteVectorScan.indexOfBytePairOrNonAscii(
                      paddedBytes, 3, limit, (byte) '\n', (byte) '\r', from))
              .isEqualTo(scalarUtf8(utf8Bytes, '\n', '\r', -1, true, from, limit));
          assertThat(
                  ByteVectorScan.indexOfByteTripleOrNonAscii(
                      paddedBytes, 3, limit, (byte) '\n', (byte) '\r', (byte) '=', from))
              .isEqualTo(scalarUtf8(utf8Bytes, '\n', '\r', '=', true, from, limit));
        }
      }
    }
  }

  private static Dfa.State findMatchStateWithAccelerator(Dfa dfa) {
    try {
      var statesField = Dfa.class.getDeclaredField("statesById");
      statesField.setAccessible(true);
      var nextIdField = Dfa.class.getDeclaredField("nextStateId");
      nextIdField.setAccessible(true);
      Dfa.State[] states = (Dfa.State[]) statesField.get(dfa);
      int nextId = (int) nextIdField.get(dfa);
      for (int i = 1; i < nextId; i++) {
        if (states[i] != null && states[i].isMatch() && states[i].accelerator != null) {
          return states[i];
        }
      }
      return null;
    } catch (ReflectiveOperationException e) {
      throw new LinkageError(e.getMessage(), e);
    }
  }

  private static int scalarIndexOfNonAscii(String s, int from, int limit) {
    int end = Math.min(limit, s.length());
    for (int i = Math.max(0, from); i < end; i++) {
      if (s.charAt(i) >= 0x80) {
        return i;
      }
    }
    return -1;
  }

  private static int scalarIndexOf(
      String s, int c1, int c2, int c3, boolean nonAscii, int from, int limit) {
    int end = Math.min(limit, s.length());
    for (int i = Math.max(0, from); i < end; i++) {
      char ch = s.charAt(i);
      if (ch == c1 || ch == c2 || ch == c3 || (nonAscii && ch >= 0x80)) {
        return i;
      }
    }
    return -1;
  }

  private static int scalarUtf8(
      byte[] bytes, int c1, int c2, int c3, boolean nonAscii, int from, int limit) {
    int end = Math.min(limit, bytes.length);
    for (int i = Math.max(0, from); i < end; i++) {
      int b = bytes[i] & 0xFF;
      if (b == c1 || b == c2 || b == c3 || (nonAscii && b >= 0x80)) {
        return i;
      }
    }
    return -1;
  }
}
