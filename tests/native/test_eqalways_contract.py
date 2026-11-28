#!/usr/bin/env python3
"""Contract test for the eqalways diagnostic's selection rule.

The airship flicker looks like whole draws vanishing on some frames while the
draw list is identical. The 2026-11-26 airship report found the main pass has
draws that compare depth with VK_COMPARE_OP_EQUAL against the value a depth
prepass wrote. EQUAL passes only when both passes computed the same depth bit
for bit, so a one-ULP difference drops the whole draw and the frame keeps what
was already there -- a hard-edged patch that comes and goes.

`eqalways` is the diagnostic for that: it rewrites such comparisons to ALWAYS so
the draws can never be dropped, and the flicker disappearing would locate the
cause. It is diagnostic only -- ALWAYS changes what is drawn.

The rewrite is deliberately narrow. Getting the predicate wrong either misses
the draws that matter or silently changes depth behaviour across the whole
frame, so the rule is pinned here:

    rewrite  <=>  eq_always_diagnostic
              and  depthTestEnable
              and  not depthWriteEnable
              and  depthCompareOp == VK_COMPARE_OP_EQUAL

Why each clause:
  * depthWriteEnable must be false: a depth-writing draw is the prepass itself.
    Turning its EQUAL into ALWAYS would change what depth it writes, which is a
    different experiment (and would corrupt the very values the main pass reads).
  * depthTestEnable must be true: with the test off the compare op is unused, so
    rewriting it would be a no-op that inflates the hit counter and makes the
    diagnostic look like it ran when it could not have mattered.
  * only EQUAL: LESS/GREATER/LEQUAL/GEQUAL draws are not depth-identity
    comparisons and must keep their behaviour.

Usage: python3 -I test_eqalways_contract.py
"""
import sys

VK_COMPARE_OP_NEVER = 0
VK_COMPARE_OP_LESS = 1
VK_COMPARE_OP_EQUAL = 2
VK_COMPARE_OP_LEQUAL = 3
VK_COMPARE_OP_GREATER = 4
VK_COMPARE_OP_NOTEQUAL = 5
VK_COMPARE_OP_GEQUAL = 6
VK_COMPARE_OP_ALWAYS = 7


def should_rewrite(diag, depth_test, depth_write, compare_op):
    """Transcription of the guard added next to spell_depth_diagnostic."""
    return (
        diag
        and depth_test
        and not depth_write
        and compare_op == VK_COMPARE_OP_EQUAL
    )


def applied(diag, depth_test, depth_write, compare_op):
    """The compare op the pipeline ends up with."""
    if should_rewrite(diag, depth_test, depth_write, compare_op):
        return VK_COMPARE_OP_ALWAYS
    return compare_op


failures = []


def check(name, cond, detail=""):
    if cond:
        print(f"  PASS  {name}")
    else:
        print(f"  FAIL  {name}  {detail}")
        failures.append(name)


def test_the_case_it_exists_for():
    """A no-write EQUAL draw -- the one that a prepass depth mismatch drops."""
    check(
        "no-write EQUAL is rewritten when the diagnostic is on",
        applied(True, True, False, VK_COMPARE_OP_EQUAL) == VK_COMPARE_OP_ALWAYS,
    )
    check(
        "the same draw is untouched when the diagnostic is off",
        applied(False, True, False, VK_COMPARE_OP_EQUAL) == VK_COMPARE_OP_EQUAL,
    )


def test_prepass_is_never_rewritten():
    """A depth-writing draw IS the prepass; rewriting it corrupts the source values."""
    for diag in (True, False):
        check(
            f"depth-writing EQUAL is untouched (diag={diag})",
            applied(diag, True, True, VK_COMPARE_OP_EQUAL) == VK_COMPARE_OP_EQUAL,
        )


def test_test_disabled_is_not_counted():
    """With the test off the compare op is unused; rewriting would be a false hit."""
    check(
        "EQUAL with depthTestEnable=0 is untouched",
        applied(True, False, False, VK_COMPARE_OP_EQUAL) == VK_COMPARE_OP_EQUAL,
        "a no-op rewrite inflates the hit counter and misleads the diagnostic",
    )


def test_other_compare_ops_keep_their_behaviour():
    """Only EQUAL is a depth-identity test; everything else must pass through."""
    for op, label in (
        (VK_COMPARE_OP_LESS, "LESS"),
        (VK_COMPARE_OP_LEQUAL, "LEQUAL"),
        (VK_COMPARE_OP_GREATER, "GREATER"),
        (VK_COMPARE_OP_GEQUAL, "GEQUAL"),
        (VK_COMPARE_OP_NOTEQUAL, "NOTEQUAL"),
        (VK_COMPARE_OP_NEVER, "NEVER"),
        (VK_COMPARE_OP_ALWAYS, "ALWAYS"),
    ):
        check(
            f"{label} is untouched with the diagnostic on",
            applied(True, True, False, op) == op,
        )


def test_hit_counter_only_counts_real_rewrites():
    """The counter is what tells you the probe reached pipelines at all.

    If it counts draws it did not change, `pipelines=` stops being evidence that
    the scene even has no-write EQUAL draws, and a "flicker unchanged" result
    would be read as "EQUAL is not the cause" when the probe never applied.
    """
    cases = [
        (True, True, False, VK_COMPARE_OP_EQUAL, 1),
        (True, True, True, VK_COMPARE_OP_EQUAL, 0),
        (True, False, False, VK_COMPARE_OP_EQUAL, 0),
        (True, True, False, VK_COMPARE_OP_LEQUAL, 0),
        (False, True, False, VK_COMPARE_OP_EQUAL, 0),
    ]
    total = sum(should_rewrite(*c[:4]) for c in cases)
    want = sum(c[4] for c in cases)
    check("hit counter matches the number of real rewrites", total == want,
          f"got {total}, want {want}")


print("eqalways diagnostic contract")
print("=" * 60)
for fn in (
    test_the_case_it_exists_for,
    test_prepass_is_never_rewritten,
    test_test_disabled_is_not_counted,
    test_other_compare_ops_keep_their_behaviour,
    test_hit_counter_only_counts_real_rewrites,
):
    print(f"\n{fn.__name__}")
    fn()

print()
print("=" * 60)
if failures:
    print(f"{len(failures)} FAILED: {failures}")
    sys.exit(1)
print("all checks passed")
sys.exit(0)
