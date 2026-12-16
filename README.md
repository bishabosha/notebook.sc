# notebook.sc

[![Maven Central](https://img.shields.io/maven-central/v/io.github.bishabosha/notebook-cli_3)](https://central.sonatype.com/artifact/io.github.bishabosha/notebook-cli_3)

An interactive computing workspace for the browser, built on Scala 3.9.0 with Mill.

Cells contain Scala code or text. Together they form a **dependency DAG**: evaluating a
cell re-evaluates its transitive dependents (and lazily evaluates missing upstream cells
first). The same workspace renders as a linear **notebook** or as a **node canvas** —
the engine is layout-agnostic, so other frontends (e.g. VS Code notebooks) can drive it.

## Modules

```
core    cross JVM/JS   workspace model, DAG + invalidation, content hashing,
                       using-directive parsing, display-value schema (incl. tabular),
                       tapir endpoint definitions, jsoniter wire codecs,
                       scala-object-notation file format
kernel  JVM subprocess embeds the Scala 3 compiler; wraps each cell in a
                       STABLE object (`Cell_<id>`), injects upstream cells into
                       each compile as REPL-style context root-imports (bindings,
                       givens and user imports all propagate, position-scoped),
                       collects DAG edges from the typed trees, skips recompiles
                       when the upstream API hashes are unchanged, reflects
                       bindings for inspection, renders values to the display
                       schema, captures stdout; JSON-RPC over stdio
server  JVM            tapir + netty-sync (Loom); kernel supervisor; coursier
                       resolution of `//> using dep` directives;
                       scala3-presentation-compiler for completions/hover;
                       workspace file store + sidecar output cache
ui      Scala.js       Laminar app: notebook layout, draggable node-graph layout,
                       value/table visualiser; code cells use CodeMirror 6
                       (vendored bundle, ui/vendor) with Scala highlighting and
                       compiler-backed lint / completions / hover
```

## Run

Development (Mill wires the kernel classpath and linked UI assets via `forkEnv`):

```
./mill server.run [--port 8080] [--file demo/demo.notebook.sc]
```

Standalone (one self-contained jar — server, kernel, and UI resources; needs
Java 21 or later):

```
./mill dist.assembly
java -jar out/dist/assembly.dest/out.jar [--port 8080] [--file my.notebook.sc]
```

Released (from 0.1.0, on Maven Central) — no checkout is needed, only
[coursier](https://get-coursier.io) and Java 21 or later:

```
cs launch io.github.bishabosha:notebook-cli_3:latest.release -- --file my.worksheet.sc
```

(`latest.release` picks the newest release; put a version number there to pin one.)

or install a `notebook` command:

```
cs install --channel https://raw.githubusercontent.com/bishabosha/notebook.sc/main/channel.json notebook
notebook --file my.worksheet.sc
```

then open http://localhost:8080. `NOTEBOOK_KERNEL_CLASSPATH` / `NOTEBOOK_UI_ASSETS` /
`NOTEBOOK_UI_VENDOR` remain available as overrides but are not required.

### BSP mode: attach to a project

```
java -jar notebook.jar --bsp /path/to/project [--module core.jvm] [--bsp-server mill-bsp]
```

Discovers the project's build server via its `.bsp/*.json` connection files (run your
build tool's BSP setup first, e.g. `./mill mill.bsp.BSP/install`), lists the Scala
build targets (interactive prompt, or pick with `--module`), compiles the selected one
over BSP, and starts the workspace with that module's full classpath — cells can
import and run the project's own code, with completions/hover/diagnostics aware of it.
The module classpath persists across `//> using` toolchain reloads.

- **Ctrl/Cmd+Enter** run cell · completions as you type (and after `.`) · hover for
  signatures · error squiggles appear ~0.6s after you stop typing
- `run` on a cell evaluates it and cascades through the DAG
- `save` exports the workspace and caches outputs

Editor features are cross-cell aware: the presentation-compiler probe inlines
the sources of upstream cells, so `points.` completes with the real
`Vector[Point]` API even when `points` is defined in another cell. At eval time
the kernel injects upstream cells into the compile as context-level root
imports (the Scala 3 REPL's mechanism), so all definitions travel: classes,
objects, enums, defs, type aliases, givens (found by implicit search across
cells, no naming needed) and the cells' own `import` statements, each visible
only to cells below. Names that resolve into another cell are collected from
the typed trees and recorded as DAG edges, so editing the defining cell re-evaluates
its users.
Diagnostics come from a typer-only run of the real compiler frontend (the Scala 3
presentation compiler's `didChange` does not report diagnostics), so squiggles
match `./mill`-grade errors exactly.

## Workspace format

A workspace exports to a `<name>.notebook.sc` file whose entire contents are one
[scala-object-notation](https://github.com/bishabosha/scala-object-notation)
expression (no binding, no package) — diffable,
parseable, and it records the DAG. Cell outputs are cached in a sidecar
`<file>.cache/` directory keyed by content hash (cell source + transitive dependency
hashes), so reopening a workspace shows cached results without a kernel, and any
upstream edit invalidates the downstream chain.

## Dependencies, Scala version, and options in cells

Declare scala-cli style directives in a code cell:

```scala
//> using dep org.typelevel::cats-core:2.12.0
//> using scala nightly              // or an exact version, e.g. 3.9.0-RC1-bin-...-NIGHTLY
//> using options -Werror -language:experimental.dedentedStringLiterals
```

`using scala` swaps the whole toolchain live: the server resolves that version's
`scala3-compiler` and `scala3-presentation-compiler` with Coursier and runs them in
isolated classloaders (sharing only the stable `dotty.tools.dotc.interfaces` /
`scala.meta.pc` Java APIs — the Metals technique), so evaluation, completions, hover
and diagnostics all speak the chosen version, nightlies included. `using options`
flags flow to cell compilation, the presentation compiler and diagnostics alike.
Trade-offs under a custom version: binding types fall back to erased signatures and
cross-cell exports to parser-level names (our TASTy inspector can't read foreign
TASTy), and cells *run* against the kernel's own stdlib — new-in-nightly language
features work; brand-new stdlib APIs may not exist at runtime.

The server resolves them with Coursier and feeds both the kernel and the presentation
compiler. Directive lines are syntax-highlighted, coordinates complete from the real
package index as you type (orgs → artifacts → versions; `::` elides the Scala-version
suffix, platform variants appear as `_sjs1`/`_native` entries, and a single `:` reaches
raw suffixed artifacts), and a pinned release older than the newest available gets a
scala-cli-style warning squiggle. Dependency changes apply live: whenever a cell edit changes the workspace's
directive set, the server re-resolves, restarts the kernel with the new classpath and
rebuilds the presentation compiler — previously evaluated cells are marked stale, since
the kernel session (like any notebook kernel restart) starts fresh.

## Tests

```
./mill __.test
```

Covers DAG invalidation/topology, hash-chain invalidation, the workspace-format
round-trip, using-directive parsing, and end-to-end kernel evaluation (bindings,
dependency discovery, stable-name re-evaluation, import propagation,
recompile skipping, stdout capture, error diagnostics, tabular rendering).

## Notes / next steps

- Dependency discovery reads the typed trees during the resident compile
  (references that actually resolved into another cell's object); binding
  **types** come from the same in-compile extraction, so they are un-erased
  Scala types. Parser-level scanning remains only as the custom-toolchain
  fallback.
- Value visualisers are resolved at **cell compile time**: the wrapper captures
  `val __display_x = Inspect.of(x)`, an inline `summonFrom` that picks a derived
  `ValueDisplay` for the binding's static type (named tuples render with their labels —
  single values as labelled records, collections as labelled tables, schema available
  even for empty collections) and falls back to the runtime-structural `Render`.
  Cells compile with `-experimental` (Proper Columns and the kernel's own classes
  require it), and the presentation compiler matches.
- [Proper Columns](https://github.com/bishabosha/proper-columns) is on the kernel classpath (rendered via its own pretty-printer;
  first-class `Table` extraction pending public column accessors).
- WebSocket push for cell states (netty-sync supports WS via Ox) is stubbed out in
  favour of full-state responses for now.
- The kernel is one JVM per server; per-workspace kernels and hot dependency reload
  are straightforward extensions of `KernelClient`.

## License

Apache License 2.0 (see `LICENSE` and `NOTICE`). The vendored JavaScript bundles in
`ui/vendor/` contain third-party code under MIT, BSD-3-Clause and ISC
licenses — notices in `ui/vendor/THIRD-PARTY-NOTICES.md`.
