# CLAUDE.md — notebook.sc workspace

A reactive Scala 3 notebook: typed cells forming a dependency DAG, evaluated by a
resident compiler in a kernel subprocess, served over HTTP+WebSocket to a Laminar
web UI. The initial usecase (see `financial-calculator-usecase.md`):
**dataframe-nt is the data model, the notebook is the display/execution surface** —
Example - tracking payments accross multiple sources, and analysing trends.
`TODO.md` is the living design log and roadmap — read its "Next up" block and
shipped/open markers before proposing work; designs are recorded there *with
their reasoning* and updated as they ship.

## Build / run / test

- Mill 1.1.8 (`./mill`), Scala 3.8.4. Modules: `core` (cross JVM/JS: model,
  protocol, display ADT) · `api` (`notebook-api`: the dependency-free library
  worksheet scripts import; widgets that are plain defaults outside the
  kernel) · `dataframe` (vendored dataframe-nt, also a
  PublishModule) · `kernel` (compiler + evaluation subprocess) · `server`
  (HTTP/WS, presentation compiler, workspace store) · `ui` (Laminar, ScalaJS) ·
  `dist` (assembly jar).
- Run: `./mill server.run [--port 8080] --file <ws>.notebook.sc
  [--cwd <dir>] [--bsp <dir> --bsp-server scala-cli --module <name>]` — `--bsp` compiles a
  scala-cli/Mill project and adds its classpath to cells, e.g. to immediately use the classpath of a project without modifying the build.
  `--file` also takes a plain `<name>.worksheet.sc` (created on save if
  missing), split into cells; saving writes cells back into the script's own
  text, and `--watch run|reload|off` (default `run`) follows outside edits
  (TODO.md, "Worksheet-script notebook format").
- Tests: `./mill kernel.test` / `server.test` / `core.jvm.test` /
  `dataframe.test`. **Run targets individually** — multi-target invocations can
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

## Smart cells: widgets, forms, reactive vars

One pattern, three faces (design + deviations recorded in TODO.md §2):
evaluation-time registration materializes **managed cells** (`managedBy`,
`widget`, `registeredUnder` on `Cell`; id `<owner>--<name>`; hard-attached
below the owner) that *export the value binding* — the declarer never sees the
value, keeping it off the drag path.

- `notebook.kernel.Widgets.select/text/slider/button` and
  `Widgets.form(name)(field.text(…), field.select(…), …)` (atomic submit; the
  value is a named-tuple literal). **The value lives IN the managed cell's
  source** (`val n: Int = 4`) so hashing/caching/serialization work unchanged;
  `SetWidget` = rewrite source + run. Server pushes `CellSourceChanged` so
  clients' parsed-value labels stay live. SetWidget coalesces latest-wins
  (`setWidgetAsync` + drainer thread); sliders stream `onInput` over the WS.
- Constructors return **write handles** (`WidgetHandle[A].set`,
  `ButtonHandle.press()/pressed`, `FormHandle.set/submitted`); kernel-side
  writes are reported as `Evaluated.widgetWrites` and applied post-cascade
  through the SetWidget path with the vars convergence rule. `pressed`/
  `submitted` are cascade provenance (Eval carries `trigger`); a press/submit
  is ONE transaction over the root set {managed cell, owner}; intent
  SetWidgets bypass the drainer echo-skip; provenance-consulting cells are
  cache-volatile. Details + the bugs that shaped this: TODO §2, 2026-08-31.
- `notebook.api.select/text/slider` (worksheet scripts): `val n = slider(…)`
  returns its default; in the kernel it also registers a widget named after
  the cell's one val, and the managed cell `<cell>--n` (same name, right
  below) SHADOWS the declaration for cells further down. That pair is the
  only sanctioned duplicate name. A worksheet's widget values persist in
  `<file>.worksheet.sc.state` (SON), never in the script. TODO.md,
  "Worksheet-script notebook format", step 3.
