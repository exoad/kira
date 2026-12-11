# 0002: The JS backend lowers lambda literals from the typed model, as capture-aware IIFE factories

Date: 2026-12-11
Decided by: Jack (capture-aware copies), implemented with the agent.

## Context

The JS backend was the last of the four to lack lambda literals: a `LambdaExpr`
reached the base visitor and threw "lambda expression is not supported by the JS
backend". The other backends already lower them: cpp emits a closure with an
explicit capture list (`CppClosureEmitter`, C++'s `[k]`, `[c_k = k]`, `[*this]`),
and py emits a D74 factory (`PyExprEmitter.lambda`).

A lambda lowers from facts only the typer records. `TypedModel.captures` holds, for
each lambda, the ordered list of `Capture`s its body reads: `Capture.Value` (an
enclosing local or parameter), `Capture.Field` (a struct or class field read through
the implicit receiver), and `Capture.This` (the receiver itself). `TypedModel.types`
holds the lambda's `KType.Fn`. The JS backend had never run the typer, so none of
this was available at emit time. Captures are by value and immutable (design 2.1):
a capture taken before a later write to the same name must see the old value.

## Decision

1. The JS backend runs the typer once per emit, at the top of
   `KiraJSCodeGenerator.buildTranslationUnit`:
   `KiraTyper.run(unit, TyperMode.STRICT, TyperOptions(withFold = true, target = "js",
   lowersWith = true))`, the py backend's exact shape with the target changed. The
   result is held in `typedProgram` and reset in `clean()`. `KiraTyper.run` is
   idempotent over the unit (it rebuilds a fresh `TypedProgram` and `ensure`s the
   generated tuples itself), so the CLI's own analysis pass and this one do not
   interfere. The typer's diagnostics are not surfaced on JS yet; that is a follow-up,
   not part of this decision.

2. A capture-free lambda lowers to a plain block-bodied arrow, `(a, b) => { ... }`.
   A capturing lambda lowers to an inline IIFE factory of its captures,
   `((__kira_capN) => (params) => { body })(valueExprs)`, so each closure holds the
   copies C++'s capture list and py's D74 factory hold. The decision between the two
   shapes is whether any new capture parameters exist.

3. Captures are by value. `Capture.Value` becomes `kira_value_copy(<enclosing name>)`
   (the prelude helper passes scalars and class handles through and copies structs,
   arrays, `Maybe` and `Result`). `Capture.Field` becomes
   `kira_value_copy(<this>.<field>)`. `Capture.This` copies a struct receiver
   (`kira_value_copy(this)`, because a JS value struct is a class with a generated
   `__kira_copy`) and shares a class receiver (plain `this`).

4. Reuse, for nested lambdas: a capture already bound in an enclosing frame is reused
   as-is, so an inner factory references the outer capture parameters lexically and
   only genuinely new captures get parameters and values. A lambda nested in one that
   captured the receiver reuses that receiver's copy.

5. Name resolution inside a lambda consults a capture-frame stack first: a captured
   name shadows any same-named field or local, `this` resolves to the captured
   receiver's copy, and a bare method call inside the lambda is a call on that copy.

6. Convergence, as everywhere else: an unprovable lowering is refused with a
   diagnostic, never emitted. A lambda whose type the typer did not resolve (not a
   `KType.Fn`), a lambda without its captures, a capture that is neither a local nor a
   parameter, and a lambda with no typed program each raise `UnsupportedConstruct`.
   The plain-C backend (`KiraCCodeGenerator`, distinct from the C++ backend) still
   refuses lambdas, and that refusal stays pinned.

## Alternatives considered

- Capturing by reference, which a JavaScript closure does naturally: rejected because
  Kira captures are by value and immutable, so a closure must hold a copy of a struct
  or array taken before a later in-place write, exactly as C++'s `[k]` and py's D74
  factory do.
- Running the typer only when a program contains a lambda: rejected because the
  capture list is produced by the same full typing pass that types everything else,
  and the py and cpp backends already run it unconditionally; a scan-first shortcut
  would duplicate the pass's work and its entry point.
- Surfacing the typer's diagnostics on JS in the same change: deferred. The backend
  reads only `types` and `captures`; surfacing the full diagnostic stream is a
  separate step, and refusing a bad lambda at its own node keeps this change safe.
- Emitting captures as fields of a generated object rather than IIFE parameters:
  rejected because the IIFE factory is the shape py and cpp already converge on, and
  keeping one shape across backends is the point of the parity work.

## Consequences

- The JS backend now types every program it emits. The cost is one typer pass per
  emit, as py and cpp already pay; the benefit is that lambda lowers from the same
  facts the other backends use.
- A struct captured by a lambda is copied at the capture, so a later write to it is
  invisible to the closure; a class captured is shared. This matches C++'s value
  struct copies and shared_ptr class copies, and py's object semantics.
- Typer diagnostics (including `types.lambda.*`) are still not surfaced on JS; a
  hint-mismatched lambda surfaces as the backend's own refusal at its node. Surfacing
  them is a follow-up.
- The C backend's lambda refusal is unchanged and remains pinned by the parser suite,
  so the parity gain is JS-only.