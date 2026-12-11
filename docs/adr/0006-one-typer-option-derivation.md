# 0006: One derivation of the typer options, shared by every frontend entry

Date: 2026-12-11
Decided by: Jack (align option derivation), implemented with the agent.

## Context

The typer is invoked from six places, and each derived its
`TyperOptions` differently:

- The JS backend: `withFold = true`, `target = "js"`, `lowersWith`.
- The py backend: `withFold = true`, `target = "py"`, `lowersWith`.
- The C backend (since ADR 0005): `withFold = true`, `target = "c"`,
  `lowersWith`.
- The cpp backend: the project's `cpp` globs, `withFold = true`,
  `target = "cpp"`, but no `lowersWith`, so the `rules.with.fill`
  hint never fired for a cpp build even though cpp lowers `with`
  (`CppStmtEmitter`, `CppExprEmitter`).
- `--dump-typed` and the language server: the project's `cpp` globs
  only, no `withFold`, no `target`, no `lowersWith`. The editor
  therefore never dropped `@_only` declarations the build would drop,
  and typed the same program differently from the build.
- `ProjectFile.check`: default options, no target at all.

The drift was invisible in practice only because no stdlib module
carries `@_only` today; the moment one does, the editor and the build
disagree about what exists.

## Decision

1. `TyperOptions.forBuild(target, cpp)` in the typer's own file is
   the one derivation: the project's cpp globs, `withFold = true`
   (every backend lowers `with`), the target, and `lowersWith = true`
   (every backend lowers `with`, so the hint is always meaningful).
   A null target keeps every declaration: a pass with no build.

2. Every frontend entry builds its options with it: the four CLI
   backends, `ProjectFile.check` (with the target the project file
   itself names), `--dump-typed`, and the language server (with the
   project's target and cpp settings). The editor and the build now
   type the same program the same way.

3. The fix tools (`WithFix`, `CounterFix`, via `TypedFix.typeSources`)
   keep their own options: they type sources for a rewrite, not for a
   build, and no build target applies to them.

## Alternatives considered

- Full pipeline unification (one shared parse-validate-type object
  the CLI, LSP, tools and tests consume, backends taking the typed
  program instead of re-running the typer): rejected for now. It
  touches every frontend entry and the backends' own typing timing;
  the option drift was the actual defect, and one shared function
  closes it without the refactor.
- Leaving `ProjectFile.check` and the fix tools on defaults: rejected
  for check because a second derivation is the drift this ADR ends;
  accepted for the fix tools, which have no target to derive from.

## Consequences

- `LspAnalysisTest.theEditorTypesWithTheProjectsTarget` pins the
  complete derivation the editor must use, against the fixture
  project's own `project.kira`.
- The cpp backend now reports `rules.with.fill` WARNINGs it never
  reported (it lowers `with`; the flag was simply never set). The
  cpp corpora pin no such program, so no golden moves.
- `--dump-typed` now dumps with the project's target: `@_only`
  declarations outside the target are absent from the dump, as they
  are absent from the build.
- A new frontend entry that needs type options derives them with
  `forBuild`, or records here why it cannot.