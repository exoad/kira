# 0001: The language server answers from one shared typed analysis

Date: 2026-12-11
Decided by: Jack (features and mode), implemented with the agent.

## Context

`kira-lsp` was full-sync plus validator diagnostics. The ask was real editor
intelligence: hover, go-to-definition, completion, and a document outline, on a
language whose spec is the `.ming` rules and the stdlib declarations, built for
Jack and agents only. The compiler already carries a complete typed frontend:
`FrontendService.compileProject` and `KiraTyper.run`, which fills the typed model
(`refs`, `types`, `members`, `calls`, `places`) phase by phase and never throws,
even on a buffer broken mid-edit.

Two design questions had answers to pin down: which analysis each request runs,
and how broken buffers behave.

## Decision

1. One shared typed analysis snapshot per workspace. `KiraLanguageServer` caches
   one `LspSnapshot` (the `FrontendResult` plus the `TypedProgram` the typer built
   from it) per project root. The debounced diagnose pass computes it with
   `force = true`; hover, definition, completion and the outline read the cache
   and never compile. A request that beats the first debounce computes one on
   demand. `putDocument` / `removeDocument` invalidate the cache.

2. The typer runs in `TyperMode.STRICT`, the same mode as the CLI's
   `--dump-typed`. Errors stay errors. Because the typer's model fills phase by
   phase and it never throws, a buffer broken mid-edit still types everything
   before the break, so every feature degrades instead of going dark.

3. Diagnostics are the validator's findings plus the typer's, deduplicated on
   (file, start, message), unlocatable findings dropped, tag = the diagnostic
   code. This brings the rule-pass diagnostics (`rules.*`, `types.*`) into the
   editor for the first time; that is an intended behavior change.

4. Typer options mirror `Dumps.kt`: `TyperOptions(freestanding, headerOnly,
   namespaces)` from the project's `cpp` block, no `withFold`, no `target`.

5. Completion scope: after a dot, the receiver's members (ancestors' methods
   included, own members first); anywhere else, the enclosing function's
   parameters and locals, the module's own pub names, every import's pub names,
   the stdlib's ambient pub names, and the reserved keywords last. Everything is
   filtered by the word already typed. The enclosing-function choice is a
   position heuristic: a wrong guess costs over-completion, never a wrong name.

6. Method calls resolve through `TypedModel.calls` keyed by the
   `FunctionCallExpr`, not through `TypedModel.members`, which carries only
   fields and module members; the typer never writes `MemberRef.Method`.

## Alternatives considered

- Per-request compilation for every feature: simpler to wire, but every hover
  re-parses and re-types the whole project; rejected because the typed frontend
  is heavy and the editor fires requests in bursts.
- `TyperMode.LENIENT` for editor diagnostics: downgrades errors to warnings and
  hides real mistakes from Jack and agents; rejected in favor of STRICT plus
  the typer's graceful degradation.
- Diagnostics from the validator only (status quo): leaves `rules.*` and
  `types.*` out of the editor, which is most of the language's real checks;
  rejected.
- Workspace-wide symbol search and rename in the same pass: deferred; the
  snapshot design does not block them, but each needs its own index work.

## Consequences

- The editor now shows rule-pass diagnostics; existing `.kira` projects will
  surface new squiggles on first open. Intended.
- The snapshot is immutable once cached, so requests are lock-free reads; the
  cost of an edit is one full re-analysis behind the debounce, as before.
- Features answer `null` (no suggestion) rather than raising on any failure, so
  a broken project degrades to no hover, never a dead server.
- Out of scope by decision: rename, workspace-wide symbol search, formatting,
  incremental compilation, snippets.