# 0004: C function values lower as per-signature function-pointer typedefs

Date: 2026-12-11
Decided by: the agent, per the survey's C Fx item; the lowering follows
the C language's own function-pointer semantics.

## Context

The C backend emitted the bare name `Fx` for an `Fx<P, R>` value:
`resolveKiraTypeName` drops the type arguments of a base that is not a
generic template, and no C header defines `Fx`, so no C program could
compile an Fx parameter or result. A call on a call (`f(1)(2)`) then
dropped its inner call: `functionLikeName` answers `_anon` for any
callee that is not an identifier, the same mechanism JS carried until
its chained-call fix. C has no typer and runs none, so the typed model's
FN_VALUE resolution is not available; the lowering must work from the
AST alone.

## Decision

1. An `Fx<P, R>` value is a C function pointer. Every signature the emit
   reaches gets one `typedef` (`resolveKiraTypeName` registers it while
   resolving the type), emitted ahead of the program's own code and
   after the includes. The typedef name is deterministic from the
   resolved signature, so one signature shares one typedef and the
   output stays stable.

2. The typedef, not the bare `R (*)(P)` form, is what every position
   uses: a parameter, a local and a return type all take the typedef
   name, where a bare function-pointer type would need the declarator
   rewritten around the declared name.

3. A call on a call emits the inner call as the callee, parenthesized,
   then its arguments. C's own grammar makes that a call through the
   pointer. A named argument on a chained call is refused: an Fx value's
   parameters have no names to bind to. A call on a non-function is not
   the backend's to judge: C has no typer, so the emitted C fails at the
   C compiler, loudly, never as the old silent `_anon`.

4. A bare name that is a user function of the caller's scope emits that
   function's C name even when a libc symbol of the same spelling exists
   (`floor` becomes `floor_user`): passing it as an Fx value must reach
   the program's function, not libc's. The call path already resolved a
   name this way.

## Alternatives considered

- `std::function`: C++ only; the C target has no C++ runtime.
- GCC nested functions: a GNU extension; the target builds on clang,
  gcc and msvc, and msvc has no nested functions.
- A closure struct (context plus thunk) per lambda: the full closure
  machinery C lacks. It is what lambda literals would need, and they
  stay refused.
- Typedefs only at parameter positions: a local or a return type would
  still need the bare form's declarator surgery at every site.

## Consequences

- C programs pass a named function as an Fx value, store one in a local,
  return one, and chain a call on a call's result. CFunctionValueTest
  pins four runs, the loud rejection of a call on a non-function, the
  named-argument refusal, and the parse layer's ownership of the removed
  `mut`.
- C still refuses a lambda literal: an Fx value can only come from a
  named function or a call's result. Closures are the next step if
  lambdas are ever wanted on C.
- A call on a non-function is a C compile error, not a Kira diagnostic:
  without a typer the backend cannot prove the callee is not an Fx. If C
  ever runs the typer, this could become a Kira-level refusal.
- A `mut` parameter stays the parse layer's refusal: `mut` was removed
  from the language, and a type argument list that writes it is a parse
  error before any backend sees it.