- **Direction (TODO.md, "Everything is a reactive var", 2026-12-01)**: one
  primitive replacing managed cells. Stage one is in: the var handle has
  `get` (re-run when the value changes) and `updated` (`Some(value)` during
  a write's transaction; re-run on every write), tracked at RUN time —
  evaluations report `varReads`/`varObserves`/`varTouches` and the server
  re-runs those cells when a var is written.
- `Vars.reactive(name, init)` returns a typed `ReactiveVar[A]` handle
  (in-memory store, macro-captured type spliced into the managed source).
  **Readers use the exported binding; writers read through the handle**
  (`peek`/`update`/`updateAndGet` — no DAG edge, no self-loop). Writes are
  transactions applied after the writer's cascade and only propagate when the
  value CHANGED (convergence); divergent read-write cells fail with a named
  error. Var cells + transitive dependents are excluded from the output cache;
  kernel restart re-seeds from the declaration.
- Cross-cell writes to a plain `var` compile (imported setter) but are detected
  at TASTy level and surfaced as cell warnings.

## Display pipeline

`DisplayValue` (core) is data, never markup — the ADT philosophy is argued in
TODO.md §1. Cases include `Table` (with `FetchSlice` paging), `Chart`
(Vega-Lite spec JSON; rendered by vendored `ui/vendor/vega.js`, themed in
`ChartView`), `Html` (sandboxed `allow-scripts` iframe escape hatch — sandbox
blocks same-origin, NOT network, so CDN scripts load), `Markup`, atoms/structs.
Producers: `notebook.kernel.Html(page)`, `ntdataframe.VegaChart(json)`, and the
`df.plot` bridge (`dataframe/src/ntdataframe/VegaPlot.scala`:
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

- `github.com/bishabosha/scalar-2025` — upstream dataframe-nt. The `dataframe/` module
  here is a **hand-synced vendored copy** (see its README); improvements flow
  both ways — when you change one, sync the other and bump
  `.project-version`/`publishVersion`. `./mill dataframe.publishLocal`
  publishes `io.github.bishabosha::dataframe-nt:<version>` for scala-cli
  consumers. **Never publish `-SNAPSHOT`** — coursier re-checks snapshot
  metadata against every configured resolver on each run, and one unreachable
  resolver means minutes-long hangs. Feature branches + PRs there; don't
  commit to its `main`. Sync branches `dataframe-0.1.12` through `-0.1.21`
  exist, unpushed.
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
- `TupledFunction` is still experimental; dataframe-nt uses explicit arities.
- 3.8 synthesizes named-tuple mirrors natively.
- Under `-Yexplicit-nulls`, flexible types (`(Month)?`) must not leak into
  inferred def results — pin with typed function vals.
- dataframe-nt API style: trailing inferred type clauses — an extra VALUE
  clause after them breaks inference; keep value params in one clause and use
  evidence (see `leftJoinDefault`).

## Conventions

- **Commit only when asked.** Match the repo's short lowercase message style;
  group by directory/module, ordered so each prefix builds. **No Claude
  attribution in commits** (no Co-Authored-By).
- The user (Jamie, bishabosha) owns scala-object-notation, dataframe-nt, and
  the proving-ground project — prefer their libraries; upstream improvements
  are welcome.
- Update `TODO.md` as designs ship — it is the project's memory; keep
  DONE/SHIPPED markers honest and include reasoning. Anything specific to the
  proving-ground project goes in ITS repo's docs, not here.

## Current open threads (2026-08-31 — cross-check TODO.md first)

Open: input nodes (file watcher/timer = a reactive var the server writes) ·
slice D of the incremental engine (per-name invalidation) + compile-dep
invalidation subsuming the import-change sweep · markdown text cells ·
`notebook-display-api` artifact · postMessage widget bridge · export/lockfile
("graduate" to scala-cli) · persistent reactive vars (unblocked: needs only a
scon ReadWriter) · Selectable/store research (managed-cell values out of
source — deliberately sequenced after the handle API) · inspector follow-up
batch (TODO §7: watch persistence, bottom-dock grid, sparklines, pop-out) ·
`scanFrom` (spelling nicety, unbuilt).

Shipped 2026-08-31 (from live worksheet use — see TODO §2/§7 and the usecase
doc for reasoning): widget write handles + `pressed`/`submitted` provenance
with the press-transaction model; SeedImports (first slice of the two-layer
dep graph: parse-level imports-only context layers — import providers are
seeded, not eagerly run); inspector dock + pinned watches; animated charts
(`df.plot.animate`, tiers 1–2) + chart shrink-to-fit; form reset button.
dataframe-nt is vendored at 0.1.24 — the full version-by-version changelog
(0.1.12 windowed ops → 0.1.15 expression engine → 0.1.20/0.1.21 breaking
mainstream alignment → 0.1.22 `crossJoin` → 0.1.23 density-agnostic `concat`
→ 0.1.24 `animate`) lives in `dataframe/README.md`. Lesson recorded twice
over: a wire format the UI parses (e.g. managed-cell source) is part of the
UI contract — changing it demands a `ui.fastLinkJS` rebuild AND a UI-path
test.
