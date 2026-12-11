# 0005: The C backend reports the typer's diagnostics without failing emit

Date: 2026-12-11
Decided by: Jack (surface, do not fail), implemented with the agent.

## Context

The C backend ran no typer at all: its only semantic gate was the
validator, and an expression-level type error the validator does not
catch emitted with no word. ADR 0003 closed the same gap on JS by
rendering the typer's findings and keeping the exit code 0, because
the JS corpus carries ERRORs the backend lowers fine. The question
here is whether C, whose contract py and cpp answer with fail-on-ERROR,
should follow that contract or ADR 0003.

The follow-up was measured before deciding (2026-12-11): a temporary
patch ran the typer as a C emit would (`STRICT`, `withFold`,
`target = "c"`, `lowersWith`) and recorded every diagnostic per emit.
The numbers:

- The c-golden corpus: 6 of 11 cases carry ERRORs, 7 in total, and all
  11 pass today: `rules.mutability.field` x4 (field writes that C's
  value semantics lower fine), `types.literal.range`,
  `types.op.mismatch` (on genericstruct) and `types.assign.mismatch`
  once each; the collections case carries `rules.with.fold` NOTE x3
  and `rules.with.fill` WARNING x3. Five cases are clean.
- The in-process C tests: 6 ERRORs and 6 WARNINGs. About half the
  ERRORs sit on refusal tests by design (the typer flags the same
  programs CRefusalTest pins); the rest (`types.name.unknown`,
  `types.mutable.contagion` x2) sit on positive tests that pass today.

The shape is the one ADR 0003 measured: Kira mutability and
nominality strictness the C corpus never adopted, not broken lowerings.
Every one of these programs emits and compiles with the host C compiler
today.

## Decision

1. The C backend runs the typer once per emit, `STRICT`,
   `TyperOptions(withFold = true, target = "c", lowersWith = true)`,
   the options a C build means: C lowers `with` as a statement, so the
   fold and fill hints run, and `@_only` drops what a C build does not
   build.

2. The C CLI path reports the typer's diagnostics and never fails emit
   on them: after a successful `kira --target c`, the CLI renders every
   diagnostic, at every severity, as a `-- Diagnostic Report:` line,
   then a one-line count summary; the exit code stays 0. The generator
   exposes `typerFindings()` for this, read after `generate()` returns.

3. The refusal contract is unchanged: a construct the C backend cannot
   lower still raises `UnsupportedConstruct` and exits 1. What changes
   is only what happens to findings that do not block the lowering.

4. The contract is the JS backend's (ADR 0003) on the C target: one
   consistent surface-does-not-fail rule for the two backends whose
   corpora carry lowerable ERRORs. py and cpp keep fail-on-ERROR.

## Alternatives considered

- Fail on ERROR like py: rejected because 6 of 11 goldens and a few
  positive test programs would newly fail on ERRORs the C compiler
  accepts, dominated by `rules.mutability.field`, which flags field
  writes C's value semantics lower fine.
- Fail on `types.*` codes only: would fail 3 of 11 goldens (basics,
  genericstruct, with) for the same reason, and splits the contract by
  code prefix.
- Keep the backend typer-free: rejected because it leaves the typer's
  findings invisible to C users, which is the gap this ADR closes.

## Consequences

- `kira --target c` reports the typer's diagnostics for the program it
  emits, at every severity, and exits 0. CTyperDiagnosticsTest pins
  both sides: a program with a finding is reported and still emits, and
  a clean program reports nothing.
- Every C emit now runs the typer, so C emits cost a type pass. The
  measurement run showed the goldens and the codegen suite unaffected
  in behavior: the typer's unit-side effects (GeneratedTuples.ensure,
  UnitLink.link) change no C output the corpora pin.
- The C corpus keeps its loose programs. If the project ever adopts
  Kira's mutability and nominal-trait rules on C, this ADR is
  superseded and the corpus is reworked.