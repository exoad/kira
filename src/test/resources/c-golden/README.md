# C golden corpus

Each case is a directory with:

- `project.kira` (the project the CLI is run on)
- `src/**/*.kira` (its sources)
- `expected.txt` (the program's exact stdout)

`net.exoad.kira.cgolden.CGoldenRunTest` runs `kira --target c` on the case, builds the emitted
C with the host compiler (`CC`, else clang/cc/gcc on `PATH`) as C17, runs it, and diffs stdout.
A host without a C compiler skips the corpus loudly; `KIRA_REQUIRE_TOOLCHAINS=1` makes that a
failure. Directories starting with `_` are ignored.

The corpus is the C target's end-to-end proof: every case also pins a form the C emitter lowers
(interpolation, named construction, `initially`, statement `with`, ranges, default arguments,
non-generic value structs, and monomorphized generic classes, value structs and free
functions).
