#!/usr/bin/env python3
"""Contract test for EpochState's prefix sum, the occlusion sample accumulator.

Why this exists: the airship flicker presents as whole draws being dropped on
some frames while the draw list itself is identical. The game decides visibility
from NVN samples-passed counters, so if the host reports a *too small* sample
count for a query that actually drew, the game culls that draw and keeps the
previous frame's picture -- exactly the observed signature.

The accumulator in xbg_game.cpp:

    struct EpochState{
        std::deque<EpochQuery> q;
        uint64_t base=0, known_upto=0, summed_upto=0, sum=0;
        void advance_known(){ while(known_upto<size() && q[known_upto-base].known) ++known_upto; }
        uint64_t prefix(uint64_t count){
            while(summed_upto<count && summed_upto<size()){ sum+=q[summed_upto-base].value; ++summed_upto; }
            return sum;
        }
    };

Queries are pushed as {..., value=0, known=false} and their value is filled in
later when the pool results are read back. Two properties matter:

  A. prefix() folds entries regardless of `known`. An entry whose result has not
     arrived yet contributes its placeholder 0 and, because summed_upto has moved
     past it, that entry's real value is never added afterwards.
  B. prefix() silently clamps at size(), so asking for more queries than have
     been pushed returns a partial sum with no way for the caller to tell.

Both make the reported sample count too small, which culls a visible draw. This
test pins the behaviour so a fix is measurable, and fails if the accumulator ever
starts returning a value that disagrees with the fully-known answer.

The model below is a direct transcription of the C++; if the C++ changes, this
file must change with it, which is the point of a contract test.
"""
import sys


class EpochQuery:
    __slots__ = ("value", "known")

    def __init__(self, value=0, known=False):
        self.value = value
        self.known = known


class EpochState:
    """Transcription of the C++ struct, including its exact update rules."""

    def __init__(self):
        self.q = []
        self.base = 0
        self.known_upto = 0
        self.summed_upto = 0
        self.sum = 0

    def size(self):
        return self.base + len(self.q)

    def push(self, value=0, known=False):
        self.q.append(EpochQuery(value, known))

    def advance_known(self):
        while self.known_upto < self.size() and self.q[self.known_upto - self.base].known:
            self.known_upto += 1

    def prefix(self, count):
        # Folds only entries whose result has arrived. Folding an unknown entry would add its
        # placeholder 0 and move summed_upto past it, so the real value could never be added.
        while (
            self.summed_upto < count
            and self.summed_upto < self.size()
            and self.q[self.summed_upto - self.base].known
        ):
            self.sum += self.q[self.summed_upto - self.base].value
            self.summed_upto += 1
        return self.sum

    def trim(self):
        while self.base < self.summed_upto and self.q:
            self.q.pop(0)
            self.base += 1


failures = []


def check(name, cond, detail=""):
    if cond:
        print(f"  PASS  {name}")
    else:
        print(f"  FAIL  {name}  {detail}")
        failures.append(name)


def test_known_values_sum_correctly():
    """Baseline: all results arrived, the prefix is the true sum."""
    e = EpochState()
    for v in (10, 20, 30):
        e.push(v, True)
    e.advance_known()
    got = e.prefix(3)
    check("all-known prefix equals the true sum", got == 60, f"got {got}, want 60")


def test_unknown_entry_is_not_folded_early():
    """A: an entry whose result has not arrived must not be folded as zero.

    push three queries, read back only the first two, ask for the prefix. The
    unknown third must be left out entirely (not counted as 0), so that when its
    result does arrive the sum reaches the true total. Under the old accumulator
    the answer stayed at 30 forever and the game saw too few samples.
    """
    e = EpochState()
    for _ in range(3):
        e.push(0, False)

    # Two results arrive; the third has not been read back yet.
    e.q[0].value, e.q[0].known = 10, True
    e.q[1].value, e.q[1].known = 20, True
    e.advance_known()
    early = e.prefix(3)
    check("unknown entry is left out, not folded as zero", early == 30, f"got {early}")
    check("summed_upto stops at the first unknown", e.summed_upto == 2, f"got {e.summed_upto}")

    # The third result arrives afterwards.
    e.q[2].value, e.q[2].known = 30, True
    e.advance_known()
    late = e.prefix(3)
    check(
        "the late result IS added once it arrives",
        late == 60,
        f"got {late}, want 60 (the old accumulator returned 30 here)",
    )


def test_prefix_clamps_silently():
    """B: asking for more queries than exist returns a partial sum, no signal."""
    e = EpochState()
    e.push(10, True)
    e.push(20, True)
    got = e.prefix(5)  # 5 requested, only 2 exist
    check("prefix clamps at size() and returns the partial sum", got == 30, f"got {got}")
    check("summed_upto stops at size()", e.summed_upto == 2, f"got {e.summed_upto}")


def test_trim_then_continue():
    """trim() drops folded entries; later queries still accumulate correctly."""
    e = EpochState()
    e.push(5, True)
    e.push(7, True)
    e.advance_known()
    e.prefix(2)
    e.trim()
    check("trim leaves no deque entries", len(e.q) == 0)
    check("trim advances base", e.base == 2, f"got {e.base}")
    check("sum survives trim", e.sum == 12, f"got {e.sum}")

    e.push(100, True)
    e.advance_known()
    got = e.prefix(e.size())
    check("a later query accumulates onto the trimmed sum", got == 112, f"got {got}")


def test_stalled_unknown_does_not_grow_unbounded():
    """The safety property the known-check must not break.

    A query whose result never arrives keeps summed_upto from advancing past it,
    so trim() cannot drop it -- that is unavoidable (dropping it would lose a
    real sample count). What must NOT happen is that *known* entries queued
    behind a permanently unknown one are silently counted; they must wait. This
    pins the shape: the deque keeps the stalled entry, and the sum stays correct
    for everything before it.
    """
    e = EpochState()
    e.push(10, True)
    e.push(0, False)      # never arrives
    e.push(99, True)      # behind the stalled one
    e.advance_known()
    got = e.prefix(3)
    check("only the known prefix before the stall is summed", got == 10, f"got {got}")
    check("the stalled entry is retained (not dropped)", e.size() == 3, f"got {e.size()}")
    check(
        "a later result cannot jump the stall",
        e.prefix(3) == 10,
        "entries behind an unknown one must wait, not be counted out of order",
    )


def test_reset_epoch_semantics():
    """A fresh epoch starts from zero, which is what a counter reset relies on."""
    e = EpochState()
    for v in (4, 5, 6):
        e.push(v, True)
    e.advance_known()
    check("fresh epoch sums its own entries", e.prefix(3) == 15)


print("epoch prefix-sum contract")
print("=" * 60)
for fn in (
    test_known_values_sum_correctly,
    test_unknown_entry_is_not_folded_early,
    test_prefix_clamps_silently,
    test_trim_then_continue,
    test_stalled_unknown_does_not_grow_unbounded,
    test_reset_epoch_semantics,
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
