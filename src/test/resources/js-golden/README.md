# JS golden corpus

Each case is a directory with:

- `project.kira` (the project the CLI is run on)
- `src/**/*.kira` (its sources)
- `expected.txt` (the program's exact stdout)

`net.exoad.kira.jsgolden.JSGoldenRunTest` runs `kira --target js` on the case, runs the emitted
JavaScript with Node (`NODE`, else node/nodejs on `PATH`), and diffs stdout. A host without Node
skips the corpus loudly; `KIRA_REQUIRE_TOOLCHAINS=1` makes that a failure. Directories starting
with `_` are ignored.
