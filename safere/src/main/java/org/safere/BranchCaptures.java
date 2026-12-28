// This file is part of a Java port of RE2 (https://github.com/google/re2).
// Original RE2 code is Copyright (c) 2009 The RE2 Authors.
// Modifications and Java port Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

package org.safere;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Per-branch capture derivation for top-level alternations tagged with branch match IDs.
 *
 * <p>When a pattern's top-level structure is an alternation of branches {@code B_0 | B_1 | ... |
 * B_{k-1}} with branch-specific capture groups, compiling each branch to terminate at {@code
 * OP_MATCH(b)} lets the forward DFA and {@link StartRegisterSearch} identify the exact
 * leftmost-first winning branch {@code b} alongside the group-zero bounds {@code [start, end)}. Any
 * branch whose captures are either whole-match groups (spanning {@code [start, end)}) or fixed
 * offsets from {@code [start, end)} (via {@link FixedOffsetCaptures#analyzeBranchSlice}) can then
 * populate all capture registers in O(branch captures) without running {@code BitState} or {@code
 * Nfa}.
 *
 * <p>Branches whose inner captures cannot be derived statically store a null rule and fall back to
 * the exact capture engine on {@code [start, end)}. Instances are immutable and thread-safe.
 */
final class BranchCaptures {

  /** Sentinel indicating no branch match ID was recorded. */
  static final int NO_MATCH_ID = -1;

  /** Caps the number of distinct branch match tags to keep DFA terminal state growth bounded. */
  static final int MAX_BRANCHES = 512;

  /** Caps outer capture groups duplicated into per-branch fragments during compilation. */
  private static final int MAX_OUTER_CAPTURES = 16;

  /** Caps outer trailing zero-width assertions duplicated into per-branch fragments. */
  private static final int MAX_OUTER_SUFFIX_ASSERTIONS = 2;

  /** Bounds compile-time DAG analysis visits on huge or hostile shared-repeat ASTs. */
  static final int MAX_PLAN_VISITS = 65_536;

  private static final byte DAG_FLAG_NONE = 0;
  private static final byte DAG_FLAG_HAS_CAPTURE = 1;

  private static final int[] EMPTY_INTS = new int[0];

  /**
   * Fast path per branch:
   *
   * <ul>
   *   <li>{@code > 0}: branch has exactly one whole-match user capture group {@code g} and no other
   *       captures;
   *   <li>{@code 0}: branch has zero user captures (all user groups are unmatched {@code -1});
   *   <li>{@code -1}: consult {@link #complexRules} for multi-group whole-match, fixed-offset inner
   *       captures, or {@code null} (exact-engine fallback).
   * </ul>
   */
  private final int[] singleGroupOfBranch;

  /** Optional per-branch rules for branches where {@link #singleGroupOfBranch} is {@code -1}. */
  private final BranchRule[] complexRules;

  private final boolean allDerivableUtf16;
  private final boolean allDerivableUtf8;

  private BranchCaptures(
      int[] singleGroupOfBranch,
      BranchRule[] complexRules,
      boolean allDerivableUtf16,
      boolean allDerivableUtf8) {
    this.singleGroupOfBranch = singleGroupOfBranch;
    this.complexRules = complexRules;
    this.allDerivableUtf16 = allDerivableUtf16;
    this.allDerivableUtf8 = allDerivableUtf8;
  }

  /** Returns whether every branch can derive its captures in the given representation. */
  boolean derivableAll(boolean utf8) {
    return utf8 ? allDerivableUtf8 : allDerivableUtf16;
  }

  /** Returns the number of tagged top-level branches. */
  int branchCount() {
    return singleGroupOfBranch.length;
  }

  /**
   * Derives all capture registers for winning branch {@code branchId} from exact group-zero bounds
   * {@code [start, end)}.
   *
   * @param branchId 0-based branch match ID from {@link Dfa} or {@link StartRegisterSearch}
   * @param utf8 whether coordinates are UTF-8 byte offsets (otherwise UTF-16 code units)
   * @param start exact match start (inclusive)
   * @param end exact match end (exclusive)
   * @param groups destination capture register array of length {@code 2 * numCaptures}
   * @param alreadyCleared whether {@code groups[2..groups.length-1]} are already filled with {@code
   *     -1}
   * @return {@code true} if all registers were populated; {@code false} if this branch requires
   *     exact capture extraction (leaving {@code groups} untouched when {@code alreadyCleared} is
   *     true)
   */
  boolean derive(
      int branchId, boolean utf8, int start, int end, int[] groups, boolean alreadyCleared) {
    if (branchId < 0 || branchId >= singleGroupOfBranch.length || start < 0 || end < start) {
      return false;
    }
    int single = singleGroupOfBranch[branchId];
    if (single >= 0) {
      if (!alreadyCleared) {
        Arrays.fill(groups, 2, groups.length, -1);
      }
      groups[0] = start;
      groups[1] = end;
      if (single > 0) {
        int reg = 2 * single;
        if (reg + 1 >= groups.length) {
          return false;
        }
        groups[reg] = start;
        groups[reg + 1] = end;
      }
      return true;
    }
    if (complexRules == null) {
      return false;
    }
    BranchRule rule = complexRules[branchId];
    return rule != null && rule.derive(utf8, start, end, groups, alreadyCleared);
  }

  private sealed interface BranchRule permits WholeMatchGroupsRule, FixedOffsetRule {
    boolean derive(boolean utf8, int start, int end, int[] groups, boolean alreadyCleared);
  }

  // Internal carrier; array value semantics are not used and groupNums is never mutated.
  @SuppressWarnings("ArrayRecordComponent")
  private record WholeMatchGroupsRule(int[] groupNums) implements BranchRule {
    @Override
    public boolean derive(boolean utf8, int start, int end, int[] groups, boolean alreadyCleared) {
      if (!alreadyCleared) {
        Arrays.fill(groups, 2, groups.length, -1);
      }
      groups[0] = start;
      groups[1] = end;
      for (int g : groupNums) {
        int reg = 2 * g;
        if (reg + 1 >= groups.length) {
          return false;
        }
        groups[reg] = start;
        groups[reg + 1] = end;
      }
      return true;
    }
  }

  // Internal carrier; array value semantics are not used and offset tables are immutable.
  @SuppressWarnings("ArrayRecordComponent")
  private record FixedOffsetRule(
      int[] regs, int[] utf16Offsets, int utf16MinSpan, int[] utf8Offsets, int utf8MinSpan)
      implements BranchRule {
    @Override
    public boolean derive(boolean utf8, int start, int end, int[] groups, boolean alreadyCleared) {
      int[] offsets = utf8 ? utf8Offsets : utf16Offsets;
      int minSpan = utf8 ? utf8MinSpan : utf16MinSpan;
      if (offsets == null || end - start < minSpan) {
        return false;
      }
      if (!alreadyCleared) {
        Arrays.fill(groups, 2, groups.length, -1);
      }
      groups[0] = start;
      groups[1] = end;
      for (int i = 0; i < regs.length; i++) {
        int reg = regs[i];
        if (reg >= groups.length) {
          return false;
        }
        int o = offsets[i];
        groups[reg] = o >= 0 ? start + o : end - ~o;
      }
      return true;
    }

    boolean derivable(boolean utf8) {
      return (utf8 ? utf8Offsets : utf16Offsets) != null;
    }
  }

  // ---------------------------------------------------------------------------
  // Compile-time AST planning and Prog-slice analysis
  // ---------------------------------------------------------------------------

  /** Compile-time description of one flattened top-level branch. */
  // Compile-time carrier; array value semantics are not used.
  @SuppressWarnings("ArrayRecordComponent")
  record BranchSpec(
      Regexp ast, int[] outerGroups, int[] wholeMatchGroups, boolean hasInnerCaptures) {}

  /** Compile-time plan for emitting branch-tagged {@code OP_MATCH} instructions. */
  static final class Plan {
    private final List<Regexp> prefixNodes;
    private final List<Regexp> suffixAssertions;
    private final List<BranchSpec> branches;

    private Plan(
        List<Regexp> prefixNodes, List<Regexp> suffixAssertions, List<BranchSpec> branches) {
      this.prefixNodes = prefixNodes;
      this.suffixAssertions = suffixAssertions;
      this.branches = branches;
    }

    List<Regexp> prefixNodes() {
      return prefixNodes;
    }

    List<Regexp> suffixAssertions() {
      return suffixAssertions;
    }

    int branchCount() {
      return branches.size();
    }

    BranchSpec branch(int index) {
      return branches.get(index);
    }

    /**
     * Builds the immutable {@link BranchCaptures} table from the compiled {@link Prog} slices of
     * each branch. Returns {@code null} if no branch is derivable in either representation.
     */
    BranchCaptures build(
        Prog prog, int[] branchStarts, int[] branchMatchInsts, int[] loInsts, int[] hiInsts) {
      int n = branches.size();
      int[] singleGroup = new int[n];
      BranchRule[] complex = null;
      boolean anyDerivable = false;
      boolean allUtf16 = true;
      boolean allUtf8 = true;

      for (int b = 0; b < n; b++) {
        BranchSpec spec = branches.get(b);
        if (!spec.hasInnerCaptures()) {
          int[] wg = spec.wholeMatchGroups();
          if (wg.length == 0) {
            singleGroup[b] = 0;
            anyDerivable = true;
          } else if (wg.length == 1) {
            singleGroup[b] = wg[0];
            anyDerivable = true;
          } else {
            singleGroup[b] = -1;
            if (complex == null) {
              complex = new BranchRule[n];
            }
            complex[b] = new WholeMatchGroupsRule(wg);
            anyDerivable = true;
          }
        } else {
          singleGroup[b] = -1;
          FixedOffsetCaptures.BranchOffsets analyzed =
              FixedOffsetCaptures.analyzeBranchSlice(
                  prog, loInsts[b], hiInsts[b], branchStarts[b], branchMatchInsts[b]);
          if (analyzed != null) {
            if (complex == null) {
              complex = new BranchRule[n];
            }
            FixedOffsetRule rule =
                new FixedOffsetRule(
                    analyzed.regs(),
                    analyzed.utf16Offsets(),
                    analyzed.utf16MinSpan(),
                    analyzed.utf8Offsets(),
                    analyzed.utf8MinSpan());
            complex[b] = rule;
            anyDerivable = true;
            allUtf16 &= rule.derivable(false);
            allUtf8 &= rule.derivable(true);
          } else {
            allUtf16 = false;
            allUtf8 = false;
          }
        }
      }

      if (!anyDerivable) {
        return null;
      }
      return new BranchCaptures(singleGroup, complex, allUtf16, allUtf8);
    }
  }

  /**
   * Analyzes {@code root} (the simplified, anchor-stripped AST) and returns a branch-tagging plan
   * when it is a top-level alternation with branch-specific captures, or {@code null} otherwise.
   */
  static Plan plan(Regexp root, int numCaptures) {
    if (root == null || numCaptures <= 1) {
      return null;
    }

    // Peel outer CAPTURE / NON_CAPTURE and zero-width CONCAT siblings to locate the top-level
    // ALTERNATE.
    IntArrayList outerGroups = new IntArrayList();
    List<Regexp> prefixNodes = new ArrayList<>();
    List<Regexp> suffixAssertions = new ArrayList<>();
    Regexp cur = root;
    peel:
    while (true) {
      switch (cur.op) {
        case NON_CAPTURE -> cur = cur.sub();
        case CAPTURE -> {
          if (cur.cap > 0) {
            if (outerGroups.size() >= MAX_OUTER_CAPTURES) {
              return null;
            }
            outerGroups.add(cur.cap);
          }
          cur = cur.sub();
        }
        case CONCAT -> {
          int coreIndex = findSingleNonZeroWidthChild(cur.subs);
          if (coreIndex < 0) {
            return null;
          }
          // Since all siblings are zero-width, outer captures around them still span [start, end).
          for (int i = 0; i < coreIndex; i++) {
            Regexp sib = cur.subs.get(i);
            if (sib.op != RegexpOp.EMPTY_MATCH) {
              prefixNodes.add(sib);
            }
          }
          // Prepend this CONCAT's trailing assertions in order before any outer suffix assertions.
          List<Regexp> localSuffix = null;
          for (int i = coreIndex + 1; i < cur.subs.size(); i++) {
            Regexp sib = cur.subs.get(i);
            if (sib.op != RegexpOp.EMPTY_MATCH) {
              if (localSuffix == null) {
                localSuffix = new ArrayList<>();
              }
              localSuffix.add(sib);
            }
          }
          if (localSuffix != null) {
            if (localSuffix.size() + suffixAssertions.size() > MAX_OUTER_SUFFIX_ASSERTIONS) {
              return null;
            }
            localSuffix.addAll(suffixAssertions);
            suffixAssertions = localSuffix;
          }
          cur = cur.subs.get(coreIndex);
        }
        default -> {
          break peel;
        }
      }
    }

    if (cur.op != RegexpOp.ALTERNATE || cur.nsub() < 2) {
      return null;
    }

    // Analyze the entire alternation DAG once by node identity under a strict visit budget so
    // shared repeat subtrees (e.g. X{1000}) and deeply nested alternations cannot rescan nodes.
    IdentityHashMap<Regexp, Byte> dagFlags = analyzeSubtreeDag(cur);
    if (dagFlags == null) {
      return null;
    }

    // Flatten top-level ALTERNATEs that contain branch-specific captures using an explicit stack.
    List<BranchSpec> branches = new ArrayList<>();
    ArrayDeque<FlattenFrame> stack = new ArrayDeque<>();
    int[] initialOuter = outerGroups.size() == 0 ? EMPTY_INTS : outerGroups.toArray();
    for (int i = cur.nsub() - 1; i >= 0; i--) {
      stack.push(new FlattenFrame(cur.subs.get(i), initialOuter));
    }

    boolean anyBranchSpecificCapture = false;
    boolean anyZeroInnerBranch = false;
    boolean anyPotentiallyFixedInnerBranch = false;

    while (!stack.isEmpty()) {
      FlattenFrame frame = stack.pop();
      Regexp node = frame.node;
      int[] enclosing = frame.outerGroups;

      // Peel CAPTURE / NON_CAPTURE wrappers directly around a nested ALTERNATE when that
      // ALTERNATE itself splits user captures across its children.
      IntArrayList localOuter = null;
      Regexp unwrapped = node;
      while (unwrapped.op == RegexpOp.NON_CAPTURE || unwrapped.op == RegexpOp.CAPTURE) {
        if (unwrapped.op == RegexpOp.CAPTURE && unwrapped.cap > 0) {
          if (localOuter == null) {
            localOuter = new IntArrayList();
            for (int g : enclosing) {
              localOuter.add(g);
            }
          }
          if (localOuter.size() >= MAX_OUTER_CAPTURES) {
            return null;
          }
          localOuter.add(unwrapped.cap);
        }
        unwrapped = unwrapped.sub();
      }

      if (unwrapped.op == RegexpOp.ALTERNATE
          && unwrapped.nsub() >= 2
          && hasUserCapture(dagFlags, unwrapped)) {
        int[] nextOuter = localOuter == null ? enclosing : localOuter.toArray();
        if (branches.size() + stack.size() + unwrapped.nsub() > MAX_BRANCHES) {
          return null;
        }
        for (int i = unwrapped.nsub() - 1; i >= 0; i--) {
          stack.push(new FlattenFrame(unwrapped.subs.get(i), nextOuter));
        }
        continue;
      }

      if (branches.size() >= MAX_BRANCHES) {
        return null;
      }

      // Leaf branch: peel whole-match captures (including across zero-width CONCAT siblings)
      // to classify whether any user capture remains inside the branch body.
      IntArrayList wholeGroups = new IntArrayList();
      for (int g : enclosing) {
        wholeGroups.add(g);
      }
      Regexp body = peelWholeMatchCaptures(node, wholeGroups);
      boolean hasInner = hasUserCapture(dagFlags, body);
      int[] wg = wholeGroups.size() == 0 ? EMPTY_INTS : wholeGroups.toArray();
      if (hasInner || wg.length != initialOuter.length) {
        anyBranchSpecificCapture = true;
      }
      if (!hasInner) {
        anyZeroInnerBranch = true;
      } else if (!anyZeroInnerBranch && mayHaveFixedInnerCaptures(body)) {
        anyPotentiallyFixedInnerBranch = true;
      }
      branches.add(new BranchSpec(node, enclosing, wg, hasInner));
    }

    if (branches.size() < 2 || !anyBranchSpecificCapture) {
      return null;
    }
    if (!anyZeroInnerBranch && !anyPotentiallyFixedInnerBranch) {
      return null;
    }
    return new Plan(prefixNodes, suffixAssertions, branches);
  }

  // Compile-time DFS stack frame; array value semantics are not used.
  @SuppressWarnings("ArrayRecordComponent")
  private record FlattenFrame(Regexp node, int[] outerGroups) {}

  private static boolean isSafeZeroWidth(Regexp re) {
    return switch (re.op) {
      case EMPTY_MATCH,
          BEGIN_LINE,
          END_LINE,
          BEGIN_TEXT,
          END_TEXT,
          WORD_BOUNDARY,
          NO_WORD_BOUNDARY ->
          true;
      default -> false;
    };
  }

  /**
   * Returns the index of the single child in {@code subs} that is not a safe zero-width assertion,
   * or {@code -1} if zero or more than one child is non-zero-width.
   */
  private static int findSingleNonZeroWidthChild(List<Regexp> subs) {
    if (subs == null || subs.isEmpty()) {
      return -1;
    }
    int found = -1;
    for (int i = 0; i < subs.size(); i++) {
      if (!isSafeZeroWidth(subs.get(i))) {
        if (found >= 0) {
          return -1;
        }
        found = i;
      }
    }
    return found;
  }

  /**
   * Peels outer {@code CAPTURE}, {@code NON_CAPTURE}, and zero-width-sibling {@code CONCAT}
   * wrappers from a leaf branch, appending every whole-match user capture group to {@code out}.
   */
  private static Regexp peelWholeMatchCaptures(Regexp node, IntArrayList out) {
    Regexp cur = node;
    while (true) {
      switch (cur.op) {
        case NON_CAPTURE -> cur = cur.sub();
        case CAPTURE -> {
          if (cur.cap > 0) {
            out.add(cur.cap);
          }
          cur = cur.sub();
        }
        case CONCAT -> {
          int coreIndex = findSingleNonZeroWidthChild(cur.subs);
          if (coreIndex < 0) {
            return cur;
          }
          cur = cur.subs.get(coreIndex);
        }
        default -> {
          return cur;
        }
      }
    }
  }

  private static boolean hasUserCapture(IdentityHashMap<Regexp, Byte> dagFlags, Regexp node) {
    Byte flags = dagFlags.get(node);
    return flags != null && (flags & DAG_FLAG_HAS_CAPTURE) != 0;
  }

  private static boolean isDisqualifyingOp(RegexpOp op) {
    return switch (op) {
      case PREVIOUS_MATCH_END, GRAPHEME_CLUSTER, GRAPHEME_CLUSTER_BOUNDARY, HAVE_MATCH -> true;
      default -> false;
    };
  }

  /**
   * Computes bottom-up user-capture presence for every reachable node in the DAG rooted at {@code
   * root} using identity memoization and a strict visit budget. Returns {@code null} if any node is
   * DFA-disqualifying or the visit budget is exceeded.
   */
  private static IdentityHashMap<Regexp, Byte> analyzeSubtreeDag(Regexp root) {
    IdentityHashMap<Regexp, Byte> flags = new IdentityHashMap<>();
    ArrayDeque<Regexp> stack = new ArrayDeque<>();
    ArrayDeque<Boolean> post = new ArrayDeque<>();
    stack.push(root);
    post.push(Boolean.FALSE);
    int visits = 0;

    while (!stack.isEmpty()) {
      Regexp re = stack.pop();
      boolean isPost = post.pop();
      if (flags.containsKey(re)) {
        continue;
      }
      if (!isPost) {
        if (++visits > MAX_PLAN_VISITS) {
          return null;
        }
        if (isDisqualifyingOp(re.op)) {
          return null;
        }
        stack.push(re);
        post.push(Boolean.TRUE);
        if (re.subs != null) {
          Regexp prev = null;
          for (int i = re.subs.size() - 1; i >= 0; i--) {
            if (++visits > MAX_PLAN_VISITS) {
              return null;
            }
            Regexp child = re.subs.get(i);
            // Repeated copies in a simplified finite repeat share identical child references.
            if (child == prev || flags.containsKey(child)) {
              continue;
            }
            prev = child;
            stack.push(child);
            post.push(Boolean.FALSE);
          }
        }
      } else {
        byte f = (re.op == RegexpOp.CAPTURE && re.cap > 0) ? DAG_FLAG_HAS_CAPTURE : DAG_FLAG_NONE;
        if (re.subs != null) {
          Regexp prev = null;
          for (int i = 0; i < re.subs.size(); i++) {
            Regexp child = re.subs.get(i);
            if (child == prev) {
              continue;
            }
            prev = child;
            Byte cf = flags.get(child);
            if (cf != null) {
              f = (byte) (f | cf);
            }
          }
        }
        flags.put(re, f);
      }
    }
    return flags;
  }

  /**
   * Cheap heuristic used only when every branch has inner captures: checks whether {@code body} has
   * a top-level concatenation whose first or last element is a fixed-width non-quantified prefix or
   * suffix wrapping captures (e.g. {@code "([^"]*)"} or {@code 0x([0-9a-f]+)}), avoiding tagging
   * patterns like {@code (\w+)=(\d+)|(\w+):(\w+)} where no branch can ever have fixed offsets.
   */
  private static boolean mayHaveFixedInnerCaptures(Regexp body) {
    if (body.op != RegexpOp.CONCAT || body.subs == null || body.subs.size() < 2) {
      return false;
    }
    int variableCount = 0;
    for (int i = 0; i < body.subs.size(); i++) {
      Regexp sub = body.subs.get(i);
      if (!isObviouslyFixedWidthElement(sub)) {
        variableCount++;
        if (variableCount > 1) {
          return false;
        }
      }
    }
    return true;
  }

  private static boolean isObviouslyFixedWidthElement(Regexp re) {
    Regexp cur = re;
    while (cur != null && (cur.op == RegexpOp.CAPTURE || cur.op == RegexpOp.NON_CAPTURE)) {
      cur = cur.nsub() == 1 ? cur.sub() : null;
    }
    if (cur == null) {
      return false;
    }
    return switch (cur.op) {
      case EMPTY_MATCH,
          BEGIN_LINE,
          END_LINE,
          BEGIN_TEXT,
          END_TEXT,
          WORD_BOUNDARY,
          NO_WORD_BOUNDARY,
          LITERAL,
          LITERAL_STRING,
          CHAR_CLASS,
          ANY_CHAR ->
          true;
      default -> false;
    };
  }
}
