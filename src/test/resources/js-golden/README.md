# JS golden corpus

Each case is a directory with:

- `project.kira` (the project the CLI is run on)
- `src/**/*.kira` (its sources)
- `expected.txt` (the program's exact stdout)

`net.exoad.kira.jsgolden.JSGoldenRunTest` runs `kira --target js` on the case, runs the emitted
JavaScript with Node (`NODE`, else node/nodejs on `PATH`), and diffs stdout. A host without Node
skips the corpus loudly; `KIRA_REQUIRE_TOOLCHAINS=1` makes that a failure. Directories starting
with `_` are ignored.

The cases cover the JS syntax slice end to end: interpolation, `this`, char literals, member
stores, `initially`, named construction, omitted defaults, stored ranges and `in`, statement
`with`, static asserts, generic classes and free functions (type arguments erased), generic
value structs with `initially`, and value structs with copies at declarations, assignments, call
arguments and returns, including structs nested several levels deep and structs held in
`Arr`, `List`, `Map`, `Set`, `Stack`, `Queue`, `Deque`, `Maybe`, `Result` and tuples, plus
named tuple construction (including generated `T7` and `T11`, and tuple elements that are themselves
named tuples), struct equality (recursively, and
over an `Arr` or a `List` field) and tuple equality.
