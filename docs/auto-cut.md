# Automatic cut insertion

Ordered choice `A / B` tries `B` if `A` fails. A cut inside `A` commits to
that alternative once execution reaches the cut. This can allow the generated
packrat parser to discard earlier memo entries when no enclosing choice can
still backtrack to them.

## Failure analysis

For a candidate `A ^ B / R`, the pass checks whether any input satisfies both
of these conditions.

- `A` succeeds and `B` then fails at the position reached by `A`.
- Some later alternative in `R` can succeed or reach an opaque operation.

If their intersection is empty, the cut preserves the result of this choice.
On a successful first alternative the original parser already skips `R`. On
failure after the cut, the proof establishes that the remaining alternatives
can only fail without reaching an observable operation.

The analysis represents predicates on input suffixes as Boolean gates.
`success(E, K)` means that PEG expression `E` succeeds and the predicate
`K` holds at its end position. A character transition reads the next suffix
state. Other gates compose predicates at the same position.

- Sequences compose the predicates from right to left.
- For ordered choice, a later branch is evaluated only if the earlier branch
  fails. The predicate for failure is the complement of the **exact** success
  predicate with a trivial continuation.
- A repetition tries another iteration while its body succeeds, and applies
  the continuation only when the body fails. The pass requires proof that
  each successful iteration consumes input.
- Syntactic predicates test the body at the current position and keep that
  position for the continuation.

The state for empty input is evaluated first. The search prepends one
representative of every UTF-16 equivalence class and visits each new Boolean
state once. A candidate is proven only after the reachable states are
exhausted with no conflict. This checks arbitrary input lengths without
materializing the full automaton in advance.

The analyzed branch must be pure and nonrecursive. On later branches the
pass overapproximates unsupported expressions, including Java code, captures,
explicit cuts and recursive calls, as opaque. A known prefix before an opaque
operation still constrains when it can be reached. An action after a
successful body is kept observable even if a following expression fails.
The analysis has finite budgets for gates, reachable states, character
classes, rule expansion and gate evaluations. It leaves unproved cuts out.

This mode also runs the LL(*)-style proof and keeps the earliest cut
established by either analysis.

The equivalence applies to the PEG on a fixed finite input, including
success, consumed position, semantic value and grammar actions. Failure
diagnostics and the number of reads from a custom `Reader` may differ.

## LL(*)-style analysis

```sh
mkdir -p target/example
sbt "run --auto-cut-llstar example/LLStarCutParser.ypp target/example"
```

The pass builds a symbolic epsilon-NFA for an ordered choice. Its character
transitions carry sets of UTF-16 code units. Each non-final alternative gets
candidate commit points between its sequence elements. For each point, a
product search compares the language of prefixes consumed up to that point
with the language of prefixes that could still lead to a successful or
effectful later alternative. It follows only transitions with intersecting
character sets. If one side accepts while the other can still accept an
extension of the same prefix, the branches can overlap. The pass inserts a
cut at the earliest point whose product has no such path.

The search closes cycles, so the proof can cover prefixes of arbitrary length.
Repetitions and consuming direct or mutual tail recursion with the
same continuation become automaton loops. In the example, `digits "a" "!"`
and `digits "b" "?"` share arbitrarily many digits. The pass proves it can
commit after matching `a`. The generated parser executes an ordinary cut.

The proof overapproximates PEG execution. It ignores ordered-choice priority
and repetition greediness when constructing the automaton, and treats finite,
effect-free syntactic lookahead as potentially successful. General recursion,
cuts, and effects that cannot be modeled lead to an opaque state. An opaque
state can overlap any extension of the input already matched. This includes
Java actions on branches that ultimately fail. Nullable repetition can also
lead to an opaque state because it may fail to advance.

Each decision has analysis budgets: 4,096 NFA states, 65,536 product states
per candidate, 500,000 transition comparisons, and 64 active rule expansions.
The NFA budget is shared across the top-level elements of a choice so a
complex suffix cannot exhaust the budget for a competing branch's first
element. Reaching a budget makes the analysis conservative and leaves any
unproved cut out. All prediction analysis runs during parser generation.

## Bounded prefix analysis

Use `--auto-cut-prefix` to generate a parser with the prefix pass. For each
non-final alternative made up of a sequence, the pass visits the boundaries
between sequence elements in order. At each boundary it compares two sets of
possible input prefixes.

- The prefixes consistent with the sequence elements already matched.
- The prefixes under which any later alternative can succeed or reach an
  operation the analysis cannot reason about.

Each prefix is a sequence of UTF-16 character sets. A mismatch in any shared
position rules out an overlap. If one prefix ends before the other, they can
still overlap. The pass inserts a cut at the first boundary where every path
has a nonempty prefix and the two sets are disjoint.

For example, the first rule in [PrefixCutParser.ypp](../example/PrefixCutParser.ypp)
uses `lower "!" / upper "?"` with `lower = "a" [0-4]` and
`upper = "a" [5-9]`. After `lower` succeeds, the second character excludes
`upper`, so the pass can commit before trying `"!"`.

The analysis follows rule references, combines sequences and ordered choices
conservatively, and models string literals, character classes, and wildcards.
It keeps both the empty path and the possible initial prefixes of a repetition.
A nullable alternative can therefore prevent an insertion. Recursion, predicates,
Java code, captures, and existing cuts can make a path opaque. If a later branch
can run Java code and then fail, the pass keeps the prefix required to reach
that code. This prevents a cut from suppressing its execution.

The analysis tracks up to eight UTF-16 code units, 64 paths per summary, and 32
active rule expansions. When information runs out, the unresolved suffix is
unconstrained. These limits trade optimization opportunities for a bounded
analysis. They do not limit the input the generated parser can process.

The pass is designed to preserve success or failure, consumed position on
success, and semantic results. Failure diagnostics can change because the parser
no longer visits ruled-out alternatives. Differential tests generate and
compile parsers with and without the pass, then compare their results over an
exhaustive set of short inputs.

## Choosing a CLI mode

| Option | Behavior |
| --- | --- |
| No cut option | Generates a parser with any explicit cuts in the grammar. |
| `--auto-cut-failure` | Generates a parser using static PEG failure analysis. |
| `--auto-cut-llstar` | Generates a parser using the symbolic LL(*)-style analysis. |
| `--auto-cut-prefix` | Generates a parser using the bounded prefix analysis. |
| `--ac --ACfirst -1 --ACfollow` | Generates a parser using the existing FIRST/FOLLOW passes. |
| `--reg` | Runs the legacy DFA-based analysis and reports the cut count. |

Select one automatic cut mode per invocation. If modes are combined, precedence is
failure analysis, LL(*), bounded prefix, then FIRST/FOLLOW. The printed cut count includes explicit cuts.
