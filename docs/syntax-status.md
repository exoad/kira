# Syntax status by target

Measured 2026-12-07 with probe programs compiled on each target (`kira --target X`).
OK means it compiled. REFUSED means the backend stopped with an unsupported-construct
diagnostic. ERROR means a type or rule error, which is the intended result for that program.
The C rows for a ternary value, `this`, a char literal, a member store, a static assert,
interpolation, named construction, `initially`, a statement `with`, a stored range and an
omitted default argument are from the C backend's later work on those forms and its
`c-golden` corpus.

| construct | c | cpp | js | py |
|---|---|---|---|---|
| ternary `c ? a : b` as a value | OK | OK | REFUSED | OK |
| `if` as a value, statement branches | REFUSED | OK | REFUSED | OK |
| `if` as a value, single-expression arms | ERROR (use `?:`) | ERROR | ERROR | ERROR |
| lambda literal `() Int32 { 2 }` | REFUSED | OK | REFUSED | OK |
| struct declaration `P: Struct` | OK (non-generic) | OK | REFUSED | OK |
| member assignment `p.x = 3` | OK | OK | REFUSED | OK |
| `this` | OK | OK | REFUSED | OK |
| char literal `'a'` | OK | OK | REFUSED | OK |
| interpolated string `"${n}"` | OK | OK | REFUSED | OK |
| `with` builder | OK (statement) | REFUSED | REFUSED | OK |
| named construction `P { x = 7 }` | OK | OK | REFUSED | OK |
| `initially` block | OK | OK | REFUSED | OK |
| range value `r: Range<Int32> { 2..5 }` | OK | OK | REFUSED | OK |
| call omitting a default-valued parameter | OK | OK | REFUSED | OK |
| `try` as a value | REFUSED | REFUSED | REFUSED | OK |
| `@_static_assert` | OK | OK | REFUSED | OK |
| trait declaration | OK | OK | OK | REFUSED |
| `Maybe`, `List`, `Map`, `Float64`, `for` range, `break` | OK | OK | OK | OK |

## Gaps

- C refuses a lambda literal, a `try` used as a value, a conformance test (`x == T`), a
  const type argument, a call-site `mut` argument, the `@_set`/`@_map` builders, and a
  `with` used as a value. A C `struct` is supported when it is non-generic, implements no
  trait, and holds only scalar or `Str` fields (a class- or container-typed field would be
  a value copy sharing its storage); a generic struct is refused. A C `Range` stores 64-bit
  integer ends, so a floating-point range value is refused rather than truncated.
- The JS backend refuses the forms C has since taken on: a ternary value, `this`, a char
  literal, a member store, a static assert, interpolation, named construction, `initially`,
  `with`, a stored range and an omitted default argument. C is the target that matters for
  the Pico, so the forms still refused on C are its work list.
- `with` lowers only on py, on C in statement position, and at module level on cpp. A `with`
  inside a function is refused by cpp.
- `try` as a value lowers only on py.
- Traits do not lower on py.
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
