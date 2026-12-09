# Generic coverage attack plan

Measured 2026-12-08 against `main` after `78b76eb6`.

Status:

- Phase 1: complete. Generic free calls now resolve their monomorphized return type in print
  formats and interpolation, and generic calls are discovered inside interpolation holes.
- Phase 2: complete. The C and JS `generics` goldens pass.
- Phase 3: complete. C generic value structs monomorphize fields, methods, defaults and
  `initially`; member reads use the receiver's specialization so two instantiations can use
  the same field name at different types.

Goal: make the generic lowering already present on C and JS trustworthy end to end, then extend
generic value structs to C. Python generics and traits are a separate, larger project and stay
out of scope here.

## Why this order

- C monomorphizes generic classes and free functions, but the print and interpolation paths
  cannot see a generic call's specialized return type. A test pins the wrong output.
- C and JS have no run-level golden for generic classes or free functions, so the working paths
  are proven only by emitter shape tests.
- C refused generic structs even though generic classes already specialize. That was the next
  feature after the existing paths are covered.
- JS already supports generic structs with `initially`; C++ support landed in `fbbaf87f` and
  `78b76eb6`. JS has no golden for that combination.

## Phase 1: C generic return type metadata

Problem: a call such as `trace(id<Int64>(7))` is resolved to `id_Int64`, but the print-format
heuristic looks up the unspecialized name `id` and falls back to `%d`. Interpolation has the same
problem in `scalarTypeOf`, so `"${id<Int32>(7)}"` is refused as a hole of unknown type.

Changes:

- Add one helper that returns the C symbol a free call names, including the monomorphized name
  of a call with type arguments.
- Use that helper in the print-format and receiver-type paths.
- Keep the emitter's call naming on the same helper so the two paths cannot drift.
- Replace the pinned test with assertions for `%d`, `%lld`, `%s`, `%g`, and `%d` for `Bool`.
- Add a test for interpolation through a generic free function and a generic class method.

Exit criteria:

- `CodegenGenericTest` passes with the corrected expectations.
- No existing generic emitter shape changes.
- The generated C for `id<Int64>` uses `%lld` with a `long long` cast, and `id<Str>` uses `%s`.

## Phase 2: run-level goldens for existing generics

Add one `generics` case to `src/test/resources/c-golden` and one to
`src/test/resources/js-golden`.

C case:

- A generic class `Box<T>` with a field and method returning `T`.
- A generic free function `id<T>`.
- Instantiate `Box<Int32>` and `Box<Str>`, call `id<Int32>`, `id<Int64>`, and `id<Str>`.
- Print through `trace` and through interpolation.
- Expected output exercises the specialized return types.

JS case:

- The same class and free-function instantiations, since JS erases type arguments.
- A generic `Boxed<T>: Struct` with `initially`, constructed and copied with `with` only if the
  JS syntax slice allows it. Otherwise use a plain generic struct and `initially`.
- Expected output proves construction, method call, and copy behavior.

Exit criteria:

- `CGoldenRunTest` and `JSGoldenRunTest` pass on the host toolchains.
- The corpus READMEs name the new generic coverage.
- The cases fail if type arguments are dropped from a call or a specialization is not selected.

## Phase 3: C generic structs

Before this phase, C refused a generic struct in `KiraCDeclEmitter.struct`, while generic classes
used `genericClassTemplates`, `classSpecializations`, and `specializedName`. The implementation
reuses that machinery rather than adding a second scheme.

Work:

- Collect generic struct templates alongside generic classes.
- Specialize on use sites, including nested type arguments.
- Substitute fields and methods under the active type substitution.
- Emit the value struct body, constructor, defaults and `initially` through the existing struct
  paths.
- Resolve a member read through the receiver's specialization, so two instantiations can share
  a field name at different field types.
- Refuse a specialization that reaches an unsupported field type, as the non-generic path does.

Tests:

- Unit tests for the specialized struct name, field types, and copy behavior.
- A C golden that mirrors the C++ `Boxed<T>` case from `withvalue`.
- A refusal test for a generic struct field the C target cannot hold.

Exit criteria:

- `CRefusalTest` no longer expects a generic struct declaration to be refused.
- The C golden compiles and runs on the host C compiler.
- Existing non-generic struct goldens are unchanged.

## Verification

Run only the checks each phase changes, then the affected corpora:

```sh
./gradlew test --tests "net.exoad.kira.suite.codegen.CodegenGenericTest" --console=plain
./gradlew test --tests "net.exoad.kira.cgolden.CGoldenRunTest" --console=plain
./gradlew test --tests "net.exoad.kira.jsgolden.JSGoldenRunTest" --console=plain
```

Before a final commit, run the touched backend tests and both golden corpora. The full suite is
reserved for a change that alters shared typing or emitter behavior beyond the C backend.

## Out of scope

- Python generic classes, structs, and functions. `PyDeclEmitter` refuses all three and
  `isUserClass` excludes type parameters. This needs a design decision about erasure and
  runtime bounds, not a patch to one emitter.
- Python traits.
- The nested `Arr<Arr<T>>` slot-width gap pinned in `CollectionRuntimeTest`.
- `try` as a value on C, C++, and JS.
