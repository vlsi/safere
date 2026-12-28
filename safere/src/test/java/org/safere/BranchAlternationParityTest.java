// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.MatchResult;
import org.junit.jupiter.api.Test;

/**
 * Public-API parity tests for top-level capturing alternations (including outer {@code \z} crossed
 * with deferred assertions such as {@code \b}, {@code \B}, and {@code (?m:$)}), eligible for
 * generated {@code safere-crosscheck} JDK comparison.
 */
class BranchAlternationParityTest {

  @Test
  void outerEndTextWithDeferredAssertionsSelectsLeftmostFirstBranch() {
    Pattern p = Pattern.compile("(?:(if\\b)|([a-z]+))\\z");

    Matcher m1 = p.matcher("if");
    assertThat(m1.find()).isTrue();
    assertThat(m1.group(1)).isEqualTo("if");
    assertThat(m1.group(2)).isNull();

    Matcher m2 = p.matcher("x if");
    assertThat(m2.find()).isTrue();
    assertThat(m2.group(1)).isEqualTo("if");
    assertThat(m2.group(2)).isNull();

    Matcher m3 = p.matcher("ifdef");
    assertThat(m3.find()).isTrue();
    assertThat(m3.group(1)).isNull();
    assertThat(m3.group(2)).isEqualTo("ifdef");

    Matcher m4 = p.matcher("x if");
    assertThat(m4.find(2)).isTrue();
    MatchResult snap = m4.toMatchResult();
    assertThat(snap.group(1)).isEqualTo("if");
    assertThat(snap.group(2)).isNull();

    assertThat(p.matcher("x if").replaceAll("[$1|$2]")).isEqualTo("x [if|]");
    assertThat(p.matcher("x if").replaceFirst("[$1|$2]")).isEqualTo("x [if|]");
  }

  @Test
  void anchoredOuterEndTextAndMultilineDollarAndEmptyBoundaryPriority() {
    Pattern anchored = Pattern.compile("^(?:(if\\b)|([a-z]+))\\z");
    Matcher ma = anchored.matcher("if");
    assertThat(ma.lookingAt()).isTrue();
    assertThat(ma.group(1)).isEqualTo("if");
    assertThat(ma.group(2)).isNull();

    Pattern reversed = Pattern.compile("(?:([a-z]+)|(if\\b))\\z");
    Matcher mr = reversed.matcher("if");
    assertThat(mr.find()).isTrue();
    assertThat(mr.group(1)).isEqualTo("if");
    assertThat(mr.group(2)).isNull();

    Pattern multilineDollar = Pattern.compile("(?:(a(?m:$))|(a))\\z");
    Matcher md = multilineDollar.matcher("a");
    assertThat(md.find()).isTrue();
    assertThat(md.group(1)).isEqualTo("a");
    assertThat(md.group(2)).isNull();

    Pattern emptyBoundary = Pattern.compile("(\\b|())\\z");
    Matcher me = emptyBoundary.matcher("a");
    assertThat(me.find()).isTrue();
    assertThat(me.start()).isEqualTo(1);
    assertThat(me.end()).isEqualTo(1);
    assertThat(me.group(1)).isEmpty();
    assertThat(me.group(2)).isNull();

    Pattern nonWordBoundary = Pattern.compile("(?:(a\\B)|(a))\\z");
    Matcher mn = nonWordBoundary.matcher("a");
    assertThat(mn.find()).isTrue();
    assertThat(mn.group(1)).isNull();
    assertThat(mn.group(2)).isEqualTo("a");
  }

  @Test
  void overlappingLexerAlternationPreservesLeftmostFirstAcrossFindLookingAtMatchesAndRegions() {
    Pattern lexer =
        Pattern.compile(
            "(//[^\\n]*)|(\"([^\"]*)\")|(if\\b)|(else\\b)|([a-z_][a-z0-9_]*)|(===)|(==)|(=)");
    String input = "if ifdef == === = \"hi\" //end";

    Matcher m = lexer.matcher(input);
    List<String> tokens = new ArrayList<>();
    while (m.find()) {
      for (int g = 1; g <= m.groupCount(); g++) {
        if (m.start(g) >= 0) {
          tokens.add(g + ":" + m.group(g));
          break;
        }
      }
    }
    assertThat(tokens)
        .containsExactly("4:if", "6:ifdef", "8:==", "7:===", "9:=", "2:\"hi\"", "1://end");

    Matcher regionMatcher = lexer.matcher("xx ifdef yy").region(3, 8);
    assertThat(regionMatcher.matches()).isTrue();
    assertThat(regionMatcher.group(4)).isNull();
    assertThat(regionMatcher.group(6)).isEqualTo("ifdef");
  }
}
