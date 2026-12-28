// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.PatternSyntaxException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Unit and JDK differential tests for {@link BranchCaptures}: branch-tagged DFA and {@link
 * StartRegisterSearch} capture derivation across overlapping alternatives, differing match lengths,
 * nested/fixed-offset inner groups, nullable branches, anchors, regions, UTF-8, and diagnostics.
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
@DisabledForCrosscheck("inspects SafeRE branch-tagging internals, engine options, and diagnostics")
class BranchCapturesTest {

  private static final EnginePathOptions WITHOUT_START_REGISTER =
      EnginePathOptions.builder().startRegister(false).build();
  private static final EnginePathOptions WITHOUT_DFA =
      EnginePathOptions.builder().dfa(false).build();

  @AfterEach
  void resetDiagnostics() {
    Pattern.setDiagnostics(SafeReMatchDiagnostics.NONE);
  }

  @Test
  void untaggedWhenNoPerBranchCapturesOrNonDerivable() {
    assertThat(Pattern.compile("foo|bar|baz").branchCaptures()).isNull();
    assertThat(Pattern.compile("foo|bar|baz").prog().hasBranchMatchIds()).isFalse();

    assertThat(Pattern.compile("(foo|bar|baz)").branchCaptures()).isNull();
    assertThat(Pattern.compile("(foo|bar|baz)").prog().hasBranchMatchIds()).isFalse();

    assertThat(Pattern.compile("([a-z]+)=([0-9]+)|([a-z]+):([a-z]+)").branchCaptures()).isNull();
    assertThat(Pattern.compile("([a-z]+)=([0-9]+)|([a-z]+):([a-z]+)").prog().hasBranchMatchIds())
        .isFalse();

    // Disabling DFA also disables BranchCaptures.
    Pattern noDfa = Pattern.compile("(if\\b)|([a-z]+)", 0, WITHOUT_DFA);
    assertThat(noDfa.branchCaptures()).isNull();
  }

  @Test
  void taggedEligibilityAndBranchCountForLexerPatterns() {
    Pattern lexer = Pattern.compile("(if\\b)|(else\\b)|([a-z]+)|(?:[ \\t]+)");
    BranchCaptures bc = lexer.branchCaptures();
    assertThat(bc).isNotNull();
    assertThat(lexer.prog().hasBranchMatchIds()).isTrue();
    assertThat(bc.branchCount()).isEqualTo(4);
    assertThat(bc.derivableAll(false)).isTrue();
    assertThat(bc.derivableAll(true)).isTrue();

    // Nested capture-free alternation inside a capturing branch stays one branch.
    Pattern groupedKeywords = Pattern.compile("(if|else|while)|([a-z]+)");
    assertThat(groupedKeywords.branchCaptures()).isNotNull();
    assertThat(groupedKeywords.branchCaptures().branchCount()).isEqualTo(2);

    // Mixed derivable + non-derivable branch tags the alternation with partial derivation.
    Pattern mixed = Pattern.compile("((param)\\s+([a-z]+))|(if\\b)|([a-z]+)");
    assertThat(mixed.branchCaptures()).isNotNull();
    assertThat(mixed.branchCaptures().branchCount()).isEqualTo(3);
    assertThat(mixed.branchCaptures().derivableAll(false)).isFalse();
    assertThat(mixed.branchCaptures().derivableAll(true)).isFalse();

    // Fixed-offset inner captures inside branches are derivable in both representations.
    Pattern innerFixed = Pattern.compile("(\"([^\"]*)\")|(0x([0-9a-f]+))|([a-z]+)");
    assertThat(innerFixed.branchCaptures()).isNotNull();
    assertThat(innerFixed.branchCaptures().derivableAll(false)).isTrue();
    assertThat(innerFixed.branchCaptures().derivableAll(true)).isTrue();
  }

