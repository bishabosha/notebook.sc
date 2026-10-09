# notebook.sc

An interactive computing workspace for the browser, built on Scala 3.8.4 with Mill.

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
                       compiler-backed lint / completions / hover;
                       hosts frontend plugins (see "Plugins")
plugin-api  Scala.js   facades a frontend plugin compiles against
                       (io.github.bishabosha::notebook-plugin-api)
```

## Run

Development (Mill wires the kernel classpath and linked UI assets via `forkEnv`):

```
./mill server.run [--port 8080] [--file demo/demo.notebook.sc]
```

Standalone (one self-contained jar — server, kernel, and UI resources; the kernel
subprocess is spawned from the jar itself):

```
./mill dist.assembly
java -jar out/dist/assembly.dest/out.jar [--port 8080] [--file my.notebook.sc]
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

## Plugins

Custom displays and widgets written as **separately linked Scala.js ES
modules** (e.g. Laminar) and loaded into a running notebook. Design and
reasoning: `TODO.md` §8 (tiers 0 + 2 shipped).

**Serving.** `./mill server.run ... --plugins <dir>` (or `NOTEBOOK_PLUGINS`):
each subdirectory of `<dir>` is a plugin id holding a linked `main.js` (plus any
sibling files), served at `/plugins/<id>/<file>` with `Cache-Control: no-store`
and read fresh per request — relink while the server runs, then refresh the
browser. Ids match `[a-z0-9][a-z0-9_-]{0,63}`; hidden files, `..` and
anything resolving outside `<dir>/<id>` are 404s. Symlinking an id to a build
output directory is fine.

**Kinds.** A renderer is addressed as `"<pluginId>/<name>"`: the id picks the
bundle (`/plugins/<id>/main.js`), the name is passed in `ctx.name` so one bundle
can serve several kinds.

**From a cell** (`notebook.kernel`):

```scala
// display: payload is JSON; fallback renders wherever the plugin is unavailable
Display.extension("potions/swatch", """{"r":40,"g":160,"b":90}""")      // fallback = the JSON
Display.extension("potions/swatch", json, fallback = someValue)         // any value as fallback
Display.extensionOf("potions/swatch", potion)                           // via JsonValueCodec; fallback = potion

// widget: a managed cell exporting `val mix: Rgb` to the cells below
case class Rgb(r: Int, g: Int, b: Int) derives ConfiguredJsonValueCodec  // jsoniter-scala
val mixH = Widgets.custom[Rgb]("mix", "potions/mixer", configJson, Rgb(180, 40, 120))
```

The widget value is JSON stored in the managed cell's source
(`val mix: Rgb = notebook.kernel.Widgets.fromJson[Rgb]("…")`), so the codec must
be resolvable there — a `derives` clause or a given in that cell or above. Kinds,
payloads, configs and values must be well-formed JSON (checked on both sides).
The UI never fails on a plugin: an unknown kind, failed import, or throwing
`mount`/`update` shows a red status line plus the fallback (for widgets: a raw
JSON editor).

**The JS contract** (version 1) — the module exports one function:

```
mount(container: Element, payload: string, ctx) -> { update(payload: string), unmount() }

ctx = { apiVersion: 1, kind, pluginId, name, mode: "display" | "widget",
        theme: { dark: boolean },
        widgets: null | {                       // widget mode only
          name,                                 // the exported binding
          value(): string,                      // current JSON value
          set(json: string): void,              // write; coalesced latest-wins
          onChange(cb: (json) => void): () => void  // external changes; returns unsubscribe
        } }
```

`payload` is the extension payload (display) or the config (widget); `update`
receives new payloads (the host keeps one instance per inspector slot / widget
cell and calls `update` rather than remounting), `unmount` runs when the view
goes away. `onChange` does not echo the plugin's own recent writes.

**The Scala side** — `./mill plugin-api.publishLocal` publishes
`io.github.bishabosha::notebook-plugin-api::0.1.0` (Scala.js, built on Scala 3.3
/ Scala.js 1.16, depends on Laminar 17.2.1). A plugin is a scala-cli project:

```scala
//> using scala 3.8.4
//> using platform scala-js
//> using jsModuleKind es
//> using dep com.raquo::laminar::17.2.1
//> using dep io.github.bishabosha::notebook-plugin-api::0.1.0

import com.raquo.laminar.api.L.*
import notebook.plugin.*

object Main extends LaminarPlugin:              // or NotebookPlugin: def mount(container, payload, ctx): PluginHandle
  def view(payload: Signal[String], ctx: PluginContext): HtmlElement =
    div(child.text <-- payload)
```

The object must be the program's main class: its inherited `main` registers it
at module init, and the API artifact exports the module's `mount`. Widget
helpers: `ctx.widgetOpt: Option[WidgetBridge]`, `bridge.signal: Signal[String]`
(value + external changes), `bridge.set(json)`. Link straight into the plugin
directory (`--js-mode release` roughly halves it: ~730KB → ~410KB, ~64KB gzipped):

```
scala-cli --power package demo/plugins-src/potions -o demo/plugins/potions/main.js -f
```

**Demo.** `demo/plugins-src/potions` (one bundle, kinds `potions/mixer` — three
sliders → a colour emitted as `{"r","g","b"}` — and `potions/swatch`):

```
./mill plugin-api.publishLocal
scala-cli --power package demo/plugins-src/potions -o demo/plugins/potions/main.js -f
./mill server.run --file demo/plugins.notebook.sc --plugins demo/plugins
```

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
  Cells compile with `-experimental` (dataframe-nt and the kernel's own classes
  require it), and the presentation compiler matches.
- `dataframe-nt` is on the kernel classpath (rendered via its own pretty-printer;
  first-class `Table` extraction pending public column accessors).
- WebSocket push for cell states (netty-sync supports WS via Ox) is stubbed out in
  favour of full-state responses for now.
- The kernel is one JVM per server; per-workspace kernels and hot dependency reload
  are straightforward extensions of `KernelClient`.

## License

Apache License 2.0 (see `LICENSE` and `NOTICE`). The vendored `dataframe/`
module is Apache-2.0 like its upstream; the vendored JavaScript bundles in
`ui/vendor/` contain third-party code under MIT, BSD-3-Clause and ISC
licenses — notices in `ui/vendor/THIRD-PARTY-NOTICES.md`.
