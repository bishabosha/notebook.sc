# CLAUDE.md — notebook.sc workspace

A reactive Scala 3 notebook: typed cells forming a dependency DAG, evaluated by a
resident compiler in a kernel subprocess, served over HTTP+WebSocket to a Laminar
web UI. The initial usecase (see `financial-calculator-usecase.md`):
**Proper Columns (`proper.columns`, formerly dataframe-nt) is the data model, the notebook is the display/execution surface** —
Example - tracking payments accross multiple sources, and analysing trends.
`TODO.md` is the living design log and roadmap — read its "Next up" block and
shipped/open markers before proposing work; designs are recorded there *with
their reasoning* and updated as they ship.

## Build / run / test

- Mill 1.4.1 (`./mill`), Scala 3.9.0. Modules: `core` (cross JVM/JS: model,
  protocol, display ADT) · `api` (the library notebooks
  import, `notebook.api` — reactive vars that are plain values outside the
  kernel; NOT published on its own, it ships inside the app) ·
  `kernel` (compiler + evaluation subprocess) · `server`
  (HTTP/WS, presentation compiler, workspace store) · `ui` (Laminar, ScalaJS) ·
  `dist` (the distributed app — see "Distribution" below).
- Distribution (decided 2026-12-16): ONE thin artifact,
  `io.github.bishabosha:notebook-cli_3` (module `dist`, ~3.4MB: core + api +
  kernel + server classes and the linked UI), whose POM lists the
  third-party dependencies; version = the git tag. Run with coursier, which
  resolves the dependencies into its shared cache:
  `cs launch io.github.bishabosha:notebook-cli_3:<version> -- --file x.worksheet.sc`
  or `cs install --channel <raw URL of channel.json> notebook`. There is
  deliberately NO GitHub release attachment (Jamie: `cs launch` is enough).
  Pushing a tag `v<version>` runs `.github/workflows/publish.yml` (tests,
  then Maven Central; needs the four `MILL_PGP_*` / `MILL_SONATYPE_*` repo
  secrets). Entry point is `notebook.server.Launcher`, which checks for
  Java 21 before touching any library class (tapir is built for 21, so
  `ServerMain` cannot even load on 17). The server hands its OWN classpath to the kernel
  (`ServerMain.ownClasspathWithKernel`), so the kernel must be on it as a
  plain jar — which is why testing a launcher against `~/.ivy2/local` fails
  (coursier EMBEDS local-file artifacts in the launcher): test against an
  HTTP-served Maven layout (`dist.publishM2Local --m2RepoPath`,
  `python3 -m http.server`) and pass `--no-default` to `cs bootstrap`.
  Released from 0.1.0 (2026-12-16, tag `v0.1.0` on the merge commit of PR
  #1): the workflow published it, Central served it 11 minutes later, and
  both `cs launch` and `cs install` through the channel were run against
  the Central artifact. The README and `channel.json` say `latest.release`,
  so neither needs a bump per release — but a `dist.publishLocal` build in
  `~/.ivy2/local` SHADOWS it on this machine (coursier picked a local
  `0.0.0-79-…` over Central's 0.1.0): delete the local build after testing.
  Tag the commit itself — a tag elsewhere publishes a
  `<tag>-<n>-<hash>` version.
  `./mill dist.assembly` still builds a self-contained 76MB jar.
- Run: `./mill server.run [--port 8080] --file <ws>.notebook.sc
  [--cwd <dir>] [--bsp <dir> --bsp-server scala-cli --module <name>]` — `--bsp` compiles a
  scala-cli/Mill project and adds its classpath to cells, e.g. to immediately use the classpath of a project without modifying the build.
  `--file` also takes a plain `<name>.worksheet.sc` (created on save if
  missing), split into cells; saving writes cells back into the script's own
  text, and `--watch run|reload|off` (default `run`) follows outside edits
  (TODO.md, "Worksheet-script notebook format").
- Tests: `./mill kernel.test` / `server.test` / `core.jvm.test`. **Run targets individually** — multi-target invocations can
  report suites as "0 total, 1 ignored" (cached/selective); single-target runs
  show real totals. Core tests live in `core/test/src` (NOT `core/jvm/test/src`
  — the PlatformScalaModule test module never discovers that path).
- Perf harness: `./mill kernel.test.runMain notebook.kernel.Bench`.
- UI rebuild: `./mill ui.fastLinkJS` (served via `NOTEBOOK_UI_ASSETS` forkEnv;
  restart `server.run` to pick it up). Vendored JS (CodeMirror, vega-embed) in
  `ui/vendor/`.
- Only one Mill command runs at a time per workspace — a long-lived
  `server.run` holds the lock and queues everything (check
  `out/mill-active.json` when a build hangs; NEVER kill the user's process).

## The evaluation model (rewritten 2026-08-22/23 — "symbol-level incremental engine")

Full design + rationale in `TODO.md` ("Symbol-level incremental engine").
Essentials:

- Each cell compiles as a **stable `object Cell_<id>`** (no generation suffix)
  through the resident compiler (`ResidentScalac`; one Compiler, ONE thread,
  `NoReporter` on the base context — constraints are listed at the bottom of
  TODO.md and are load-bearing).
- **Bindings and top-level imports propagate REPL-style at the compiler-context
  level** (root-import layers folded in worksheet position order; givens cross
  cells via implicit search; imports harvested post-typer as source text and
  re-typed at injection). No textual `import Cell_X.{...}` splicing.
- **Notebook-order scoping**: a binding/import is visible only to cells BELOW
  its definer. `Eval` carries the visible-above cell set; nearest-above wins
  in the kernel — but the SERVER rejects a name defined by two cells
  (`DuplicateNames`, 2026-12-01: the lower definer fails at run time, both
  get an editor error), so shadowing no longer reaches the kernel.
- **Two verdicts per cell per cascade**: re-run (dataflow, the DAG rule) and
  recompile (API-hash driven). A widget tick recompiles zero dependents
  (dependent tick ~1ms; the finance dashboard's currency cascade ~50ms
  end-to-end).
- Member/type extraction rides the compile as a phase
  (`MemberExtraction.scala`); `TastyBindings` is the fallback path. `DepScan`
  survives for parse-level jobs (trailing-expression span, val names).
- The trailing expression is captured as `val __result = ( … )` — a trailing
  **assignment is deliberately not captured** (`(x = 47)` parses as a named
  tuple).
- Kernel ↔ server protocol: JSON-RPC over stdio (`KernelProtocol`). Kernel cwd
  (where cells' relative paths resolve): `--cwd` if given, else the workspace
  file's directory for a SON notebook, or the server's start directory for a
  worksheet script (under `./mill server.run` that is this repo's root).

## State: reactive vars (rewritten 2026-12-01 — "everything is a reactive var")

Design, decisions and how each was reached: TODO.md, "Everything is a
reactive var". There are NO managed cells any more. Essentials:

- **One primitive**, in `notebook.api` (module `api`, depends only on scon; a
  worksheet's `//> using dep io.github.bishabosha::notebook-api:…` is
  treated as kernel-provided, the artifact itself is not published): a `Var[A]`
  declared as a `val` — `reactive(init)`, `slider`, `select`, `text`,
  `button`, `form((a = field.text(), b = field.textArea()))`, `watch(path)`.
  The val's NAME is the var's identity (captured by a macro; not being the
  right-hand side of a val is a compile error). `A` must have a scon
  `ReadWriter` — no fallback, by Jamie's call.
- **Outside the kernel a var is a plain holder of its initial value**, so a
  file using the library is a complete program (`scala-cli` compiles and
  runs it; `updated` is always `None` there).
- **Reads**: `get` (cell re-runs when the value CHANGES), `updated`
  (`Some(value)` during the transaction of a write; cell re-runs on EVERY
  write — this replaced `pressed`/`submitted`), `peek` (neither). A form is
  a `FormVar`, a `Selectable` whose fields read the current state.
- **Two verdicts, two mechanisms** (Jamie): recompile is static (the API
  hash, as for any binding); re-run is DYNAMIC — each evaluation reports
  `varReads` / `varObserves` / `varTouches`, and the server re-runs those
  cells when a var is written.
- **Kernel** (`Vars.scala`) hosts the API: the store is keyed by var name
  and outlives every cell's re-runs, including the declarer's. Re-declaring
  keeps the value while it still fits the control; a changed default moves
  it. `EvalContext.trigger` is `var:<name>` during a write's cascade.
- **Writes are transactions** applied after the writer's cascade; writes
  from code count like any other. A cell writing a var again while its OWN
  write is propagated is a cycle (reported); 64 transactions per run bound
  the rest. Outside writes (browser control, watched path) arrive as
  `KernelRequest.SetVar` in the widgets' wire encoding.
- **Controls are view-only.** `WorkspaceService.withControls` presents each
  control-bearing var to clients as a widget cell `<cell>--<name>` (the
  shape the UI already draws from: `Cell.managedBy`/`widget`, value in a
  one-line source). Those cells exist ONLY in `WorkspaceView`; SetWidget on
  one is `setVar`. `WidgetSpec`/`FieldSpec` survive as the UI's control
  description; `sourceFor`/`parseValue` as that view's value encoding.
- **Persistence**: `<file>.state` (SON, both formats, flushed on save only)
  holds var values, each cell's read set, the controls (so they show before
  anything runs), and a worksheet's edges. A cell's hash folds in the SON of
  every var it read, so readers are output-cached; only a cell whose LAST
  run reacted to a write (`updated` was Some) is not.
- **Input nodes**: `watch(path)` is a `Var[Long]` the server bumps when the
  file/directory changes (`pollWatches`, 500ms).
- Cross-cell writes to a plain `var` compile (imported setter) but are
  detected at TASTy level and surfaced as cell warnings.

## Display pipeline

`DisplayValue` (core) is data, never markup — the ADT philosophy is argued in
TODO.md §1. Cases include `Table` (with `FetchSlice` paging), `Chart`
(Vega-Lite spec JSON; rendered by vendored `ui/vendor/vega.js`, themed in
`ChartView`), `Html` (sandboxed `allow-scripts` iframe escape hatch — sandbox
blocks same-origin, NOT network, so CDN scripts load), `Markup`, atoms/structs.
Producers: `notebook.kernel.Html(page)`, `proper.columns.VegaChart(json)`, and the
`df.plot` bridge (`VegaPlot.scala` in the proper-columns repo:
`df.plot.titled(…).sized(…).line(x = col.a, y = col.b, series = col.c)` —
options chain BEFORE the mark call). Library types are special-cased in
`kernel/Render.scala`; extracting a `notebook-display-api` artifact to retire
that seam is a standing TODO. `ValueDisplay[T]` derivation + `Inspect.of`
handle compile-time display capture.

## Editor tooling (server-side)

`PcService` uses scala3-presentation-compiler directly. Diagnostics run a
typer-only `Driver` compile of a probe (`ProbeContext.assemble` builds it:
inlined above-cell sources by DAG deps + name resolution against other cells'
definitions, plus bare import clauses of non-inlined above cells — works for
never-run cells and half-typed prefixes). `CellScan` mirrors kernel parsing
server-side (refs/defs/imports; parses with `NoReporter` — scan silently).
`LastExpr` must mirror the kernel's trailing-expression rules.

## Persistence

Workspace = one SON expression in `<name>.notebook.sc`
(scala-object-notation, Jamie's library); outputs cached content-hash-keyed in
the `<file>.notebook.sc.cache/` sidecar (gitignored via `*.cache/`). Hashes
chain source + dependency hashes + inherited imports. scon 0.4.3 **rejects
missing fields** — `WorkspaceFormat.parse` carries a legacy-shape fallback;
swap for scon's configured-defaults ReadWriter once a post-0.4.3 release ships.
scon writes `Some(x)` as bare `x`; enum cases render `(Case = null)`.
jsoniter enum payloads on the wire look like `{"type":"Code"}`. jsoniter's
macro **hangs on mutually recursive ADTs** (why `FieldSpec` is a flat enum).

Worksheet scripts (`<name>.worksheet.sc`) are the other workspace format: the
file stays the user's script. `WorksheetScript.layout/render` map cells to
spans of the text (untouched text survives a save byte for byte);
`WorksheetSync.merge` is the cell-level three-way merge between disk and
unsaved notebook edits (notebook's unsaved cells win, everything else follows
the disk); `WorksheetWatcher` polls the file. Structural changes reach clients
as `WsEvent.WorkspaceChanged` (UI re-fetches).

## Demos & verification workflow

`demo/`: `widgets`, `charts`, `dataframes`, `csv-sniffing` (+`statement.csv`,
synthetic), `demo`. Author and verify workspaces **through the
live HTTP API** so outputs are cached and behavior proven:
`/api/cell/add|update|remove`, `/api/run` (sources ride the request),
`/api/widget/set`, `/api/save`, `/api/diagnostics|complete|hover`, WS
`/api/events` (events out, `WsCommand` in). Empty workspace files get seeded
welcome cells — clear them first. For regressions prefer captured baselines +
byte-compare. Gotcha learned twice: a lingering `server.run` on the port
silently serves a STALE kernel classpath — `pkill -f
notebook.server.ServerMain` and check the log for "Address already in use"
before trusting live-run results.

## Sibling repos

- `github.com/bishabosha/proper-columns` (`~/workspace/proper-columns`) — the
  dataframe library, extracted 2026-12-02 from `scalar-2025` (where it was
  dataframe-nt, package `ntdataframe`) and from the vendored `dataframe/`
  module that used to live here. Now an ordinary kernel dependency
  (`V.properColumns` in `build.mill`), Mill 1.4.1, version from its git tag.
  Released to Maven Central from 0.1.0 (2026-12-15, built with Scala 3.9.0,
  which is why this repo moved to 3.9.0); pushing a `v*` tag there publishes.
  To try an unreleased change: `./mill __.publishLocal` there, then point
  `V.properColumns` here at the version it prints.
  **Never publish `-SNAPSHOT`** — coursier re-checks snapshot
  metadata against every configured resolver on each run, and one unreachable
  resolver means minutes-long hangs.
- `~/workspace/fincalc` — the sample financial calculations project, to remodel with
  notebook and dataframe.
- `github.com/bishabosha/scala-object-notation` — scon upstream (also Jamie's).

## Scala 3.8 gotchas (bitten repeatedly)

- dotc crashes typechecking **chained calls with inferred trailing
  type-parameter clauses inside an untyped def** (3.8.1 and 3.8.4): break
  chains into intermediate vals / declare result types. Second variant: a
  method with a **default arg + trailing inferred type clause** crashes on a
  **def receiver** (default-arg lifting) — which is why the dataframe `sort`
  family has no `descending` flag (`sortDesc` is its own verb; same-arity
  overloads also break `col` given-injection).
- `scala-cli compile` crash output says "Error compiling project" — grep
  case-insensitively for `error|exception`, plain `error]` greps miss it.
- `TupledFunction` is still experimental; proper-columns uses explicit arities.
- 3.8 synthesizes named-tuple mirrors natively.
- Under `-Yexplicit-nulls`, flexible types (`(Month)?`) must not leak into
  inferred def results — pin with typed function vals.
- proper-columns API style: trailing inferred type clauses — an extra VALUE
  clause after them breaks inference; keep value params in one clause and use
  evidence (see `leftJoinDefault`).

## Conventions

- **Commit only when asked.** Match the repo's short lowercase message style;
  group by directory/module, ordered so each prefix builds. **No Claude
  attribution in commits** (no Co-Authored-By).
- The user (Jamie, bishabosha) owns scala-object-notation, proper-columns, and
  the proving-ground project — prefer their libraries; upstream improvements
  are welcome.
- Update `TODO.md` as designs ship — it is the project's memory; keep
  DONE/SHIPPED markers honest and include reasoning. Anything specific to the
  proving-ground project goes in ITS repo's docs, not here.

## Current open threads (2026-12-01 — cross-check TODO.md first)

Open: a TIMER input node (the file/directory one shipped as `watch`) ·
a var registry in the UI (controls are view-only widget cells for now) ·
slice D of the incremental engine (per-name invalidation) + compile-dep
invalidation subsuming the import-change sweep · markdown text cells (in a
worksheet they become comments on save) · display types into
`notebook-api` (the `notebook-display-api` seam) · postMessage widget
bridge · export/lockfile · inspector follow-up batch (TODO §7) · converter
from SON notebooks to worksheet scripts · `scanFrom`.

Shipped 2026-12-01 (TODO.md, "Worksheet-script notebook format" and
"Everything is a reactive var"): a notebook can be a plain `.worksheet.sc`
(cells = blank-line groups; write-back; file watching with a cell-level
merge; `--cwd`); duplicate top-level names are an error in both formats;
state is reactive vars in `notebook.api` with SON-serialized values, and
managed cells are gone. NOTHING UI-visible from that day was seen in a
browser — the Chrome extension was not connected.

Shipped 2026-08-31 (from live worksheet use — see TODO §2/§7 and the usecase
doc for reasoning): widget write handles + `pressed`/`submitted` provenance
with the press-transaction model; SeedImports (first slice of the two-layer
dep graph: parse-level imports-only context layers — import providers are
seeded, not eagerly run); inspector dock + pinned watches; animated charts
(`df.plot.animate`, tiers 1–2) + chart shrink-to-fit; form reset button.
The dataframe library was vendored here as dataframe-nt through 0.1.24
(0.1.12 windowed ops → 0.1.15 expression engine → 0.1.20/0.1.21 breaking
mainstream alignment → 0.1.22 `crossJoin` → 0.1.23 density-agnostic `concat`
→ 0.1.24 `animate`); the version-by-version changelog is in this repo's git
history at `dataframe/README.md`. It is now proper-columns (Sibling repos). Lesson recorded twice
over: a wire format the UI parses (e.g. managed-cell source) is part of the
UI contract — changing it demands a `ui.fastLinkJS` rebuild AND a UI-path
test.