  @Test
  void exceedsMaxBranchesFailsClosedAndMatchesJdk() {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < BranchCaptures.MAX_BRANCHES + 10; i++) {
      if (i > 0) {
        sb.append('|');
      }
      sb.append("(tok").append(i).append("\\b)");
    }
    String regex = sb.toString();
    Pattern p = Pattern.compile(regex);
    assertThat(p.branchCaptures()).isNull();
    assertMatchesJdkAcrossModes(regex, "tok0 tok255 tok520");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // Overlapping keywords vs identifiers (both orders)
        "(if\\b)|(else\\b)|(for\\b)|(for_each\\b)|([a-z_][a-z0-9_]*)|([ \\t]+)",
        "([a-z_][a-z0-9_]*)|(if\\b)|(else\\b)",
        // Differing match lengths & overlapping prefixes (both orders)
        "(a)|(ab)",
        "(ab)|(a)",
        "(=)|(==)|(===)",
        "(===)|(==)|(=)",
        // Deferred word boundary vs consuming branch (both orders)
        "(a\\b)|(a\\s)",
        "(a\\s)|(a\\b)",
        "(foo\\b)|([a-z]+)",
        "([a-z]+)|(foo\\b)",
        "(foo\\b)|([a-z]+)\\z",
        "([a-z]+)|(foo\\b)\\z",
        // Outer \z crossed with \b, \B, and (?m:$) in both branch orders
        "(?:(if\\b)|([a-z]+))\\z",
        "(?:([a-z]+)|(if\\b))\\z",
        "^(?:(if\\b)|([a-z]+))\\z",
        "^(?:([a-z]+)|(if\\b))\\z",
        "(?:(a(?m:$))|(a))\\z",
        "(?:(a)|(a(?m:$)))\\z",
        "(?:(a\\B)|(a))\\z",
        "(?:(a)|(a\\B))\\z",
        "(\\b|())\\z",
        "(()|\\b)\\z",
        "((?:a\\b)|(?:a))\\z",
        // Unanchored earlier-vs-later starts
        "(xab)|(a)",
        "(xay)|(a)",
        "(xa)|(a)",
        // Nullable branches
        "(a?)|(b)",
        "(b)|(a?)",
        "()|(a)",
        "(a)|()",
        "|(a)",
        // Outer captures wrapping alternation and nested sub-alternations
        "((a)|(b))",
        "((a)|(b))|(c)",
        "((if\\b)|(else\\b))|([a-z]+)",
        "((?:a)|(b))|(c)",
        // Non-capturing branches mixed with capturing branches
        "(?:[ \\t]+)|(if\\b)|([a-z]+)|(?:;)",
        // Anchored top-level alternations
        "^(?:(foo)|(bar))$",
        "(?m)^(?:(foo)|(bar))$",
        "(?m)(^#[^\\n]*)|(//[^\\n]*)|([a-z]+)",
        "(?d)(^a)|(b$)",
        "(?:(foo)|(bar))\\b",
        // Fixed-offset inner captures inside branches (including Unicode)
        "(\"([^\"]*)\")|(0x([0-9a-fA-F]+))|(//([^\\n]*))|([a-z]+)",
        "(a)(b)|(c)",
        "(é([a-z]+))|(😀([a-z]+))|([a-z]+)",
        // Mixed derivable + non-derivable fallback branches
        "((param)\\s+([a-z]+))|(if\\b)|([a-z]+)|([0-9]+)"
      })
  void differentialParityAgainstJdkAndFallbackEngines(String regex) {
    List<String> inputs =
        List.of(
            "",
            "a",
            "ab",
            "ax",
            "a ",
            "b",
            "c",
            "=",
            "==",
            "===",
            "====",
            "foo",
            "foo ",
            "foobar",
            "if",
            "if ",
            "ifdef",
            "if else for for_each foo_1",
            "xa",
            "xab",
            "xay",
            "xaa",
            "#dir\nfoo\n//cmt\nbar",
            "\"hello\" 0x1aF //note\n\"é😀\" éabc 😀xyz",
            "param width if foo 42",
            "a\nb\r\n");
    for (String input : inputs) {
      assertMatchesJdkAcrossModes(regex, input);
    }
  }

  @Test
  void caseInsensitiveUnicodeWidthDifferenceMatchesJdk() {
    // 'k' folds with U+212A (KELVIN SIGN, 1 UTF-16 unit, 3 UTF-8 bytes), so fixed-offset UTF-8
    // derivation must reject the branch while UTF-16 may derive, and both must match JDK.
    String regex = "(?iu)(k([a-z]+))|(x([0-9]+))";
    for (String input : List.of("kabc", "Kabc", "\u212Aabc", "x123", " \u212Adef x9 ")) {
      assertMatchesJdkAcrossModes(regex, input);
    }
  }

  @Test
  void regionsUsePatternAndReplacementMatchJdk() {
    String regex = "(if\\b)|(else\\b)|([a-z]+)|([0-9]+)";
    Pattern p = Pattern.compile(regex);
    java.util.regex.Pattern jp = java.util.regex.Pattern.compile(regex);

    String input = "xx if else foo 123 yy";
    // Opaque regions, transparent bounds, non-anchoring bounds.
    int[][] regions = {{0, input.length()}, {3, 18}, {3, 5}, {6, 10}, {11, 14}};
    for (int[] r : regions) {
      for (boolean transparent : new boolean[] {false, true}) {
        for (boolean anchoring : new boolean[] {true, false}) {
          Matcher m =
              p.matcher(input)
                  .region(r[0], r[1])
                  .useTransparentBounds(transparent)
                  .useAnchoringBounds(anchoring);
          java.util.regex.Matcher jm =
              jp.matcher(input)
                  .region(r[0], r[1])
                  .useTransparentBounds(transparent)
                  .useAnchoringBounds(anchoring);
          assertThat(collectFinds(m))
              .as(
                  "region=%s transparent=%s anchoring=%s",
                  Arrays.toString(r), transparent, anchoring)
              .containsExactlyElementsOf(collectFinds(jm));
        }
      }
    }

    // replaceAll and replaceFirst referencing branch capture groups.
    assertThat(p.matcher(input).replaceAll("[$1|$2|$3|$4]"))
        .isEqualTo(jp.matcher(input).replaceAll("[$1|$2|$3|$4]"));
    assertThat(p.matcher(input).replaceFirst("[$1|$2|$3|$4]"))
        .isEqualTo(jp.matcher(input).replaceFirst("[$1|$2|$3|$4]"));

    // usePattern clears deferred match ID and preserves group 0 per SafeRE policy.
    Matcher m = p.matcher("if 42");
    assertThat(m.find()).isTrue();
    Pattern other = Pattern.compile("(a)|(b)");
    m.usePattern(other);
    assertThat(m.start()).isEqualTo(0);
    assertThat(m.end()).isEqualTo(2);
    assertThat(m.start(1)).isEqualTo(-1);
    assertThat(m.start(2)).isEqualTo(-1);
  }

  @Test
  void diagnosticsConfirmDfaDerivationWithoutExactReplayAndSuppressCaptureDemand() {
    List<OperationDiagnostics> events = new ArrayList<>();
    Pattern.setDiagnostics(
        new SafeReMatchDiagnostics() {
          @Override
          public void onOperationCompleted(OperationDiagnostics event) {
            events.add(event);
          }
        });

    Pattern lexer = Pattern.compile("(if\\b)|(else\\b)|([a-z_][a-z0-9_]*)|(==)|(=)|([0-9]+)");
    assertThat(lexer.branchCaptures()).isNotNull();
    assertThat(lexer.branchCaptures().derivableAll(false)).isTrue();

    // replaceAll with inner group references should resolve via DFA without BitState/OnePass.
    assertThat(lexer.matcher("if x == 1").replaceAll("<$1$3$4$6>")).isEqualTo("<if> <x> <==> <1>");
    assertThat(events)
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.DFA);
        });

    // Opaque region lookingAt/matches resolves captures inside the operation via DFA.
    events.clear();
    Matcher rm = lexer.matcher("  ifdef  ").region(2, 7);
    assertThat(rm.matches()).isTrue();
    assertThat(rm.group(1)).isNull();
    assertThat(rm.group(3)).isEqualTo("ifdef");
    assertThat(events)
        .singleElement()
        .satisfies(event -> {
          assertThat(event.boundaryStrategy()).isEqualTo(MatchStrategy.DFA);
          assertThat(event.captureStrategy()).isEqualTo(MatchStrategy.DFA);
        });

    // All-derivable BranchCaptures suppresses innerCapturesObserved so anchored searches keep DFA.
    Matcher m = lexer.matcher("if else foo == 42");
    while (m.find()) {
      for (int g = 1; g <= m.groupCount(); g++) {
        m.start(g);
      }
    }
    assertThat(lexer.innerCapturesObserved()).isFalse();
  }

  @Test
  void outerEndTextWithDeferredAssertionsMatchesJdkAcrossAllOperations() {
    List<String> patterns =
        List.of(
            "(?:(if\\b)|([a-z]+))\\z",
            "(?:([a-z]+)|(if\\b))\\z",
            "^(?:(if\\b)|([a-z]+))\\z",
            "(?:(a(?m:$))|(a))\\z",
            "(?:(a)|(a(?m:$)))\\z",
            "(?:(a\\B)|(a))\\z",
            "(\\b|())\\z");
    List<String> inputs = List.of("", "a", "aa", "a\n", "if", "x if", "ifdef", "foo if", "ab");
    for (String regex : patterns) {
      Pattern p = Pattern.compile(regex);
      Pattern noSrs = Pattern.compile(regex, 0, WITHOUT_START_REGISTER);
      java.util.regex.Pattern jp = java.util.regex.Pattern.compile(regex);
      int gCount = jp.matcher("").groupCount();
      StringBuilder tmpl = new StringBuilder("[");
      for (int g = 1; g <= gCount; g++) {
        if (g > 1) {
          tmpl.append('|');
        }
        tmpl.append('$').append(g);
      }
      tmpl.append(']');
      String template = tmpl.toString();

      for (String input : inputs) {
        assertMatchesJdkAcrossModes(regex, input);

        // find(int) from every start position.
        for (int start = 0; start <= input.length(); start++) {
          Matcher m = p.matcher(input);
          Matcher mNoSrs = noSrs.matcher(input);
          java.util.regex.Matcher jm = jp.matcher(input);
          boolean expected = jm.find(start);
          assertThat(m.find(start))
              .as("/%s/ find(%d) on %s", regex, start, input)
              .isEqualTo(expected);
          assertThat(mNoSrs.find(start))
              .as("/%s/ noSrs find(%d) on %s", regex, start, input)
              .isEqualTo(expected);
          if (expected) {
            MatchResult snap = m.toMatchResult();
            for (int g = 0; g <= gCount; g++) {
              assertThat(m.start(g)).isEqualTo(jm.start(g));
              assertThat(m.end(g)).isEqualTo(jm.end(g));
              assertThat(snap.start(g)).isEqualTo(jm.start(g));
              assertThat(snap.end(g)).isEqualTo(jm.end(g));
              assertThat(mNoSrs.start(g)).isEqualTo(jm.start(g));
              assertThat(mNoSrs.end(g)).isEqualTo(jm.end(g));
            }
          }
        }

        // replaceAll and replaceFirst with group references.
        assertThat(p.matcher(input).replaceAll(template))
            .as("/%s/ replaceAll on %s", regex, input)
            .isEqualTo(jp.matcher(input).replaceAll(template));
        assertThat(p.matcher(input).replaceFirst(template))
            .as("/%s/ replaceFirst on %s", regex, input)
            .isEqualTo(jp.matcher(input).replaceFirst(template));

        // Opaque and transparent regions covering prefixes and suffixes.
        if (!input.isEmpty()) {
          int mid = input.length() / 2;
          for (int[] bounds : new int[][] {{0, input.length()}, {mid, input.length()}, {0, mid}}) {
            for (boolean transparent : new boolean[] {false, true}) {
              for (boolean anchoring : new boolean[] {true, false}) {
                Matcher rm =
                    p.matcher(input)
                        .region(bounds[0], bounds[1])
                        .useTransparentBounds(transparent)
                        .useAnchoringBounds(anchoring);
                java.util.regex.Matcher jrm =
                    jp.matcher(input)
                        .region(bounds[0], bounds[1])
                        .useTransparentBounds(transparent)
                        .useAnchoringBounds(anchoring);
                assertThat(collectFinds(rm))
                    .as(
                        "/%s/ region=%s transparent=%s anchoring=%s on %s",
                        regex, Arrays.toString(bounds), transparent, anchoring, input)
                    .containsExactlyElementsOf(collectFinds(jrm));
              }
            }
          }
        }
      }
    }
  }

  @Test
  void nestedAlternationsAroundLargeSharedRepeatRejectQuicklyWithoutRescanBlowup() {
    // Simplifier lowers {1000} into a DAG of shared references. With DAG identity memoization and
    // MAX_PLAN_VISITS, nested alternations around a large shared repeat bail out of branch planning
    // immediately and fail compilation with PatternSyntaxException rather than rescanning.
    String inner = "(?:" + "[ab]c?".repeat(20_000) + "){1000}";
    StringBuilder sb = new StringBuilder();
    int depth = 100;
    for (int i = 0; i < depth; i++) {
      sb.append("(a)b|(?:");
    }
    sb.append(inner);
    for (int i = 0; i < depth; i++) {
      sb.append(')');
    }
    String hostile = sb.toString();

    // A smaller nested alternation over a shared repeat stays within budget and matches JDK.
    // Run this and one untimed compile of inner first so Parser/Simplifier/Compiler/BranchCaptures
    // are warmed up before comparing relative compile times.
    String bounded = "(a)b|(?:(c)d|(?:[ab]c?){12})";
    Pattern p = Pattern.compile(bounded);
    assertThat(p.branchCaptures()).isNotNull();
    assertMatchesJdkAcrossModes(bounded, "ab cd acbacbacbacbacbacbacbacbacbacbacbacb");
    assertThatThrownBy(() -> Pattern.compile(inner)).isInstanceOf(PatternSyntaxException.class);

    long innerStart = System.nanoTime();
    assertThatThrownBy(() -> Pattern.compile(inner)).isInstanceOf(PatternSyntaxException.class);
    long innerNanos = Math.max(1L, System.nanoTime() - innerStart);

    long hostileStart = System.nanoTime();
    assertThatThrownBy(() -> Pattern.compile(hostile)).isInstanceOf(PatternSyntaxException.class);
    long hostileNanos = System.nanoTime() - hostileStart;

    // Without DAG identity memoization / visit bounds, wrapping inner in 100 nested alternations
    // rescans the shared repeat DAG at every nesting level (>200x slower than compiling inner
    // alone). With bounded DAG analysis, overhead stays close to 1-2x.
    long maxAllowedNanos = 20L * Math.max(innerNanos, 1_000_000L);
    assertThat(hostileNanos)
        .as(
            "hostile compile (%d ms) should scale within 20x of inner compile (%d ms)",
            hostileNanos / 1_000_000L, innerNanos / 1_000_000L)
        .isLessThanOrEqualTo(maxAllowedNanos);
  }

  private static void assertMatchesJdkAcrossModes(String regex, String input) {
    Pattern safere = Pattern.compile(regex);
    Pattern noSrs = Pattern.compile(regex, 0, WITHOUT_START_REGISTER);
    Pattern exact = Pattern.compile(regex, 0, WITHOUT_DFA);
    java.util.regex.Pattern jdk = java.util.regex.Pattern.compile(regex);

    // 1. find() sequence with full capture vectors + MatchResult snapshots
    List<int[]> jdkFinds = collectFinds(jdk.matcher(input));
    assertThat(collectFinds(safere.matcher(input)))
        .as("find() /%s/ on %s", regex, input)
        .containsExactlyElementsOf(jdkFinds);
    assertThat(collectFinds(noSrs.matcher(input)))
        .as("find(noSrs) /%s/ on %s", regex, input)
        .containsExactlyElementsOf(jdkFinds);
    assertThat(collectFinds(exact.matcher(input)))
        .as("find(noDfa) /%s/ on %s", regex, input)
        .containsExactlyElementsOf(jdkFinds);

    // 2. lookingAt()
    int[] jdkLookingAt = collectAnchored(jdk.matcher(input), false);
    assertThat(collectAnchored(safere.matcher(input), false))
        .as("lookingAt() /%s/ on %s", regex, input)
        .isEqualTo(jdkLookingAt);
    assertThat(collectAnchored(exact.matcher(input), false))
        .as("lookingAt(noDfa) /%s/ on %s", regex, input)
        .isEqualTo(jdkLookingAt);

    // 3. matches()
    int[] jdkMatches = collectAnchored(jdk.matcher(input), true);
    assertThat(collectAnchored(safere.matcher(input), true))
        .as("matches() /%s/ on %s", regex, input)
        .isEqualTo(jdkMatches);
    assertThat(collectAnchored(exact.matcher(input), true))
        .as("matches(noDfa) /%s/ on %s", regex, input)
        .isEqualTo(jdkMatches);

    // 4. UTF-8 parity against forced no-DFA UTF-8 engine
    Utf8Input utf8 = Utf8Input.trusted(input.getBytes(UTF_8));
    assertThat(collectUtf8Finds(safere.matcher(utf8)))
        .as("utf8 find() /%s/ on %s", regex, input)
        .containsExactlyElementsOf(collectUtf8Finds(exact.matcher(utf8)));
    assertThat(collectUtf8Finds(noSrs.matcher(utf8)))
        .as("utf8 find(noSrs) /%s/ on %s", regex, input)
        .containsExactlyElementsOf(collectUtf8Finds(exact.matcher(utf8)));
    assertThat(collectUtf8Anchored(safere.matcher(utf8), false))
        .as("utf8 lookingAt() /%s/ on %s", regex, input)
        .isEqualTo(collectUtf8Anchored(exact.matcher(utf8), false));
    assertThat(collectUtf8Anchored(safere.matcher(utf8), true))
        .as("utf8 matches() /%s/ on %s", regex, input)
        .isEqualTo(collectUtf8Anchored(exact.matcher(utf8), true));
  }

  private static List<int[]> collectFinds(java.util.regex.Matcher m) {
    List<int[]> out = new ArrayList<>();
    int n = m.groupCount();
    while (m.find()) {
      int[] caps = new int[2 * (n + 1)];
      for (int g = 0; g <= n; g++) {
        caps[2 * g] = m.start(g);
        caps[2 * g + 1] = m.end(g);
      }
      out.add(caps);
    }
    return out;
  }

  private static List<int[]> collectFinds(Matcher m) {
    List<int[]> out = new ArrayList<>();
    int n = m.groupCount();
    while (m.find()) {
      MatchResult snap = m.toMatchResult();
      int[] caps = new int[2 * (n + 1)];
      for (int g = 0; g <= n; g++) {
        caps[2 * g] = m.start(g);
        caps[2 * g + 1] = m.end(g);
        assertThat(snap.start(g)).isEqualTo(caps[2 * g]);
        assertThat(snap.end(g)).isEqualTo(caps[2 * g + 1]);
      }
      out.add(caps);
    }
    return out;
  }

  private static int[] collectAnchored(java.util.regex.Matcher m, boolean full) {
    boolean matched = full ? m.matches() : m.lookingAt();
    if (!matched) {
      return null;
    }
    int n = m.groupCount();
    int[] caps = new int[2 * (n + 1)];
    for (int g = 0; g <= n; g++) {
      caps[2 * g] = m.start(g);
      caps[2 * g + 1] = m.end(g);
    }
    return caps;
  }

  private static int[] collectAnchored(Matcher m, boolean full) {
    boolean matched = full ? m.matches() : m.lookingAt();
    if (!matched) {
      return null;
    }
    int n = m.groupCount();
    int[] caps = new int[2 * (n + 1)];
    for (int g = 0; g <= n; g++) {
      caps[2 * g] = m.start(g);
      caps[2 * g + 1] = m.end(g);
    }
    return caps;
  }

  private static List<int[]> collectUtf8Finds(Utf8Matcher m) {
    List<int[]> out = new ArrayList<>();
    int n = m.groupCount();
    while (m.find()) {
      int[] caps = new int[2 * (n + 1)];
      for (int g = 0; g <= n; g++) {
        caps[2 * g] = m.start(g);
        caps[2 * g + 1] = m.end(g);
      }
      out.add(caps);
    }
    return out;
  }

  private static int[] collectUtf8Anchored(Utf8Matcher m, boolean full) {
    boolean matched = full ? m.matches() : m.lookingAt();
    if (!matched) {
      return null;
    }
    int n = m.groupCount();
    int[] caps = new int[2 * (n + 1)];
    for (int g = 0; g <= n; g++) {
      caps[2 * g] = m.start(g);
      caps[2 * g + 1] = m.end(g);
    }
    return caps;
  }
}
