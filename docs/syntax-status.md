# Syntax status by target

Measured 2026-12-07 with probe programs compiled on each target (`kira --target X`).
OK means it compiled. REFUSED means the backend stopped with an unsupported-construct
diagnostic. ERROR means a type or rule error, which is the intended result for that program.
The C and JS rows for a ternary value, `this`, a char literal, a member store, a static
assert, interpolation, named construction, `initially`, a statement `with`, a stored range,
an omitted default argument, an `if` value with statement branches and a lambda literal
are from the two backends' later work on those forms and their `c-golden` and `js-golden` corpora.

| construct | c | cpp | js | py |
|---|---|---|---|---|
| ternary `c ? a : b` as a value | OK | OK | OK | OK |
| `if` as a value, statement branches | REFUSED | OK | OK | OK |
| `if` as a value, single-expression arms | ERROR (use `?:`) | ERROR | ERROR | ERROR |
| lambda literal `() Int32 { 2 }` | REFUSED | OK | OK | OK |
| struct declaration `P: Struct` | OK (generic monomorphized) | OK | OK | OK |
| member assignment `p.x = 3` | OK | OK | OK | OK |
| `this` | OK | OK | OK | OK |
| char literal `'a'` | OK | OK | OK | OK |
| interpolated string `"${n}"` | OK | OK | OK | OK |
| `with` builder | OK (statement) | OK | OK (statement) | OK |
| named construction `P { x = 7 }` | OK | OK | OK | OK |
| `initially` block | OK | OK | OK | OK |
| range value `r: Range<Int32> { 2..5 }` | OK | OK | OK | OK |
| call omitting a default-valued parameter | OK | OK | OK | OK |
| `try` as a value | REFUSED | REFUSED | REFUSED | OK |
| `@_static_assert` | OK | OK | OK | OK |
| trait declaration | OK | OK | OK | REFUSED |
| `Maybe`, `List`, `Map`, `Float64`, `for` range, `break` | OK | OK | OK | OK |

## Gaps

- C refuses a lambda literal, a `try` used as a value, a conformance test (`x == T`), a
  const type argument, a call-site `mut` argument, the `@_set`/`@_map` builders, and a
  `with` used as a value. A C `struct` is supported when it implements no trait and holds
  only scalar or `Str` fields (a class- or container-typed field would be a value copy
  sharing its storage); a generic struct is monomorphized at each use, and every
  specialization is held to the same field rule. A C `Range` stores 64-bit integer ends, so
  a floating-point range value is refused rather than truncated. An `Fx` value is a C
  function pointer: every signature it reaches emits one typedef, used in every position,
  and a call on a call (`f(1)(2)`) emits the inner call as the callee, so a function value
  flows through arguments, locals and results. C now runs the typer and reports its
  findings after a successful emit without failing it (ADR 0005); a call on a
  non-function is the C compiler's to reject, loudly, never the old silent `_anon`, and a
  named argument on a chained call is refused: an Fx value's parameters have no names.
- The JS backend now lowers the same modern syntax slice as cpp and py: a ternary value,
  `this`, a char literal, a member store, a static assert, interpolation, named
  construction, `initially`, a statement `with`, a stored range, an omitted default
  argument, an `if` value with statement branches and a lambda literal, the last two of
  which C still refuses. An `if` value lowers as an arrow IIFE, the C++
  backend's shape: each branch runs its statements and returns its value, and a `return`,
  `break` or `continue` the IIFE would swallow is refused. A lambda literal lowers from the
  typed model's capture list: a capture-free one is a plain arrow, and a capturing one an
  inline IIFE factory of its captures, the C++ backend's explicit capture list and py's D74
  factory's shape, so each closure holds the copies taken at the capture of a struct or
  array and shares a class's receiver. A call on a call (`f(1)(2)`) lowers the way py and cpp
  lower it, from the typed model's `FN_VALUE` resolution: the callee expression, then its bound
  arguments; one the typer did not resolve, or whose arguments are not bound positionally, is
  refused. It still refuses a `try` used as a value, a
  conformance test, a const type argument, a call-site `mut` argument, the `@_set`/`@_map`
  builders and a `with` used as a value. A JS value struct lowers to a class with a generated
  copy method; declarations, assignments, call arguments and returns copy the value, a
  nested struct field is copied recursively, and storing a struct in a container, a
  `Maybe`, a `Result` or a tuple copies it and reading it out copies it again, matching
  C++'s value semantics. `==` on a struct compares its fields recursively, a class-typed
  field compares by identity as C++'s shared_ptr and py's objects do, and an `Arr`, a
  `List` and a tuple compare by value too. JS also accepts a struct-typed field that C
  refuses.
- `with` lowers on py and on cpp. On cpp a Mutable receiver is edited in place; any other
  receiver is copied, a struct by C++ copy initialization and a class by a generated clone
  that skips `initially` until the block has run. C and JS lower `with` in statement position
  only.
- `try` as a value lowers only on py.
- Traits do not lower on py.
- py refuses generic classes, generic functions, and generic structs: the declaration emitter
  refuses a generic class or function, and a type parameter is not a type the py target can hold
  in a field. The struct row above covers only a non-generic struct.
- A `with` builder needs every field declared `Mutable`, or the rule error follows.
- The C golden corpus (`src/test/resources/c-golden`) and the JS one (`js-golden`) run the
  emitted program on the host C compiler and Node; a host without either skips them loudly,
  and `KIRA_REQUIRE_TOOLCHAINS=1` turns that skip into a failure.

## Known from the libraries

- An extern enum parameter (for example `gpio_num_t`) cannot be passed from Kira as `Int32`.
- An extern class with a default constructor is built with `T { }` only when it is declared
  `@_constructible @_extern(...) T: Struct`, on cpp only. Kira never copies such an object, so
  it cannot be passed to a function, returned or captured.
- An `@_extern` struct passes by pointer on cpp only, and only for the call. An extern
  parameter `p: Unsafe<T>` takes a `T` value as `const T*`. A method marked
  `@_extern(c = "f")` calls the C function `f` with the receiver's address first: `T*` when the
  method is `@_mutates` (the binding must be Mutable), else `const T*`.
- An `@_extern` struct that declares fields is built with `T { field = v }`. Its
  `Unsafe<T>` field takes only a module-level constant `Arr`. A C field whose name has an
  underscore cannot be declared, so leave it out when the struct's size still matches; it
  starts at zero.
- `mut` out-parameters of scalars on externs are not usable from the binding side.
- `on` is a reserved word. A py field named `bytes` is refused.
- `Maybe.value` on a null value stops the program at run time. Reading it without checking
  first is warned about as `types.maybe.unchecked-value`.

## Tests

- `./gradlew test` runs the whole suite, including the `c-golden` and `js-golden` corpora
  when a host C compiler and Node are present. `./gradlew checkStages` checks that every
  test class sits in exactly one CI stage.
