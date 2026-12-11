# 0003: The JS backend reports the typer's diagnostics without failing emit

Date: 2026-12-11
Decided by: Jack (surface, do not fail), implemented with the agent.

## Context

ADR 0002 runs the typer once per JS emit and defers its diagnostics as a follow-up.
py and cpp surface their typer diagnostics and fail emit on ERROR severity:
`KiraPyBackend.run` renders every diagnostic and returns exit 1 when any is an
ERROR. The JS backend dropped its diagnostics silently, so an expression-level
type error the validator does not catch still emitted with no word.

The follow-up was measured before deciding (2026-12-11): a temporary patch
recorded every diagnostic the JS typer produced across the full test suite. The
numbers:

- 44 diagnostics across the JS tests: 30 ERROR, 8 WARNING, 6 NOTE.
- The js-golden corpus: 9 of 17 cases carry ERRORs, 23 in total, and all 17 pass
  today: `rules.mutability.field` x14, `types.type.key` x4, and
  `types.with.discarded`, `types.call.print-args`, `types.mutable.contagion`,
  `types.static-assert.position`, `types.assign.mismatch` once each; plus
  `rules.with.fill` WARNING x4 and `rules.with.fold` NOTE x4.
- Of the 30 in-process ERRORs, about 9 sit on negative or refusal tests by
  design; the other 21 sit on positive tests that pass today (MinifiedCodegenTest
  x3 programs, JSCodeGeneratorSmokeTest's empty-arr and trait tests, JSLambdaTest's
  captured-struct test, the shadow tests, OperatorOverloadTest's sample).

The dominant code, `rules.mutability.field`, flags writes to fields that are not
`Mutable`, which JS's value-copy semantics lower fine. `types.assign.mismatch`
flags a nominal trait mismatch (a Dog passed as a Speaker), which JS duck-typing
is designed to accept. These are Kira-semantic strictness the JS corpus never
adopted, not broken lowerings: every one of these programs emits and runs
correctly under node today.

## Decision

1. The JS CLI path reports the typer's diagnostics and never fails emit on them.
   After a successful `kira --target js`, the CLI renders every diagnostic, at
   every severity, as a `-- Diagnostic Report:` line, then a one-line count
   summary; the exit code stays 0. The generator exposes `typerFindings()` for
   this, read after `generate()` returns.

2. The refusal contract is unchanged: a construct the JS backend cannot lower
   still raises `UnsupportedConstruct` and exits 1 (`reportUnsupported`). What
   changes is only what happens to findings that do not block the lowering: they
   are reported, not fatal.

3. This closes the follow-up ADR 0002 left open ("the typer's diagnostics are
   not surfaced on JS yet").

## Alternatives considered

- Fail on ERROR like py: rejected because 9 of 17 goldens and about 11 positive
  test programs would newly fail on ERRORs that JS lowers fine. Making them pass
  means reworking the corpus (Mutable fields, `with` construction, nominal trait
  conformance) and fighting JS duck typing, for findings whose value is
  visibility, not correctness.
- Fail on `types.*` codes only and render `rules.*` as warnings: a middle
  ground, but it splits the contract by code prefix and still fails the nominal
  trait `assign.mismatch` golden, which JS duck typing is designed to accept.
- Keep dropping the diagnostics: rejected because it leaves the typer's findings
  invisible to JS users, which is the gap this ADR closes.

## Consequences

- `kira --target js` reports the typer's diagnostics for the program it emits,
  at every severity, and exits 0. JSTyperDiagnosticsTest pins both sides: a
  program with a finding is reported and still emits, and a clean program reports
  nothing.
- The JS corpus keeps its loose programs (field writes without `Mutable`,
  duck-typed trait arguments). If the project ever adopts Kira's mutability and
  nominal-trait rules on JS, this ADR is superseded and the corpus is reworked.
- The plain-C backend still never runs the typer, so it still has nothing to
  report; that gap is unchanged.