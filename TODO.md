# TODO

> **Naming note (2026-12-15).** The dataframe library this log calls
> *dataframe-nt* / `ntdataframe` / "the vendored dataframe module" is now
> **Proper Columns** (`proper.columns`, github.com/bishabosha/proper-columns):
> extracted to its own repo so it can be released to Maven Central, and the
> vendored `dataframe/` module here was deleted in favour of a normal kernel
> dependency (`V.properColumns`). Entries below keep the names that were
> true when written. Pinned to the Maven Central release 0.1.0 (built with
> Scala 3.9.0, so this repo moved to 3.9.0 with it). Other people can
> now run a notebook: notebook.sc 0.1.0 was released to Maven Central on
> 2026-12-16 as `io.github.bishabosha:notebook-cli_3`, run through coursier
> (`cs launch`, or `cs install` with this repo's `channel.json`).
> `notebook-api` is deliberately not published on its own; it ships inside
> the app.

## Roadmap — toward a truly useful interactive computing environment

Recorded 2026-08-19, after the execution story landed (WebSocket push,
streamed stdout, cancellation + WS command lane, kernel restart escalation,
run dedup, timing split, resident REPL-style compiler). Ordered by priority.

**Next up (agreed 2026-08-21, in order — widgets and reactive vars shifted
the priorities; 2026-08-31: inspector follow-up batch queued, see item 5):**

1. ~~**`DisplayValue.Chart` (Vega-Lite) + the `df.plot` bridge**~~ SHIPPED
   2026-08-21 — see §1 below. The proving ground's finance dashboard
   worksheet was the first client; `demo/charts
   .notebook.sc` is the standalone demo (slider → frame → chart cascade).
2. ~~**Cascade latency**~~ SHIPPED 2026-08-21 (same day) — all three
   levers landed; see the hygiene section below for the details and
   numbers. Per-eval bookkeeping fell ~90ms → ~1ms (member extraction now
   rides the resident compile as a phase instead of a per-eval
   TastyInspector round trip); SetWidget coalesces latest-wins off the WS
   command lane; sliders stream `onInput`. Measured: a 30-frame drag
   collapses to 6 runs with an 88ms settle after the last frame (under
   the ~100ms target); the finance dashboard's full currency cascade
   (frame aggregation + two charts + a table) lands in 225ms end-to-end.
3. **Input nodes (+ timer tier of animation)** — the managed-cell pattern now has two proven instances
   (widget cells, var cells); the third is *external* sources: a file
   watcher is a reactive var the server writes (`Files.watch(path)` →
   managed cell → editing a data or rules file outside the worksheet
   re-cascades its dependents automatically). Timers and subscriptions
   fall out of the same shape.
4. ~~**Symbol-level incremental engine**~~ (added 2026-08-22) SHIPPED
   same day, slices A–C — imports propagate across cells, bindings ride
   the compiler context (givens cross cells via implicit search), stable
   cell object names, API-hash recompile skipping. Widget ticks stop
   compiling dependents entirely: dependent tick 28ms → 1ms, the
   dashboard currency cascade 225ms → ~50ms. See the dedicated section below for
   results and the remaining slice D (per-name precision).

5. **Inspector follow-up batch** (queued 2026-08-31, after §7 shipped):
   watch persistence (localStorage tier first, workspace-`layouts` tier
   after), bottom-dock grid layout, scalar sparklines — and the pop-out
   watches window riding on persistence. Details + reasoning in §7's
   follow-up list.

6. **Worksheet-script notebook format** (design 2026-12-01; read-only
   loader SHIPPED same day, rest unbuilt) — a notebook is a plain
   `.worksheet.sc` that also runs under scala-cli and standard worksheet
   tools; driven by the Advent of Code use case. See the dedicated
   section below. Also shipped: the duplicate-name error (both formats),
   `--cwd`, `notebook.api` widgets with the companion state file, and
   write-back + file watching with a cell-level merge. Remaining: the
   converter from the SON format; a real AoC day; a browser check of
   the reload path.

Also unblocked: **persistent reactive vars** need only scon `ReadWriter`
(encode the value as a SON literal in the managed cell's source) — the
configured-defaults release is NOT a prerequisite (that only gates the
workspace-format fallback removal). Independent quick wins: markdown text
cells (§3), the `notebook-display-api` artifact (charts landed 2026-08-21
via the `Render` special-case seam, so the artifact is now what retires
that seam and lets dataframe-nt ship its own display/plot instances).
(dataframe-nt 0.1.12 shipped the windowed/row-level ops that took the
proving-ground pipeline frames-end-to-end: `groups`, `withScan`,
`withUnpacked`, `DataFrame.row`, composite-key joins, `first`/`last`,
`as[U]` — see financial-calculator-usecase.md.)

### 1. Rich output — the biggest remaining gap

**`DisplayValue.Chart` SHIPPED 2026-08-21** — the semantic chart case, as
designed below: a Vega-Lite spec as data (JSON text, data inlined), no
script, rendered by a vendored single-file vega-embed bundle
(`ui/vendor/vega.js`, the CodeMirror pattern — offline, in the assembly
jar). The UI themes at embed time (`ChartView`): chrome from the CSS
variables, categorical series from a fixed 8-slot palette with separate
light/dark steps, both validated against the panel surfaces (the dataviz
gates: CVD ΔE, normal-vision floor, contrast). Producer: **the `df.plot`
bridge in the vendored dataframe module** — `df.plot.titled(…).sized(…)
.line(x = col.month, y = col.total, series = col.category)` (marks: line/
bar/area/point; options chain before the mark call because overloads can't
share defaults). Encoding types come from column tags (numbers →
quantitative, `java.time` → temporal with month/day formats, else nominal
via `DFShow`); tooltips always on; the color domain is emitted sorted so
entity → slot is deterministic; past `maxSeries` (default 8) the smallest
series (by Σ|y|) fold into "Other" — colors are never cycled. Raw-spec
escape hatch: `ntdataframe.VegaChart(json)`. The kernel maps it in
`Render` (the same special-case seam as `DataFrame` — extracting
`notebook-display-api` is still the way to retire that seam, and the
pressure is now real). Verified end-to-end against the finance dashboard
worksheet: currency/date-range/category widgets → aggregated
frames → charts, cascading over `SetWidget`.

(The `DisplayValue.Html` escape hatch SHIPPED 2026-08-19 and renders a
legacy app's Chart.js pages in a sandboxed iframe; interactive use now goes
through Chart instead.)

**Design decision (discussed 2026-08-19): semantic ADT first, HTML as a
quarantined escape hatch.** Everything valuable in the display pipeline —
cache, SCON export, slicing, inspector, theming — works because
`DisplayValue` is data the frontend interprets, not markup it hosts
(`TypeTree` is the in-repo precedent). Raw HTML can't paginate, ignores
theming, bloats the cache, undermines the second-frontend goal, and is a
script-injection vector into the workspace UI (same origin as the server).
A generic UI-tree ADT ("HTML with extra steps") was considered and
rejected: it keeps the security surface but loses the semantic layer that
makes rendering smart (sticky headers, slicing need to KNOW it's a table).

- Primary vocabulary, grown deliberately: `DisplayValue.Chart` carrying a
  Vega-Lite spec (the ADT philosophy applied to charts: declarative data,
  themable, no script; vendor the renderer like CodeMirror so it works
  offline and from the assembly jar); `DisplayValue.Image` (base64 PNG);
  later `Tree`, `Progress`, …. Libraries plug in via the existing
  `ValueDisplay[T]` typeclass — that seam is where third parties extend
  display without the notebook hardcoding their types.
- ~~Escape hatch~~ SHIPPED 2026-08-19: `DisplayValue.Html` rendered in a
  sandboxed iframe (`allow-scripts`, no same-origin), visually marked as
  foreign, excluded from slicing/inspection. Honest positioning: last
  resort, degraded integration — and no longer a reason to delay Chart.
- Steal Jupyter's MIME-bundle idea: display values may carry ALTERNATES
  (`Chart` with a `Table` fallback, `Html` with text) so each frontend
  renders the richest case it understands — future-proofs the VS Code
  frontend and old caches read by newer clients.
- Ergonomics via existing compile-time derivation: `Vector[(x: Double,
  y: Double)]` (named-tuple sequences) gets a "plot" toggle next to its
  table; a small explicit API (`Plot.line(xs, ys)`, …) covers the rest.
- Everything downstream (export, sidecar cache, sidebar inspector) already
  treats display values as data — charts inherit persistence for free.

### 1b. Animated charts (design 2026-08-31, tiers 1+2 SHIPPED same day)

**SHIPPED:** tier 2's `df.plot.animate(over = col.phase, fps)` (dataframe
0.1.24: all phases ship once, `usermeta.animate` marker + param filter,
quantitative axes pinned to the full extent) with the browser driver in
`ChartView` (interval stepping `view.signal(param, v).runAsync()`,
cleaned up on unmount). Same pass: **shrink-to-fit** — a ResizeObserver
drives `view.width` down when the container is narrower than the spec
(never grows past it), so charts fit a narrow sidebar; `.sized(w, h)`
remains the explicit control. Demos live in `demo/charts.notebook.sc`
(scrub-tier phase slider + looping sine, both run + cached; animation
playback and fit are browser-side — click-through pending, extension
unavailable again). Tier 3 (timer input node) remains with "Next up"
item 3.

Original design (2026-08-31 — Jamie: "visualise the phase of a sine changing via a slider, or a permanently looping animation — too expensive? need a ticker?")

Three tiers, cheapest first — the rule: **if the animated dimension can
be a COLUMN, animate in the view; only tick when each frame needs
evaluation.**

1. **Slider scrubbing — exists today, no ticker.** The incremental
   engine's home turf: `onInput` streaming + latest-wins coalescing +
   ~1ms dependent ticks; the charts demo's slider->frame->chart cascade
   IS this. Frame rate = drag rate against the ~50-90ms settle.
2. **Presentation loop — `df.plot.animate(over = col.phase, fps = 30)`.**
   Animation of a precomputed dimension is presentation: compute the
   frame ONCE with a `phase` column (long format, all phases), ship one
   Chart whose spec carries a phase param + filter, and let `ChartView`
   (which already holds the vega view) drive `view.signal(...).run()`
   from a JS interval on an `animate` marker in the spec. Loops forever
   at any fps with ZERO kernel/server/WS cost after the initial render;
   the standalone HTML reports get the same via three lines of script.
   This is the right answer for the looping sine.
3. **Data loop — a timer INPUT NODE** ("Next up" item 3; a timer is a
   reactive var the server writes on an interval — no new concepts).
   Each tick = one var transaction: ~1-5ms cascade + a chart-sized WS
   frame, per animated cell. Fine at 5-15fps for one or two genuinely
   LIVE cells (watched files, polled prices); wasteful as a general
   animation mechanism — the kernel never sleeps. Volatility/caching
   already handled (var-dependents are cache-excluded).

Sparklines (§7 follow-ups) animate for free under either driver — they
are a ring buffer of arriving values.

### 2. Interactive widgets — the payoff of the reactive DAG

**Status: SHIPPED 2026-08-20** (native ADT widgets: Select, TextInput,
IntSlider, Button). `notebook.kernel.Widgets.select/text/slider/button`
registers during eval; the server materializes managed cells
(`managedBy`/`widget`/`registeredUnder` on `Cell`, id `<owner>--<name>`,
placed right after the owner); `WsCommand.SetWidget` (+ HTTP twin
`/api/widget/set`) drives changes; the UI renders controls instead of
editors. Verified end-to-end: materialization, cascade (declarer stays
off the drag path), spec-change reset, declaration-removal cleanup,
save/load (legacy files upgrade via a fallback parser — swap for scon
configured-defaults ReadWriter once released), and the proving ground's
interactive rules-authoring (categorisation) worksheet.

**One deliberate deviation from the design below: no kernel-side
WidgetStore — the value lives IN the managed cell's one-line source**
(`val n: String = "food"`), and SetWidget is literally "rewrite W's
source + run W". That makes hashing, staleness, the sidecar cache,
serialization, and the inspector apply unchanged *by construction* (a
kernel store would have broken content-hash caching: same source,
different value). Everything else — ownership, lifecycle,
value-downstream-of-declaration, the WS command lane — is as designed.
~~Still open: drag coalescing (slider commits on release for now; rapid
SetWidgets queue — see "Next up" item 2)~~ SHIPPED 2026-08-21: SetWidget
frames from the events socket land in a latest-wins pending map
(`WorkspaceService.setWidgetAsync`) and return immediately — the command
lane never blocks behind a cascade (which also un-queues cancels sent
mid-drag); a single drainer thread applies the newest value per widget,
one run at a time, and skips a value whose exact source is already
applied and evaluated (the release echo). Sliders stream `onInput` when
the socket is up (never over HTTP; release-commit remains the fallback),
with an activeElement guard so late echoes can't snap the thumb back
mid-drag. Still open: the postMessage bridge for HTML-layer widgets.
2026-08-31: form controls gained a **reset button** (Jamie) — restores
every field's declared default into the local draft (same `writeTo` path
the mount-init uses; slider label follows via its local Var). Local-only
by design: like typing, nothing is sent until submit. Verified: the
served bundle carries the control and the reset path contains no `send`;
click-through pending (browser extension not connected this session).

**Added 2026-08-20 (same day, follow-up):**
- **Forms** — `Widgets.form("rule")(field.text(…), field.select(…), field.slider(…))`:
  one widget, one managed cell, value is a named-tuple literal
  (`val rule: (pattern: String, …) = (…)`). Field edits stay local to the
  control; submit sends the whole value atomically, so dependents re-run
  once per submission — supersedes the button+stamp-file commit-gating
  idiom. Fields are a flat `FieldSpec` enum (scalar by construction — also
  keeps codec derivation non-recursive; jsoniter's macro hangs on mutually
  recursive ADTs).
- **Reactive vars** — `Vars.reactive("x", init)` / `Vars.set` / `Vars.update`:
  the DAG-honest cross-cell `var`. Same managed-cell shape, but the value
  lives in kernel memory (spec `ReactiveVar(tpe)`, the declared type is
  macro-captured and spliced into the generated source). A write is a
  transaction: the kernel reports it (`Evaluated.varWrites`), the server
  re-runs the var's cell + dependents after the writer's cascade, and a var
  written again while its own dependents cascade fails as a write cycle.
  Var cells and their transitive dependents are excluded from the output
  cache (their results can't be keyed by source hashes); kernel restart
  clears the store and the declaration re-seeds it.
- **Cross-cell `var` writes now warn** — assignment to another cell's `var`
  (plain `=` and `+=` both compile via the imported setter) is detected at
  TASTy level and surfaced as a cell warning (`CellState.warnings`),
  pointing at `Vars.reactive` instead.

**Bug fixed 2026-08-31 (live use, Jamie): cold-start button press failed
to compile the button's own cell** (`Not found: Widgets` on
`demo/widgets.notebook.sc` c6). Root cause: import-only dependencies are
invisible to the DAG — kernel `dependsOn` reports resolved cell-OBJECT
members, but `Widgets` resolves through c2's import layer, so no c6→c2
edge ever exists; on a fresh session the run closure (`ensureEvaluated`)
walked only DAG deps, evaluated c6 before c2 had ever run, and the kernel
had no import layer to fold. Fix (server): `importProviders` — before
evaluating any cell, every notebook-order-ABOVE cell whose source carries
top-level imports (`CellScan.imports`) is evaluated first, same
safety-net shape as `varDeclarers`; the probe already had exactly these
semantics ("bare import clauses of non-inlined above cells"), the eval
path just never enforced them for never-evaluated cells. Verified on a
cold-start copy over the live API: press → c2 evaluates, c6 compiles,
c7 rolls; a second press cascades only reroll→c7. Note the deliberate
eagerness: an import-bearing cell above the target now runs on a cold
session even without a value edge — required for compile correctness
under evaluation-harvested import layers. (The Selectable/store research
topic above is the deeper cure for this class: state that exists only as
a side effect of evaluation.)

**Follow-up design (Jamie, 2026-08-31): a separate compile-dependency
layer, distinct from dataflow.** The right architecture — and the
codebase already half-believes it: the compile-scope relation exists
today as FOUR independent ad-hoc shadows. (1) cache hashing folds "import
clauses inherited from code cells above" (`inheritedByCell`) into every
cell's hash — a position-scoped compile-dep used only for keys; (2) the
import-change sweep hand-rolls compile-dep *propagation* (edited import
above → re-run all below); (3) the API-hash recompile-vs-rerun verdict is
compile-dep *invalidation* per cascade; (4) the new `importProviders`
safety net is compile-dep *prerequisites* for the run closure. Unify them
as an explicit second edge layer:

- **Dataflow edges** (value bindings, var writes, managed/owner): drive
  EXECUTION — run closure and cascade, as today.
- **Compile-scope edges** (position-scoped: every import-bearing cell
  above is a provider; later refinable to per-name — which is exactly
  slice D's altitude): drive COMPILATION — prerequisites before a
  dependent compiles, invalidation when a provider's imports/API change
  (subsuming the sweep), and the inherited-import component of cache
  keys (subsuming `inheritedByCell`).

SHIPPED 2026-08-31 (first slice): the compile-scope prerequisite side.
It turned out not to need a compile at all — `KernelRequest.SeedImports`
registers a not-yet-evaluated cell's PARSE-level imports (server-side
`CellScan.imports`) as an imports-only context layer (empty object name in
the injection fold; bindings stay invisible), safe because inherited
imports are re-typed at injection and unresolvable clauses drop silently.
`ensureEvaluated` now SEEDS import providers instead of eagerly running
them — verified live: a dependent compiles against a provider's imports
while the provider stays Idle and its side effects never run. Remaining
slices: compile-dep INVALIDATION subsuming the import-change sweep and
`inheritedByCell` hashing, and per-name precision (slice D). The original
compile-only sketch for reference:

The key enabler is a **compile-only kernel mode**: satisfy a compile-dep
by compiling the provider cell and harvesting its import layer WITHOUT
executing it. Binding visibility stays gated on execution (a
compiled-not-run object's vals are unevaluated); import layers gate on
compilation only. That removes the deliberate over-eagerness of the
safety net — on a cold session a heavy import-bearing cell (an import
header that also kicks off an expensive pipeline run) gets *compiled* for
its imports, not *run* for its side effects. The safety net stays as the
correct stopgap until the layer exists; `ensureEvaluated` then splits
into `ensureCompiled` (compile-scope closure) + `ensureEvaluated`
(dataflow closure).

**Added 2026-08-21 (hardening from live use):**
- **Typed write handle** — `Vars.reactive` returns `ReactiveVar[A]`
  (`set`/`update`/`updateAndGet`/`peek`); writers referencing the handle
  binding get a real writer→declarer edge from ordinary scanning, and
  ill-typed writes are compile errors. Rule of thumb: reactive READERS use
  the exported binding; WRITERS read through the handle (`peek` creates no
  dependency — the seed for local-accumulate-then-`set`-once cells).
- **Write convergence** — `set` only propagates when the value actually
  changed, so a cell that reads the binding and writes the same var
  evaluates twice and settles; genuinely divergent writers
  (`update(_ + 1)` while binding-reading) fail with an error naming the
  writing cell.
- **Notebook-order scoping** — bindings are visible only BELOW their
  defining cell, enforced in both the kernel (`Eval` carries the visible
  cell set; `globalBindings` keeps all owners per name so shadowed names
  resolve to an older *visible* definer) and the editor probe. The probe
  also gained name-resolution: a never-run cell's references resolve
  against other cells' definitions (fixpoint-closed, nearest-above wins,
  prefix-matched for completions) — lint/complete/hover no longer require
  a first evaluation.
- **Managed cells are hard-attached** — no insert point between an owner
  and its managed run (UI hides the bar; the server's addCell skips past
  the run).
- Trailing-**assignment** capture fix: `x = 47` as a cell's last statement
  is no longer wrapped as `val __result = (x = 47)` — which parses as a
  one-field NAMED TUPLE — in either the kernel or the probe.

Dragging a slider re-evaluates dependents. Native here in a way Jupyter
can't match.

**Design (settled 2026-08-19): widgets are "smart cells" — system-managed
cells materialized by evaluation.** (Essentially Observable's `viewof`
split, reified in our DAG.) When the declaring cell A first runs, the
registration — a runtime side effect of evaluating the whole cell — makes
the system create a managed cell W that depends on A and exports the
widget's value binding. Consumers depend on W, so a widget change is just
"W's output changed" → ordinary cascade. No binding-level invalidation
special cases; edges, hashing, staleness, caching, and the inspector all
apply unchanged.

- **W is a real cell with system-generated source** (e.g.
  `def n: Int = WidgetStore.get("A/n", default)`), so the kernel
  compiles/hashes/caches/exports it like any other cell. The only new
  concept is ownership: `managedBy = Some("A")` — no editor, not
  user-deletable, lifecycle bound to A, rendered as the widget control
  instead of code. The kernel-side widget store (keyed `(cellId,
  widgetId)`) is W's implementation detail. Because A never re-evaluates
  on a drag, its output/iframe never reloads and widget DOM state
  survives — the loop ipywidgets needed a whole parallel model protocol
  to solve.
- **Serialization must persist smart cells as structure** — registration
  is a runtime effect (widgets can be declared conditionally or in a
  loop: `for i <- 1 to 3 do slider(s"w$i")`), so W cannot be
  reconstructed from source. The workspace file must distinguish "A
  exists but never ran → no widgets yet" from "A ran → these widgets
  exist, at these values".
- **Not a boolean "evaluated" flag — record `registeredUnder: <A's
  content hash>` on W.** That answers the question load time actually
  asks: is this registration still trustworthy? Hash matches A's current
  content → W valid, widget appears with its saved value, no re-run
  needed; differs (or A never produced it) → W loads marked stale, via
  the existing hash-chain machinery. Strictly stronger than a boolean and
  composes with the sidecar cache (keyed the same way). General per-cell
  evaluated-ness stays derivable from the sidecar; the main file stays
  structure-only, with smart cells as the justified exception (they ARE
  structure).
- **Naming/ownership is a deliberate API choice: the declaring cell does
  not see the widget's value.** `n` must be W's export, or B's edge
  points at A and a drag re-runs A after all. So the API is
  registration-style (`Widgets.slider("n", 1 to 100)` — the value `n`
  materializes downstream in W), taking the Observable position openly:
  the value is downstream of the declaration. That is what keeps the
  graph acyclic and A off the drag path. Value survives re-runs of A:
  re-registration keeps the stored value unless the declaration changed;
  A re-running without the declaration (or A deleted) removes W and
  stales its dependents.
- **Transport**: one `WsCommand.SetWidget(cellId, widgetId, value)` over
  the events socket (interaction events must never queue behind the
  evaluation traffic they trigger — same reasoning as CancelCell). Rapid
  events (drags) need latest-wins coalescing: if a cascade is in flight,
  remember only the newest value and re-run once (same shape as run
  dedup).
- **HTML layer rides the SAME command**: iframe JS does
  `postMessage({widget, value})`; the parent listener validates the shape
  and attaches the cell id ITSELF from which iframe the message came
  (capability scoping by construction), then forwards as SetWidget.
  Fire-and-forget; confirmed state can be posted back into the iframe.
  Degraded mode: non-deterministic HTML re-renders still reload iframes.
- **Build order**: native ADT widgets FIRST (real Laminar controls, no
  iframe headaches) — they exercise the whole smart-cell/store/cascade
  machinery; the postMessage bridge is then just a second producer of the
  same command.
- The resident compiler makes the cascade tens of ms, so dragging can
  feel live rather than batch (dependents' wrapper sources are unchanged
  on widget ticks, so even those compiles are skippable later — *2026-08-22:
  that is now the symbol-level incremental engine plan, see below*).
- **Generalizes beyond widgets**: anything evaluation discovers that the
  system should track as a node — file watchers, timers, external-data
  subscriptions — fits the same mold (managed cell, created as a side
  effect, serialized with its registration hash). Build the input-node
  concept once. *2026-08-21: promoted to "Next up" item 3 — with widget
  cells and var cells both proven, a watcher is just a reactive var the
  SERVER writes.*

**Critiques from live use (2026-08-31, Jamie — reworking the
proving-ground worksheets). SHIPPED same day (all four,
plus the two-layer follow-up below; the Selectable research topic is the
one deliberate exception — the handle API needed to settle first):**

- ~~**Widgets should expose the write-side handle — they ARE reactive
  vars.**~~ SHIPPED 2026-08-31: `select`/`text`/`slider` return
  `WidgetHandle[A]` (`set`), `button` returns `ButtonHandle`
  (`press()`/`pressed`), `form` returns `FormHandle` (`set`/`submitted`).
  Kernel records writes (`WidgetRuntime.write`, latest-wins), reports them
  as `Evaluated.widgetWrites`, and the server applies them after the
  writer's cascade through the SetWidget path with the vars convergence
  rule (a write whose rendered source equals the current source is a
  no-op; a press always bumps). Verified live: a reset button writing the
  count slider through the handle from another cell (demo/widgets c23/c25).
  Original reasoning:
  The unification is already latent: a widget is a managed value cell whose
  value lives in its source; a reactive var is the same cell with the value
  in kernel memory. `Vars.reactive` returns a typed `ReactiveVar[A]` handle
  (`set`/`update`/`peek`), but `Widgets.select/text/slider/form` return
  Unit — the only writer is the UI over SetWidget. Design: have the widget
  constructors return the same handle shape, with `set` routed through the
  existing SetWidget path (rewrite managed source + run — the durable twin
  of `Vars.set`). Everything transfers by construction: writes are
  transactions applied after the writer's cascade (kernel reports
  `widgetWrites` alongside `varWrites`), convergence is the existing
  "skip when the exact source is already applied" guard (the release-echo
  skip IS the convergence rule), `peek` reads without creating an edge, and
  a divergent read-write cell fails with the same named error as vars.
  Payoff: programmatic presets ("reset filters" writing several widgets),
  loading saved filter state, cross-widget coordination (picking an account
  narrows the category select AND clears the pattern field) — none of which
  the UI-only write channel can express.

- ~~**No way to observe a button press as an EVENT.**~~ SHIPPED
  2026-08-31 (option (a), forms included), then DESIGN-CORRECTED same day
  by Jamie: the first cut wrapped the button value in a `Press(cellId,
  count)` type carrying `.pressed` — which silently changed the managed
  source's wire format, and the DEPLOYED UI bundle still parsed the old
  `val n: Int = N` shape, so every press sent count 1 and the count never
  advanced (the API-level verification bypassed the UI; lesson: a wire
  format the UI parses is part of the UI contract — changing it demands a
  `ui.fastLinkJS` rebuild AND a UI-path test). Corrected design, as Jamie
  specified: the button exports a plain `Int` count (UI format untouched),
  and `pressed` lives on the returned `ButtonHandle` — symmetric with
  `FormHandle.submitted`. Second refinement (Jamie, same day): "I only
  care IF it was pressed; how many times is the rare case" — so observing
  the handle alone must suffice. Mechanism, hardened
  through two bugs Jamie found in live use: the first cut ran TWO
  sequential cascades (managed subtree, then declarer dependents) — the
  managed cell depends on its owner, so the owner pass re-ran the whole
  value subtree and a var-appending form observer logged every submit
  TWICE; a shared ran-set patch fixed the double-fire but still
  interleaved two plans with no global topological order. Jamie's framing
  fixed it properly: **a press/submit is ONE TRANSACTION over the root
  set {managed cell, declaring cell}** — `Dag.evaluationPlan` gained a
  multi-root overload (union of subtrees, one topological order across
  both), `cascadeFrom` takes a root set with roots pre-marked done (the
  managed cell was already force-evaluated; the declarer never re-runs),
  and every affected cell evaluates at most once, correctly ordered.
  `if saveH.pressed then commit()` is a complete observer cell; the count
  binding remains for the cases that want it (the dice-seed demo).
  Verified live: one submit appends once to the order log; a resubmit of
  the unchanged value still cascades (intent bypass) and appends once; a
  handle-only observer fires exactly once per press and stays silent on
  manual runs. Jamie's further suggestion — managed cells as "part of the
  same cell" — is deliberately NOT taken now (the split keeps ticks off
  the declarer's drag path, §2's founding constraint) but converges with
  the Selectable/store research topic; noted there. Mechanism unchanged underneath: Eval
  carries `trigger`, `EvalContext` holds it, intent SetWidgets bypass the
  drainer's echo-skip, `.pressed`/`.submitted` cells join the
  volatile-cells cache exclusion. Verified through the UI's own
  parse-and-send flow: two presses increment 1->2->3; manual re-run shows
  no press; a worksheet's button-gated refresh collapses to one cell:
  `if refreshBtnH.pressed then refresh()`. Original reasoning:
  `Widgets.button`
  exports a click count and the doc says "gate deliberate side effects on
  it changing" — which in practice means a second reactive var remembering
  the last-seen count and a comparison cell: the complex dance. The missing
  concept is cascade provenance: a dependent can see the button's VALUE but
  not whether *this evaluation was caused by this press*. Options weighed:
  (a) **provenance-gated `pressed`** — the server knows which widget a
  SetWidget came from; thread the trigger origin into `Eval`, and give the
  button handle a `.pressed: Boolean` that is true exactly when the current
  cascade was initiated by that button. Cells consulting provenance are
  impure w.r.t. source hash, so they join var-dependents in the
  output-cache exclusion — machinery that already exists. (b) event cells —
  a cell kind that runs only when triggered, never by dataflow
  invalidation; a bigger conceptual split (discrete FRP events vs
  continuous values) for the same use case. (c) `onPress(btn){...}`
  callbacks — rejected: breaks "the cell is the unit of execution".
  Recommendation: (a). It is small, honest about caching, and keeps the
  counter as the dataflow value (monotonic, so it always propagates).
  **It must carry to forms too (Jamie, follow-up): reacting to submit is
  the same need** — the form handle gains `.submitted: Boolean` on the
  identical provenance mechanism. That exposes a subtlety in the current
  guards: SetWidget skips a value whose exact source is already applied
  (the slider release-echo skip). For a RESUBMIT of an unchanged form
  value that guard is wrong — the cascade would never run, so
  `.submitted` could never be observed. The fix is to classify the
  channel: streaming updates (slider `onInput`, drag echoes) keep the
  echo-skip; *intent* updates (button press, form submit) always start a
  cascade with provenance armed, even when the value — and therefore the
  managed cell's source — is unchanged. Unchanged source also means
  dependents would be output-cache hits, which is the second reason
  provenance-consulting cells join the var-dependent cache exclusion.
  Idioms: `if save.pressed then commitOverride(...)`,
  `if rule.submitted then addRule(rule.kind, ...)` — one cell
  each, no shadow var.

- **RESEARCH TOPIC (Jamie, 2026-08-31): stop making managed cells carry
  their value as source code.** Today a widget tick rewrites the managed
  cell's one-line source (`val n: Int = 4`) and compiles it; the UI keeps
  its control labels live by crudely re-parsing that source
  (`WidgetSpec.parseValue` string-picks the literal out of
  `CellSourceChanged` echoes). Proposal: bridge managed-cell access
  through kernel plumbing instead — a `Selectable` wrapping the
  widget/reactive-var store, surfaced to downstream cells as a typed
  symbol. Two shapes:
  (a) **context-synthetic symbol** — the compiler Context presents the
  binding directly (the symbol-level engine already injects bindings at
  context level); its definition is a store accessor, no cell source at
  all; (b) **stable-source accessor** — the managed cell's source becomes
  a value-independent type binding
  (`val n: WidgetValue["n", Int] = WidgetValue.access("n")` or a
  Selectable-typed handle): codegen survives but the source never changes
  on tick, so ticks compile NOTHING and SetWidget becomes a pure store
  write + cascade — no source rewrite, no CellSourceChanged, no re-parse
  (labels read the store over the protocol).

  This deliberately re-opens the §2 "deliberate deviation" (value lives
  IN the source), which was chosen because five properties then held *by
  construction* — each needs an explicit replacement, and each
  replacement looks tractable and arguably cleaner:
  - **content-hash caching**: today the value rides the source hash, so
    widget-downstream outputs are cacheable; store-backed values need the
    cache key extended to hash(source, deps, INPUT VALUES). That
    "inputs are part of the key" generalization is the principled form —
    and it would let var-dependents back INTO the output cache (today
    they are excluded wholesale).
  - **staleness/dedup**: value-version counters on the store where source
    equality is used today.
  - **serialization**: widget/var values become workspace DATA (SON
    field or sidecar) instead of source text — which is also the honest
    unlock for the persistent-reactive-vars thread (scon ReadWriter
    serializes the value as data; no source-literal splicing needed).
  - **inspector**: reads the store, arguably more directly than parsing
    a `val`.
  - **the widget write-handle critique above collapses into this**: with
    a store bridge, `Vars.set` and widget `set` are literally the same
    operation on the same plumbing.
  - **(added 2026-08-31, from the press-transaction bugs)** so does the
    managed-cell split itself: Jamie asked whether owner + managed cells
    could be "part of the same cell". Today the split is load-bearing
    (ticks must not re-run the declarer), but with store-backed values the
    exported binding needs no cell at all — declaration and value collapse
    into one cell, and the two-root cascade bug class (double fire,
    cross-plan ordering) disappears because there is only one root.

  Cost check before believing the win: the managed cell's own recompile
  is the only compile a tick pays today (~1ms — dependents already skip
  via API-hash), so this is not a latency emergency; the prize is
  architectural (no source churn, no echo protocol, no crude parse, one
  storage model for widgets+vars, cacheable var-dependents, persistent
  values). Suggested order: prototype (b) first — it needs no compiler
  surgery, just a stable accessor type + store read, and measures the
  same; graduate to (a) only if the vestigial one-line cell offends.

### 3. First-class text cells

Text cells are still textareas echoing raw markup. Render markdown
(rendered view; edit on click). Small, contained, high daily-use value.

### 4. Sharing & reproducibility — where the SCON format pays off

- Lockfile: pin resolved dep versions + scala version into the workspace
  file, so reopening a year later evaluates identically.
- Static HTML export: outputs are already cached, serializable data — a
  read-only page with tables, types, and charts, no server needed.
- "Graduate" export: DAG topological order → scala-cli script (or Mill
  module) when exploration hardens into code.

### 5. A second frontend to prove the engine

The abstract-engine goal is unvalidated. A minimal VS Code notebook
controller speaking the existing HTTP+WS protocol would flush out
UI-shaped assumptions (likely small generalizations needed in the WS event
vocabulary and `CellSource` batching).

### 6. Cross-cell navigation

Go-to-definition that jumps to the owning cell and scrolls to it — the PC
already inlines upstream sources with position mapping (`Probe`), so this
is mostly bookkeeping. Rename-across-cells falls out of the same machinery
later.

### 7. Inspector flexibility — dock + pinned watches

**SHIPPED 2026-08-31** (first cut, per the design below — Jamie: "our nice
resizeable/poppable/dockable sidebar inspector with multiple watches
(mini dashboard)"). `InspectorState` landed as separate Vars
(`pinnedVar`/`followVar`/`dockVar`/`collapsedVar`/`sidebarW/HVar`, sizes
and dock/collapse persisted to localStorage): drag-handle resize on
either axis (double-click resets, clamped 288px–60vw / 140px–70vh),
right/bottom dock flip, collapse via topbar toggle + Cmd+\ (a var-chip
click reopens — `Main.inspect` is the one entry point), follow/lock on
the live slot (locked = `applyRun` never steals focus; pins are never
touched either way), pin button promoting the live selection to a watch
card, cards individually collapsible/unpinnable, and the value-change
flash (display-hash comparison per card, 350ms inset accent). Cards
render through the same `entryFor` lookup as the live slot, so they are
live by construction — the mini-dashboard property costs zero extra
plumbing. The "not available — re-run" hint doubles as per-card
staleness, as designed. Verification honesty: `ui.fastLinkJS` green,
BuildTag bumped (`2026-08-31 inspector-dock`), served bundle + CSS
verified to carry all new classes; CLICK-THROUGH PENDING (browser
extension unavailable this session) — resize drag, dock flip, flash,
and sticky-header offsets under the new toolbar deserve an eyeball.
"Poppable" was read as collapse/expand; if a pop-out WINDOW was meant,
that is the "sidebar as tabbed panel host / separate window" item below,
still open. Later-polish items (hover peek, selection history, slice
breadcrumb) remain open as recorded.

Original design (2026-08-23): The sidebar inspector works but is rigid: fixed
27rem, right-docked only, and `applyRun` steals the selection on every
run (it focuses the run's first value — helpful once, infuriating when
watching a pinned aggregation while running unrelated cells). Two pieces,
built together — they share the sidebar restructure (`inspectVar`'s
`Option[(CellId, String)]` grows into an `InspectorState(live, pinned,
width, dock, collapsed)`).

**The dock** — resizable via a drag handle between `.main` and
`.sidebar` (width in a Var, persisted to localStorage; double-click
resets to the 27rem default; clamped ~18rem–60vw). Collapsible via a
toolbar toggle + keyboard shortcut (`Cmd+\`); a var-chip click while
collapsed reopens it, so click-to-inspect never dead-ends. Dockable
BOTTOM as well as right (`.layout` flips to `flex-direction: column`,
same handle logic on the other axis) — wide dataframes want full
window width, tall type trees want the right dock. CSS plus two or
three Vars; the once-built shell and scroll preservation are
untouched (only the sidebar container's styles change).

**Pinned watches** — the single selection becomes one "live" slot plus
a list of pinned watch cards. Chip click targets the live slot exactly
as today; a pin button in the sidebar head promotes it to a card;
cards stack, each independently collapsible/unpinnable. Auto-focus-on-
run only ever touches the live slot — pins are never stolen. Nearly
free by construction: `sidebarContent` already renders by looking up
(cell, key) in the CURRENT states on every view change, so every
pinned card is automatically live — drag a slider and pinned charts/
tables/scalars all update as the cascade lands. This is the best
UI showcase of the incremental engine (the ~50ms dashboard cascade
painting three pinned cards at once — a dashboard-lite no other
notebook can match), and the existing "not available — re-run" hint
doubles as the per-card staleness indicator for free. One-liners to
fold in once the state exists: a follow/lock toggle on the live slot
(suppress auto-focus without pinning), and a value-change flash
(~300ms accent border on a card whose value just changed — makes
reactivity visible).

Later polish pass, deliberately NOT in the first cut: hover peek on
var chips (popover with short type + truncated value; click still
sends to the sidebar), back/forward selection history in the sidebar
head, slice breadcrumb in the sticky head (`DisplayView` already
threads `slice`, only the path surfacing is missing).

Follow-ups proposed 2026-08-31 (post-ship), recommended batch = 1+2+3:
1. **Watch persistence** — pins are client-local Vars, lost on reload.
   Tier 1: localStorage keyed per workspace. Tier 2: a `watches` field in
   the workspace `layouts` so the dashboard travels with the .sc and all
   clients share it (SON format change — needs the legacy-shape fallback
   treatment; scon rejects missing fields).
2. **Bottom-dock grid** — cards as a horizontal row of tiles across the
   bottom edge instead of a stacked sidebar-lying-down; pure CSS, and
   what makes the bottom dock read as a dashboard strip.
3. **Scalar sparklines** — client-side ring buffer of a pinned scalar's
   last N values + inline SVG in the card head; scrubbing a slider shows
   the value's trajectory. No server changes (the values already arrive).
4. **Pop-out window** (the full reading of "poppable") — a second browser
   window is just another WS client and same-origin localStorage is
   shared: persisted pins + a `storage` event listener + a
   `?panel=watches` render mode of the same bundle = live dashboard on a
   second monitor, zero new server machinery. Rides on (1).
5. **Pin ergonomics** — drag a chip onto the sidebar to pin directly;
   drag-to-reorder cards; "go to cell" on the card's cellref (scroll the
   main pane to the definer).
6. **Error surfacing** — an ERRORED watch currently shows the same hint
   as a stale one; the card should show the error distinctly (states
   already carry it).

Farther out, flagged not planned: the sidebar as a tabbed panel host
(inspector / DAG mini-map / cell outline — the graph may live better
as a glanceable tab with click-to-scroll+inspect than as today's
full-layout mode; waits on the GraphView stub). Pop-out inspector
windows were considered and skipped: feasible (no CodeMirror editors
in the inspector) but needs a second render root and cross-window
state sharing — real machinery, niche payoff.

### 8. Plugin system — middlewares, widgets, UI components

Proposed 2026-08-25 (exploration; nothing committed). Guiding fact: the
Scala.js separate-compilation constraint (no ABI, whole-program linking —
two bundles cannot share Scala types, so a plugin's Laminar is not the
host's Laminar) forces every host↔plugin boundary to be JS-shaped: DOM
nodes, JSON, plain callbacks. That is the boundary you'd want anyway —
**a plugin's linking unit IS its isolation unit** — so design with the
constraint, not against it. Corollary of the display philosophy: most
plugins should ship DATA vocabularies, not UI code.

Three tiers:

- **Tier 0 — data-only.** Open the two closed enums:
  `DisplayValue.Extension(kind, payloadJson, fallback)` (the MIME-bundle
  idea made concrete; `fallback` is load-bearing — it is what caches,
  export, and plugin-less frontends render) and
  `WidgetSpec.Custom(kind, configJson, fallback)`. The managed-cell
  machinery needs NO changes: value-in-source + SetWidget already work
  for any control whose value encodes as a string. Chart proved the
  pattern (rich renderer driven by declarative payload); many "plugins"
  are then just libraries emitting payloads.
- **Tier 1 — JVM plugins** (separate compilation is a non-problem;
  delivery = `//> using dep` / BSP classpath). Seams to add: the
  `notebook-display-api` artifact (foundation — retires the `Render`
  special-case seam; discovery via ServiceLoader and/or cell-scope
  givens, which `Inspect.of` derivation half-provides already), eval
  middlewares (before/after hooks; the var-write warner is one written
  inline today; sharpest form: source preprocessors keyed by directive →
  `//> lang sql` polyglot cells with zero UI changes), input-node
  providers (a watcher/poller is a reactive var the server writes —
  plugs into the existing cascade), server endpoint/interceptor
  contributions. Price: binary-stability discipline on the API artifact
  and jsoniter schema evolution rules (Extension is the pressure valve).
- **Tier 2 — UI plugins**: pre-linked self-contained ES modules (own
  Laminar copy, ~100–300KB gz each — per plugin, acceptable for a few),
  compiled against a published FACADE api of js.native/structural shapes
  — both sides compile their own copy; JS structural interop is the ABI.
  Contract per renderer: `mount(container, payload, ctx) => handle`,
  `handle.update(payload)`, `unmount` — Laminar reactivity stays inside
  the plugin (its own Var); the host never sees a Signal. Widget plugins
  get `ctx.setValue(encoded)` → the existing SetWidget path. Theming =
  CSS custom properties + theme JSON in ctx (the ChartView precedent;
  document the token set as contract).

Isolation: TWO levels only. Same-realm `import(url)` is the default —
honest threat model: the kernel already runs arbitrary cell code, so a
workspace-declared plugin expands no trust (VS Code's position); watch
customElements collisions (namespace by plugin id). Sandboxed iframe is
the untrusted tier — the Html-display precedent plus the ALREADY-designed
postMessage→SetWidget bridge (§2) slots in as its widget path. Skip
ShadowRoot-as-a-tier (style-only) and workers/compartments (no DOM).

Packaging: one maven coordinate = JVM jar (manifest + tier-1 hooks) with
the linked JS bundle as a resource, served at `/plugins/<id>/bundle.js`
(the vega/CodeMirror vendoring pattern — offline + assembly-jar safe).
Declared per workspace via a directive (`//> using notebookPlugin …`) so
plugin-set changes ride the existing toolchain-change machinery and the
workspace file records its plugins (composes with the §4 lockfile).
Renderer lookup must fall back on unknown `kind`, never fail — that one
rule buys forward-compat, cache replay, and frontend degradation.

Deliberately NOT: shared-Scala-types UI plugins (relinking the host UI is
a build-time feature, fine for first-party components only); Extension
payloads degrading into "HTML with extra steps" (per-kind declarative
contracts, same argument that won for charts); a permission system for
same-realm plugins (trust is workspace-level; untrusted → iframe tier).

**The JS host API — shared state and channels (added 2026-08-25).**
Two deliberately DISTINCT constructs, not one message pipe (the Comm
mistake ipywidgets inherited: state sync, progress and RPC sharing one
semantics-free channel):

- **Shared state = reactive vars, exposed to JS.** Everything needed
  already exists on the var: DAG-visible writes (cells react by ordinary
  cascade), change-detection convergence + the divergence error, cache
  exclusion for readers, inspector visibility (plugin state is a managed
  cell — debuggable for free). Symmetry: a widget is a var the UI control
  writes; an input node, one the server writes; `Vars.set`, the kernel;
  this API adds the plugin as a fourth writer of the SAME primitive.
  Discovered requirement: client-writable vars need a CODEC (a JS write
  arrives as JSON; kernel values are arbitrary JVM objects) → a
  `Vars.shared(name, init)(using ReadWriter)` variant — the same codec
  the persistent-vars design needs, so persistence and JS access collapse
  into one declaration.
- **Channels = ephemeral kernel→UI streams.** `Channels.post(name, json)`
  streamed mid-eval exactly like StdoutChunk (typed), arriving as
  `WsEvent.ChannelMessage` dispatched to subscribers. Never cached, never
  replayed, invisible to the DAG — which is precisely what keeps the
  sidecar cache honest (channel traffic can never feed an evaluation).
  Deliberately NO UI→kernel messages and NO kernel-side handlers: "kernel
  code only runs inside cell evaluations" is load-bearing (Jupyter's
  out-of-band comm handlers are where its state bugs live). Anything the
  UI wants to tell the kernel is a var write; RPC-shaped needs dissolve
  into var → cascade → fresh Extension payload → `handle.update` (better
  than RPC: coalesced, declarative, graph-visible). On-demand reads
  without evaluation: generalize the FetchSlice path.

The ctx surface (per-plugin instance, capability-scoped — no
`window.notebook` global; the iframe bridge's "host attaches the sender
id itself" principle applied everywhere): `state.workspace/onChange/
slice`, `widgets.value/set` (rides SetWidget, coalescing free),
`vars.read/write/onChange` (Vars.shared only), `channels.subscribe`,
`run`. Everything is a thin wrapper over the existing HTTP+WS protocol —
so a second frontend gets identical capability by speaking the protocol,
and the iframe postMessage bridge stops being its own design (it is ctx
marshalled over postMessage). Version the ctx from day one. Watch:
JS var writes need the SetWidget drainer's latest-wins coalescing;
channel posts need stdout-style bounded buffering (opt-in latest-wins
"gauge" mode).

Staging: `notebook-display-api` first (already on the roadmap) →
Tier 0 cases + fallbacks → ESM renderer registry → iframe tier last (its
transport is already designed). The JS host API threads through: vars
first (`Vars.shared`, unlocking persistence at the same time), channels
after (StdoutChunk generalization), ctx facade with the Tier-2 registry.

### Use cases — where the engine should be great

Recorded 2026-08-23, to steer demos and priorities. The engine's
distinctive properties — typed cells with real compiler tooling, the
reactive DAG with ~50ms cascades, values-as-data with the sidecar
cache, BSP access to a real project's modules — each unlock a
different family. Grouped by what's missing; ranked bets at the end.

**Pattern check that held for every strong case: it leans on the
reactive cascade or the typed tooling (usually both).** Cases leaning
on neither — generic Python-style data science, ML training — are
Jupyter-ecosystem territory; don't chase them.

Great TODAY (everything needed is shipped):

1. **Codebase scratchpads / bug-repro worksheets** (the BSP angle) —
   likely the biggest. A persistent, saved REPL against your own
   modules: probe an API, reproduce a bug with real code, commit the
   worksheet next to the fix (`bugs/issue-123.notebook.sc`); a
   teammate opens it and sees cached outputs before re-running.
   Nothing else offers this for Scala (Ammonite sessions die, test
   files are ceremony), and the type inspector + hover + upcoming
   cross-cell go-to-def (§6) are exactly the interrogation tools.
   Missing: nothing — just a proving demo in a real repo (this one:
   pleasingly self-hosting).
2. **Parameter-driven modeling ("Excel with types")** — the finance
   dashboard generalized: sliders/forms → model → charts/tables
   recomputing live at ~50ms. Loan amortization, option pricing,
   capacity planning, Monte Carlo with a seed widget. Excel has
   liveness without abstraction; Jupyter has abstraction with
   batch-feeling re-runs; we have both, and pinned watches (§7) make
   it a literal dashboard. Missing: a second, public-facing demo in
   `demo/`.
3. **Rules authoring with live preview** — the categorisation worksheet
   generalized: any "rules + data → preview the outcome" loop
   (pricing rules, alert thresholds, log-parsing patterns, data
   validation). Form widget holds the rule, table shows what it
   matches, submit commits atomically — replaces a Retool-style
   webapp or a compile-run-squint loop.
4. **Teaching Scala 3 / interactive library docs** — the type
   inspector is a teaching instrument (what the compiler infers for
   match types, tuples, givens is normally invisible); a library
   ships a `tour.notebook.sc` where readers tweak widgets. Missing:
   markdown cells (§3) to really sing.

Unlocked by INPUT NODES (next-up item 3):

5. **Live ops dashboards + executable runbooks** — a timer node
   polling a metrics endpoint or a watcher on a log dir, cascading
   into frames and charts, widgets selecting environment/service.
   Runbook variant: incident-response steps as real typed commands
   with cached outputs — can't rot like wiki runbooks. Everything
   downstream of the input node already exists; this is the killer
   justification for building them.
6. **Log/data forensics** — watcher on a file/dir, parse into
   frames, slice with widgets, chart timelines. The stdout tail
   streaming + cancellation story already handles big scans.

Unlocked by EXPORT (§4):

7. **Automated, reproducible reports** — the server is already
   driven headlessly over HTTP; add static HTML export + lockfile
   and cron re-runs a worksheet into a self-contained page (monthly
   finance, benchmark trends, data-quality summaries). The sidecar
   cache keeps the page honest about what was computed.
8. **Graduation pipeline prototyping** — explore ETL messily, then
   export the DAG in topo order as a scala-cli script when it
   hardens. Typed cells mean the graduated code actually compiles —
   the notebook as a starting point, not Jupyter's dead end.

**Ranked bets** (distinctiveness × how little is missing): #1
codebase scratchpads — shipped, needs only the demo worksheet; #5
ops dashboards — broadens the audience beyond data work and
justifies input nodes; #2 modeling — proven by the finance dashboard,
needs the public demo.

### Opportunistic / hygiene

- Graph layout is still a stub (`.graph` CSS, `GraphView`); an interactive
  DAG view makes the reactive model visible.
- ~~Deps classpath hygiene~~ DONE 2026-08-19: `DepResolver.resolve` filters
  transitive scala3-library/scala-library jars out of resolved deps — the
  kernel's own stdlib is canonical.
- `//> using scala` bridge path still compiles cold per-eval (see the
  resident-compiler notes below); would need a resident shim inside the
  isolated classloader.
- ~~Kernel bookkeeping is now the largest per-eval term for trivial cells~~
  FIXED 2026-08-21: bookkeeping fell **~92ms → ~1ms** (trivial eval 106ms
  → 17ms total; dependent-cell tick 122ms → 28ms — `Bench.scala` in
  kernel/test is the measurement harness, `./mill kernel.test.runMain
  notebook.kernel.Bench`). The whole overhead was the TASTy round trip:
  `TastyBindings.readMembers` spun up a fresh TastyInspector context —
  and re-scanned the entire classpath — per eval. Members are now
  collected DURING the resident compile by a phase appended to the
  frontend (`MemberExtractionPhase`, walking exactly the trees the
  pickler writes; dotc instantiates phases per compile plan, so the
  armed/collected state lives in a shared `MemberCollector`). The
  quotes-level `TastyBindings` remains as the fallback (phase failure,
  same-version bridge compiles); custom-VERSION cells stay parse-level as
  before. Remaining per-eval floor is the warm compile itself (~15ms);
  DepScan/wrapper IO/display capture are noise (~1ms together).

---

## Worksheet-script notebook format — a notebook IS a `.worksheet.sc` (design 2026-12-01)

**Status:** staging steps 1–4 (loader, duplicate-name error,
`notebook.api` widgets + companion state file, write-back + file
watching) and `--cwd` shipped 2026-12-01; the converter is design
only. Decisions marked DECIDED are Jamie's; the rest are
recommendations or open.

### What prompted it

Jamie wants to do Advent of Code in the notebook. His repo layout
(`github.com/bishabosha/advent-of-code-2025`): a scala-cli project,
one file per day exposing `solve1/solve2(input: String)`, inputs in a
gitignored `inputs/<year>_day<NN>[_suffix]`. The first proposal — keep
solutions as project files and sit a `.notebook.sc` on top via `--bsp` —
was rejected: **the solutions should be the notebooks**. That rules out
the SON workspace file as the primary format, because it is not something
you can run, diff comfortably, or edit in an ordinary editor.

Requirement: one file that is an ordinary executable Scala script, and
becomes live and interactive when opened in notebook.sc. Widgets are
ordinary-looking code that becomes live under the notebook kernel.

Prior art for exactly this shape: marimo (reactive Python notebooks stored
as runnable `.py`; UI elements take their defaults in script mode) and
Pluto.jl (reactive notebooks stored as plain Julia files).

### The format: enhance `.worksheet.sc`, don't invent one

A `// %%`-marker script format was sketched first and dropped in favour of
the existing worksheet format, because that gives three tiers from one
file instead of two:

| Opened with | Behaviour |
|---|---|
| `scala-cli run day01.worksheet.sc` | runs top to bottom; only `println` output |
| Metals / IntelliJ / any tool on `WorksheetEvaluator` (scala3#27007) | inline text result per statement |
| notebook.sc | live cells, widgets, tables, charts |

Verified 2026-12-01: scala-cli 1.19.0 runs a `.worksheet.sc` as a script
today. It emits an `E230` warning on every run — the dot in the file name
yields a generated object `day01$u002Eworksheet_sc` — worth an upstream
scala-cli fix.

This reframes scala3#27007 (assessed below, under the cold-compile
section): still not the engine, but it is the **compatibility target** —
a notebook.sc file must stay a valid worksheet that the standard
evaluator can run. Its evaluator resolves `//> using dep` itself, so the
runtime library can be declared in the file.

**DECIDED: this is intended to become official one day**, not stay a
notebook.sc convention. Consequences for every choice below:

- Each convention must degrade gracefully — a tool that knows none of
  them still sees a valid worksheet.
- Rules must be specifiable from the parser alone (no notebook.sc
  internals), so Metals and the scala3 evaluator could implement them.
- Comment syntax is designed with those tools in mind, and kept minimal.
- No rule may require a tool to rewrite the user's code.
- The runtime library must be small and tool-neutral.

### Cells

- **A cell is a blank-line-separated group of top-level statements.** No
  new syntax; "top-level" is decided by the parser, so a blank line
  inside a `def` body does not split a cell. One cell per statement (how
  worksheets display results) was rejected as too granular — each cell
  compiles as its own `Cell_<id>` object.
- **Display:** the notebook shows the last expression of each group, as
  now. Worksheets promise a value per statement, so this is a subset of
  the format's promise rather than a departure. Under plain scala-cli a
  bare trailing expression is evaluated and discarded — answers wanted
  from a script run need `println` or a `val`.
- **Scoping:** unchanged. Notebook-order scoping (a binding is visible
  only below its definer) is already how a script reads.
- **Identity:** a cell's id derives from the first name it defines, with
  a positional/content fallback for cells that define nothing. An
  optional comment above a group can pin an id/title when needed
  (syntax OPEN — see "Authored vs volatile" below).
- **`//> using` directives** stay at the top of the file, as scala-cli
  and the worksheet evaluator expect; the notebook already resolves them.

### Duplicate names — DECIDED: an error, in BOTH formats

A top-level name defined in two cells is rejected, in worksheet-script
notebooks **and** in the existing SON `.notebook.sc` format.

Reasoning: the three tiers disagree on redefinition — script wrapping
makes a duplicate top-level definition a compile error, while a
REPL-based evaluator lets the later one shadow. The only portable subset
is "no duplicates". Applying it to the SON format too keeps one scoping
rule across the project rather than a per-format one.

This CHANGES earlier behaviour, where "nearest-above wins" let a lower
cell shadow an upper one. OPEN: names brought in by imports — proposal
is to leave those to Scala's own shadowing rules, since a script
behaves that way too.

SHIPPED 2026-12-01 (`server/DuplicateNames.scala`,
`CellScan.definitions`, `DuplicateNamesSuite`; proven live over the
HTTP API). How it works, and the choices made:

- **Enforced server-side, from sources alone** — the server holds every
  cell's source, so never-run cells are covered too. The kernel is
  untouched: driven directly it still shadows, and the nearest-above
  machinery stays (harmless, and still what orders imports).
- **Run time: the LOWER definer fails**, before reaching the kernel,
  with an error naming the cell above. The upper definer stays valid.
- **Editor: an error on the name in BOTH cells** (`/api/diagnostics`),
  "already defined above in cell X" / "also defined below in cell Y" —
  either end is a reasonable place to fix it. Checked against the
  unsaved editor contents.
- **By plain name, across kinds.** `class A` in one cell and `object A`
  in another clash (they would silently not be companions), and so do
  `def f(x: Int)` / `def f(s: String)` in different cells — stricter
  than a script, which would overload them. Deliberate: one simple
  rule; split-cell overloads were shadowing before, never overloading.
- Covered: vals, vars, defs, objects, classes, enums, type aliases,
  named givens, managed-cell exports (a widget name vs a definition),
  and pattern-bound variables (`val (a, b) = …` — `CellScan.defs` now
  sees these too, which also improves probe-context name resolution).
  Not covered: extension methods; anonymous givens and `val _` define
  no name.
- Definition scans are memoized per source: the check consults every
  cell above on every evaluation and must not cost a widget tick a
  parse per cell.
- Audit before flipping: none of the five `demo/` notebooks defined a
  name twice. Known gap: a cell that becomes a duplicate because a cell
  ABOVE it was edited keeps its old state until it next runs (the
  editor diagnostic shows at once).

### Widgets as ordinary code

```scala
//> using dep io.github.bishabosha::notebook-api:<version>
import notebook.api.*

val suffix = select("", "example")
val input  = os.read(os.pwd / "inputs" / s"2026_day01$suffix")

val part1 = solve1(input)
println(part1)
```

- Outside the notebook, `select(...)` / `slider(...)` return their
  declared default; displays and charts print text or do nothing.
- This inverts today's model, where the declarer never sees the value
  (it lives in a managed cell, keeping the declarer off the drag path).
  Resolution: the loader **lifts each top-level `val x = widget(...)`
  statement into its own managed cell**, so a tick still re-runs one
  tiny cell and dependents re-run without recompiling. The widget's name
  is the `val` name — no string name argument.
- Restriction that follows: a widget must be its own top-level `val`,
  not nested in an expression.
- The runtime library is the standing **`notebook-display-api`
  artifact** — scripts need it as a dependency anyway, and it retires
  the `kernel/Render.scala` special-casing. It must have a non-kernel
  mode (defaults + text output).
- OPEN: `ButtonHandle.pressed` / `FormHandle.submitted` have no obvious
  script-mode meaning; proposal `false`. Reactive vars are plain
  in-memory vars outside the notebook.

### Where the current widget value lives — literal write-back REJECTED

Rewriting the default literal in the script when a slider moves was the
first recommendation and Jamie rejected it as problematic. Agreed, on
reflection: the argument may not be a literal; it conflates "declared
default" with "current value"; it makes a tool rewrite user code on
every interaction (which an official format should never require); and
it fights with an editor that has the file open.

So: **the source declares the default; the current value is notebook
state.** Plain scala-cli and standard worksheet tools always run with
defaults — accepted. Two places the state could be persisted, both
raised by Jamie:

1. **Companion file** beside the worksheet. Holds widget values plus
   the other notebook-only state (layout, pinned watches, collapsed
   cells). Recommended:
   - interaction never touches the source file, so no reload loops with
     an open editor and no diff noise in the code;
   - a spec for the worksheet format needs no value-comment grammar;
   - it is close to what exists — effectively today's SON workspace
     reduced to managed-cell values and UI metadata.
   The file name must NOT end in `.sc`/`.scala`, or scala-cli will
   compile it. Whether it is committed is the author's choice.
2. **Marker comment** in the worksheet (a comment on or above the widget
   line carrying the current value). Single self-contained file — you
   can share one file with its state — but the tool writes into the
   source on every interaction, formatters may move the comment, and
   the official format would have to specify the comment grammar.

**DECIDED 2026-12-01 (Jamie): the authored-vs-volatile split.**
*Volatile* state (widget values; later layout, pinned watches, collapsed
cells) goes in the companion file. Marker comments are for *authored*,
rarely-changing metadata only (a cell title or pinned id — written by
the user, or once by the tool). Companion file SHIPPED same day (widget
values) — see staging step 3. Marker-comment SYNTAX is still open;
nothing needs it yet.

Engine consequence of moving the value out of source: a managed cell's
source `val n: Int = 4` is what makes hashing and the output cache work
unchanged. As built, that is KEPT: the managed cell still exists in the
live workspace with the value in its source — it is simply not part of
the worksheet's text, and its value is what the companion file
persists. So `SetWidget`, hashing, caching and the UI are all
unchanged.

### External edits and write-back — SHIPPED 2026-12-01

The file is edited in ordinary editors (Metals support, readable diffs)
AND in the notebook, so both directions exist and have to be reconciled.
Proven live over the HTTP API and the events WebSocket; the UI's handling
of the new event was NOT seen in a browser (extension unavailable that
day) — it compiles and the bundle is served, no more than that.

**Write-back (save).** `WorksheetScript.layout` records where each cell
sits in the text; `render` writes the user's cells back into it.
- An untouched cell and its surroundings survive byte for byte: the
  separator between two cells that were neighbours is kept (so is the
  text before the first and after the last cell). Anywhere else — a new
  cell, a moved one, a removed neighbour — one blank line, the format's
  own rule.
- After writing, the notebook re-reads its own output and adopts what
  the FORMAT makes of it: a cell edited to contain a blank line is now
  two cells, a widget gets a cell of its own, a comment-only cell joins
  the cell below. The notebook never holds a structure the file cannot
  express.
- Not representable: an empty cell (not written; stays in the notebook)
  and a text cell — prose becomes a `//` comment block on save, and from
  then on is a comment (CellKind.Text is lost). Markdown cells (§3) need
  their own answer here; a marker comment is the obvious candidate.
- Managed widget cells are never written; their values go to the
  companion file as before.
- `--file` may name a worksheet that does not exist yet: the notebook
  starts empty and saving creates it.

**Watching.** `WorksheetWatcher` polls the file (400ms; a change is
acted on once the text is stable for two polls, so a half-written file
is never loaded — and the JDK watch service is itself a slow poller on
macOS). `--watch run|reload|off`, default `run`: reload, then re-run the
cells the edit touched (cascading as usual). `reload` leaves them stale.

**Reconciling the two — `WorksheetSync.merge`, a three-way merge by
cell** over (base = last agreed text, mine = notebook, theirs = disk):
*everything follows the disk, except cells the notebook has changed and
not yet saved — those the notebook keeps.* A cell changed on both sides
is a conflict: the notebook's version stays (the one with nowhere else
to live; the disk's is still in the file) and the cell is named in the
notification. Order follows the disk. This was the OPEN conflict
question; the alternatives considered were "disk wins" (silently loses
typing) and "stop following the file while anything is unsaved" (the
notebook goes deaf after one keystroke).
- Save checks the file first and merges anything unseen. If that finds a
  conflict it writes NOTHING and fails with a message saying so; saving
  again overwrites. Explicit, with no flag or UI change.
- The browser's editor buffers are a second place unsaved text lives:
  on `WsEvent.WorkspaceChanged` the UI re-fetches the workspace and
  keeps a buffer only if it holds an edit of the user's own (an
  untouched buffer still shows the OLD text; folding it over the
  snapshot would hide the change and push the old text back on the next
  run). `WorkspaceChanged` is a NEW wire event — UI rebuilt, codec
  round-trip in `WsEventSuite`.

**Identity across re-reads** (`assignIds` against known cells) decides
whether an edit keeps a cell's outputs, session state and widget cells:
exact text first; then a shared DEFINED NAME ("this is that cell,
edited" — so a line added above `val input = …` does not make it a
different cell); otherwise new, never reusing a known id. Unnamed cells
(bare expressions) therefore lose their identity when edited.

General fixes this forced:
- **A cell not current in the session has its dependencies seeded from
  its source before it runs** (`seedDependencies`, memoized). Recorded
  edges only describe the last evaluation, so a cell typed into a new
  notebook, or added by an outside edit, had none: running the second
  cell of a fresh notebook failed with "Not found" unless the first had
  been run by hand. Applies to both formats.
- Cells that read from a cell which vanished are re-seeded and re-run
  (their edge went with it).
- A trailing comment block after a blank line is its own cell, like the
  header.

OPEN: a rename on disk (`val a` → `val b`) is a remove plus an add, so
dependents error until edited — correct, but a rename-aware match would
be kinder. Watching the files a worksheet READS (the `inputs/` listing)
is still the input-node item, not this.

### Existing SON format

`.notebook.sc` (SON) stays readable; format is detected by content.
Provide a converter to worksheet-script. It also gains the
duplicate-name error above.

### Advent of Code specifics

From `adventofcode.com/2026/about` and Jamie's 2025 repo:

- Puzzle inputs and text must not be committed, so no "paste input"
  widget whose value would be persisted — inputs stay as files in the
  gitignored `inputs/`. The `.cache/` sidecar holds outputs (answers,
  anything displayed from the input): the AoC repo needs `*.cache/` in
  its `.gitignore`.
- Input choice is a `select` over the `inputs/` listing by the
  `<year>_day<NN>[_suffix]` convention. A `Widgets.file` helper would
  only be a nicety.
- **Pasting an input** (2026-12-01): a form with a `file` field and a
  multi-line `text` field, and a cell that writes on submit and then
  empties the box through the handle —
  `if pasteH.submitted && paste.text.nonEmpty then { os.write.over(…);
  pasteH.set("file" -> paste.file, "text" -> "") }`. Only new piece:
  `Widgets.field.textArea` (`FieldSpec.TextArea`; a single-line input
  flattens pasted line breaks), plus large widget values going over HTTP
  instead of one WebSocket frame. The emptying is what keeps the pasted
  text out of the managed cell's source and so out of the `.state` file.
  A dedicated `textFile` widget kind (server writes the file, value never
  in source, script mode reads the file) was built first and DROPPED at
  Jamie's call as overboard — the form composes from what exists. Its
  one advantage is gone with it: the form is `notebook.kernel.Widgets`,
  which scala-cli does not have, so a worksheet containing the paste
  form does NOT run as a script (forms in `notebook.api` remain open).
- **Kernel working directory** (Jamie, 2026-12-01: it must be settable
  from where the notebook is started, or by configuration). SHIPPED same
  day: `--cwd <dir>` sets it; without it a worksheet script uses the
  directory the server was started from (what the same file sees under
  `scala-cli run`, so both read the same relative paths), while a SON
  notebook keeps its own directory (the demos read data files beside
  them). Proven live: a worksheet in `scala/` read `inputs/…` from the
  repo root via `os.pwd`. Under `./mill server.run` the start directory
  is THIS repo's root, so pass `--cwd` in development; the dist jar
  inherits the shell's directory.
- `inputToday()` in his `challenges.scala` does not use the working
  directory: it is `inline` and resolves both the day and the inputs
  path from the calling SOURCE file (`sourcecode.File`). From a cell
  that only works if the kernel compiles cells under the worksheet's
  real path — believed feasible, UNVERIFIED. Until then a worksheet
  reads `os.pwd / "inputs" / …`. Real paths would also make diagnostics
  point into the file.
- Later, not part of the format: a grid display (many puzzles are
  grids; his `Grid` is an opaque `IArray[IArray[Char]]`, so it needs a
  `ValueDisplay` given or a helper, not type detection), and runtime
  charts across days (every puzzle is said to be solvable in ≤15s).
- The site answers "should I use AI to solve the puzzles" with "No" —
  tooling work here, not puzzle solving.

### Staging

1. ~~**Read-only loader**~~ SHIPPED 2026-12-01 — `server.run --file
   <x>.worksheet.sc` opens a worksheet, splits it into cells by the
   blank-line rule, and runs it live. No write-back, no widget lifting.
   `server/WorksheetScript.scala` + `WorksheetScriptSuite`. Proven live
   over the HTTP API on a synthetic AoC-shaped day (directive header,
   input read from `inputs/`, a `def` with a blank line in its body,
   `println`, trailing expression): the same file printed the same
   answer under `scala-cli run`. What it settled:
   - **Comments** attach to the statement they sit beside; in the gap
     between two statements, text before the first blank line belongs
     to the cell above and everything after it to the cell below. A
     comment/directive block before the first statement, separated by a
     blank line, is its own (comment-only) cell — the `//> using`
     header. Blank lines inside block comments do not split.
   - **Edges must be seeded.** A SON workspace carries the edges of its
     last evaluation; a worksheet has none, and with an empty DAG
     running a cell did NOT run the cells above it ("Not found: turns").
     The loader now seeds parse-level edges (nearest definer above of
     each mentioned name — over-approximate; real dependencies replace
     them at first evaluation).
   - **Save** at this step wrote the output cache only — rendering the
     workspace over the file would replace the script with SON.
     (Superseded by step 4: save now writes cells back into the text.)
   - **Ids from the first defined name** read oddly for multi-definition
     cells (a cell `val suffix…; val input…` is `suffix`). Fine for now;
     revisit with the metadata-comment decision.
   - Not yet checked: a real AoC day from Jamie's repo, and whether
     cells can compile under the worksheet's real path (`inputToday()`).
2. ~~Duplicate-name error, both formats~~ SHIPPED 2026-12-01 — see
   "Duplicate names" above. `--cwd` shipped alongside.
3. ~~Runtime library with script-mode defaults; widget lifting; state
   persistence~~ SHIPPED 2026-12-01 for select / text / slider. Proven
   live over the HTTP API on an AoC-shaped worksheet (a `select` over the
   `inputs/` listing + a slider): widget changes cascade, save writes the
   companion file and leaves the worksheet byte-identical, a restart
   restores the picks, and the same file under `scala-cli run` prints
   the defaults' answer.
   - **`api` module → artifact `io.github.bishabosha::notebook-api`
     0.1.0** (`notebook.api.{select, text, slider}`), dependency-free.
     Each call returns its normalized default; a host can install a
     listener (`NotebookHost.install`) and is told each declaration.
     NOT PUBLISHED — `./mill api.publishLocal` is Jamie's call, as are
     the coordinates. Until then scala-cli needs `--jar`. Display types
     have not moved here yet (the `notebook-display-api` TODO stands).
   - **The kernel is the host.** A declaration is named after the
     cell's one top-level val and reported like any `Widgets.*`
     registration, so the EXISTING managed-cell machinery does the rest:
     `val file = select(…)` (cell `file`) gets a managed cell
     `file--file` with source `val file: String = "…"` right below it.
   - **The shadow pair.** Declaration and managed cell define the SAME
     name; the managed cell, being nearest above, is what cells below
     see. So the declarer still never holds the live value (it is off
     the drag path, as with `Widgets.*`), and no kernel, protocol or UI
     change was needed. The pair is the one sanctioned duplicate name
     (`DuplicateNames`), and a probe never inlines a declaration beside
     its managed cell (`ProbeContext` — it would double-define).
   - **A widget must be alone in its cell.** Other statements in the
     declaring cell would see only the default, so the loader lifts
     `val x = select|text|slider(…)` (bare or `api.`-qualified) into its
     own cell regardless of blank lines. That is a syntactic guess —
     harmless when wrong (an unrelated `select(…)` just gets its own
     cell). A widget that still shares a cell (possible in the SON
     format) is inert and the cell carries a warning saying so.
   - **`//> using dep …notebook-api…` is host-provided**: the server
     never resolves it (the kernel's copy is the live one), which also
     lets a worksheet open before the artifact is published.
   - **Companion file `<file>.worksheet.sc.state`** — SON,
     `(widgets = Vector((name = …, value = …)))`, written on save, read
     when a managed cell first materializes (invalid values fall back to
     the default).
   - Fixes this forced, all general: (a) evaluating a cell now also
     brings up its managed cells — a reader reached first would
     otherwise bind the declaration's default and never hear a change;
     (b) when evaluation corrects a cell's edges, its result is stored
     under the NEW hash — the mid-run `refreshStates` in widget
     reconciliation was marking just-evaluated cells Stale; (c) a
     changed declaration keeps the current value when it is still valid
     and the default is unchanged — a `select` over a directory listing
     gains a file and the pick survives (it used to reset).
   - Found in first real use (2026-12-01): clients were never told when
     a re-evaluated declaration changed a widget's SPEC — a select's
     options stayed as first rendered (the old reset-on-change at least
     pushed a source change; keeping the value pushed nothing). Widget
     reconciliation now publishes `WorkspaceChanged` when a spec changes
     or a widget is dropped; the UI re-fetches and rebuilds the control.
   - Slider-drag backlog (2026-12-01, first real use): measured on a
     scratch copy, a 2s / 120-step drag ran the slider → table → chart
     chain 88 times and the server was done 4ms after the last value —
     but that pushed 704 `CellUpdated` events (1.9MB), and the browser
     redrew every table and chart for each. The backlog was entirely
     client-side. Fix: the UI applies cell lifecycle events at most once
     per animation frame, newest per cell (a superseded result is never
     drawn; a frame callback only fires once the previous redraw is done,
     so the rate adapts to how slow the charts are), and a drag sends at
     most one value per frame. NOT seen in a browser. If it is still too
     much: pace the SERVER by client acknowledgement instead of running
     every coalesced value.
   - Not done: buttons and forms in `notebook.api` (script-mode meaning
     still open); the UI was not looked at in a browser this round
     (nothing in it changed — widgets render through the existing
     managed-cell path); the declaring cell's own binding shows the
     default in the inspector, which may confuse.
4. ~~Write-back of cell edits + file watching~~ SHIPPED 2026-12-01 —
   see "External edits and write-back" above.
5. Converter from the SON format.

---

## Everything is a reactive var (design + build 2026-12-01 — SHIPPED)

**Status:** all five stages shipped the same day (see Staging). Items
marked DECIDED are Jamie's. Supersedes the managed-cell pattern of §2 and
the "shadow pair" of the worksheet-script format, both now deleted.

### The problem that prompted it

Jamie, from the first real worksheet (the AoC paste form): **a smart
cell has no visible value definition in the source, so the file does
not compile.** `Widgets.form("paste")(…)` puts the name in a string; the
`val paste` that other cells read exists only in a managed cell inside
the running notebook. A worksheet using it is not a complete program.
(`notebook.api`'s `val n = slider(…)` already avoids this — the
declaration is the definition — but only for scalars, and only by
having a managed cell shadow it.)

### The model

- **DECIDED: everything is a reactive var.** One primitive — a typed var
  with a visible `val` definition. A widget is a var the browser writes;
  a form is a var holding a named tuple; an input node (file watcher,
  timer) is a var the server writes — which is how "Next up" item 3
  already describes it.
- **DECIDED: tuple-valued vars are read through `scala.Selectable`.** The
  wrapper has `type Fields = <the named tuple>` and `selectDynamic`
  returns the current value from the kernel's store:
  `val paste = form((file = text("day01"), body = textArea()))`, then
  `paste.body`. The wrapper is a live view of kernel state, not a copy.
- **DECIDED: var state is serialized with a SON `ReadWriter`.** One
  mechanism for three jobs: persistence (the companion `.state` file is
  already SON), folding a var's value into the hashes of the cells that
  read it (so they stay output-cacheable — today var cells and all their
  dependents are excluded from the cache, which with everything a var
  would be most of a notebook), and the wire value the UI's control
  shows. This is the "persistent reactive vars: needs only a scon
  ReadWriter" thread, now load-bearing. Consequences to check: scon
  0.4.3 has named-tuple schemas internally, but whether a `ReadWriter`
  is given for a named-tuple TYPE was not verified; and `notebook-api`
  stops being dependency-free (it would depend on scon).
- Outside the notebook a var is a plain holder of its initial value, so
  the file compiles and runs; "was it submitted" is false and writes
  from code are local.

### The one new mechanism: telling reads from writes

Today a var is deliberately split across two cells — readers use the
exported value (and re-run on change), writers use the handle (and do
not) — which is what stops a cell that updates a var from re-running
itself. With one `val`, every use is a dependency on the same cell.
**DECIDED (Jamie, 2026-12-01): two mechanisms, one per verdict** — the
engine already gives every cell two verdicts per cascade, and a var
splits along exactly that line:

- **Recompile — static.** Which cells still COMPILE when a declaration
  changes (a var's type, a form's fields) is a compile-time question,
  and the existing machinery already answers it: referencing `paste` is
  using a member of its declaring cell, so the API hash decides. Nothing
  new is needed here.
- **Re-run — dynamic.** Which cells must RUN again when a var's VALUE
  changes is decided by what actually read it: `get` (and a field read
  through `Selectable`) records (evaluating cell → var) in the store; a
  change re-runs those cells. `peek` / `update` / `set` record nothing,
  which is what keeps a writer from re-running on its own write. Exact
  for conditional reads and for vars that are passed around.

(How this was reached: run-time tracking was proposed first; Jamie asked
why it needed to be dynamic; a fully static read/handle/escape
classification in the extraction phase was drafted in reply; Jamie then
drew the line above. The static draft is dropped — its escape rule was
the weak part, and the compile-time half it wanted is the API hash.)

One hole the dynamic half must close: a cell that has not executed in
this session — restored from the output cache, or never run — has
recorded no reads. PROPOSED: the read set is part of a cell's result.
It is saved with the cached output, as (var → hash of the SON value
read). That is the same record the cache needs anyway to know a cached
output is still valid for the vars' current values, so one thing does
both jobs: a cached cell is current iff every var it read still hashes
the same, and a var change marks exactly the cached cells that read it.
A cell that has never run has no output to be stale.
CONFIRMED (Jamie), with the write policy: **nothing is flushed per
change.** Read sets and var values live in memory during a session and
reach disk only on save — which is already how the output cache and the
companion `.state` file behave — so a slider drag writes nothing, and
whatever coalescing applies to var writes applies unchanged.

### What it deletes

Managed cells: `managedBy` / `widget` / `registeredUnder` on `Cell`, the
`<owner>--<name>` ids, the generated one-line source the UI parses for
a value (`sourceFor` / `parseValue` — the wire format that twice had to
be treated as UI contract), SetWidget as "rewrite source + run", widget
reconciliation, and from 2026-12-01 the declaration/managed-cell shadow
pair with its duplicate-name exemption and probe-context special case.
Controls render on the declaring cell from a registry of vars.

### Costs, stated plainly

- Scalars read as `bucketSize.get`, not a plain name — there is no
  keeping the plain name without an invisible definition.
- It rewrites the smart-cells layer across kernel, server, protocol and
  UI: the largest change since the incremental engine.
- Script and notebook differ on writes: immediate for the lines below in
  a script; applied after the cascade, re-running readers, in the
  notebook.
- A closure capturing a var and called later sees the then-current
  value, not the value at definition.

### OPEN

1. ~~Scalar read syntax~~ DECIDED (Jamie): **`.get`**. It is the TRACKED
   read (the reading cell re-runs on change); the existing `peek` stays
   the untracked one, for writers. (`Vars.get[A](name)`, the by-name
   static the managed cells call today, goes away with them.)
2. ~~The dependency rule for vars~~ DECIDED: static for recompile,
   dynamic for re-run; read sets saved with cached outputs, on save
   only (above).
3. `submitted` / `pressed` → ONE observation on any var. Jamie's
   direction (2026-12-01), from Airstream's transactions: a cell running
   in response to a var's update can observe that it is part of that
   var's update TRANSACTION, and the same check hands over the current
   value. This is the project's own framing already ("one cascade = one
   transaction over a root set"), given a user-facing form. PROPOSED
   shape, not confirmed: a query, not a callback — a cell re-runs, so
   registering an observer on each run would pile up; the equivalent is
   `x.updated: Option[A]`, `Some(value)` exactly when this run belongs
   to a transaction that wrote `x` (name open: it sits beside the write
   op `update`). Outside the notebook it is always `None`.
   `paste.updated.foreach(p => os.write.over(inputs / p.file, p.body))`.
   DECIDED (Jamie, same day):
   - **Two kinds of read.** The check must itself subscribe the cell
     (else it would never run to observe anything): `get` subscribes to
     the VALUE (re-run only when it changed — the existing convergence
     rule), `updated` subscribes to WRITES (re-run on every write, same
     value or not). Airstream's signal / event split. It retires the
     "intent widgets bypass the echo-skip" special case: a button is a
     var whose writes are the event, with no counter.
   - **Writes from code count**, like any other writer's (as in
     Airstream) — one rule for browser, server and code. Consequence: a
     cell that observes a var and then writes it (emptying a paste box
     after saving) sees its own write as a second transaction and must
     guard (`if p.body.nonEmpty`). Still to work out: how the existing
     write-cycle error tells such a settling follow-up from a real loop
     — presumably as now, by the second run not writing again.
   Still open here: the name (`updated` vs the write op `update`), and
   several vars written in one transaction (a form; code writing two
   vars) — proposed: one cascade, `updated` is `Some` for each.
4. ~~Where a control renders~~ — settled for now by presenting vars to the
   unchanged UI as view-only widget cells (staging step 3).

### Staging (proposal)

1. ~~`get` and `updated` on the EXISTING var handle~~ SHIPPED 2026-12-01
   — nothing else changed, so the model can be tried in a notebook
   today: `val counter = Vars.reactive("count", 0)`, then in other cells
   `counter.get`, `counter.updated`, `counter.peek`, `counter.set(…)`.
   - Kernel: `ReactiveVar.get` / `.updated` record the read; each
     evaluation reports `varReads`, `varObserves`, and `varTouches`
     (every write, where `varWrites` stays "changed only").
   - Server: keeps what each cell read on its last run. Propagating a
     var write re-runs, in one plan, the managed cell and its dependents
     plus the handle readers (when the value changed) and the observers
     (always); the var is the cascade's trigger, which is what `updated`
     sees. Handle readers and their dependents are cache-volatile until
     stage 2.
   - Write cycles: the old rule ("a var processed twice in one run is an
     error") could not allow a cell that observes and then writes, which
     the model requires. New rule: a cell writing a var again WHILE ITS
     OWN WRITE to it is being propagated is the cycle; a different cell
     writing in response is a new transaction; 64 transactions per run
     bounds anything that never settles. An unchanged write by a cell
     that does not itself observe the var is the old "settles" case and
     is ignored.
   - Proven on a scratch server over the HTTP API: a changed write
     re-ran the `get` reader (and its dependent) and the observer but not
     the `peek` cell; an unchanged write re-ran only the observer;
     "observe, then reset values over 100" settled in two transactions
     with no error; `update(_ + 1)` beside `get` was reported as not
     converging instead of looping. Kernel tests cover the reporting.
   - Wart of doing it on the existing handle: the old exported binding
     still exists, so a handle named the same as its var is hidden by it
     (`val counter = Vars.reactive("counter", …)` makes `counter` an
     `Int` below). Use different names until managed cells go.
   - Not yet: the browser cannot write a var (only code can), and
     nothing is in `notebook.api`.
2. ~~SON-serialized var state: persistence + hash folding~~ SHIPPED
   2026-12-01.
   - **`Vars.reactive` REQUIRES a `scalanotation.ReadWriter[A]`** — a
     using parameter; a type without one is a compile error at the
     declaration. (First built as optional, with an in-memory-only
     fallback for types lacking one, to keep old vars working. Jamie,
     same day: "I don't care about backwards compat, just always require
     the ReadWriter" — the fallback and the server's "var with no
     serialized form is cache-volatile" branches are gone.) Named tuples
     are covered (scon's `NamedTupleSchema`; "it was the first case I
     tried to support"), which is what forms will need.
   - Each evaluation reports `varValues` (SON text of the vars it
     declared or changed); the server keeps the latest per var.
   - **Hashes:** a cell's hash folds in the SON of every var it read
     through a handle on its last run (and a var's managed cell folds in
     its own var). Such cells are cacheable again; only cells that ask
     `updated` (provenance) stay cache-volatile.
   - **The state file** (`<file>.state`, now for BOTH formats) gains
     `vars`, `reads` (which vars each cell read — needed BEFORE running a
     cell in a new session, to find its cached output) and, for
     worksheet scripts, `edges` (a worksheet has nowhere else to keep the
     evaluated DAG; with only parse-level edges its cached outputs were
     looked up under different hashes, so worksheets were not really
     output-cached across restarts until now). Old widgets-only files
     still read. Flushed on save only.
   - **Restore:** at the first evaluation of a kernel session the server
     hands the saved values over (`SeedVars`); a declaration then starts
     from its saved value instead of its initializer when the text still
     reads as the var's type.
   - Proven on a scratch server: after set + save + restart, readers came
     back `Cached` with the right values without running; a `peek` cell
     saw the restored value; a later `set` re-ran the cached reader and
     its dependent (the "cell that has not run this session" hole).
   - Notes: var SON is stored as a string inside the state file's SON
     (embedding it as a raw sub-expression would read better); a cached
     cell that performs side effects (a writer cell) shows as `Cached`
     like any other.
3. ~~`notebook.api`: `reactive`, `form` as a `Selectable` var, controls~~
   SHIPPED 2026-12-01 (after a same-day stepping stone that put `form` on
   top of the old form widget — replaced; see git history).
   - `notebook.api` 0.2.0 (now depending on scon): `Var[A]` with `get` /
     `updated` / `peek` / `set` / `update`; declarations `reactive`,
     `slider`, `select`, `text`, `button`, `form`, `watch`. The val's name
     is captured by a macro (`Symbol.spliceOwner`) — "must be the
     right-hand side of a val" is a compile error everywhere.
   - Form fields are `field.text` / `textArea` / `select` / `slider`
     DESCRIPTIONS (`FormInput[A]`), so that the standalone functions can
     return vars: `form((file = field.text("d"), body = field.textArea()))`
     is a `FormVar[(file: String, body: String)]` — the value type is
     `Tuple.InverseMap` of the fields. (The description class is not named
     `Field`: on a case-insensitive file system its class file collides
     with the `field` object's — that cost a confusing "Not found: type".)
   - Kernel `Vars` hosts the API (store keyed by var name). Evaluations
     report `varDecls` (name, control as a `WidgetSpec`, watched path) and
     `varValues` (SON + the widgets' wire encoding). `KernelRequest.SetVar`
     carries an outside write.
   - Re-declaration rule (replaces "a changed spec resets the value"): the
     value is kept while it still fits (type, options, range); a changed
     DEFAULT moves it — which is how a declaration deliberately moves a
     control (`select(files, default = justPasted)`).
   - **Where a control is drawn** (was OPEN): decided by not changing the
     UI. The server presents each control-bearing var as a widget cell
     `<cell>--<name>` in `WorkspaceView` only — the exact shape the UI
     already renders — so there was no UI or wire-format change, and the
     kernel, DAG, hashes and saved notebook know nothing of it. A real
     var registry in the UI (controls on the declaring cell, pinnable) is
     a follow-up, now purely a UI job.
   - Observers and the cache: a cell that asks `updated` is cache-volatile
     only if its LAST run reacted to a write. A run outside any write sees
     `None`, which is what a new session computes, so it is cached.
   - Proven end to end on a scratch server (form submit writes a file and
     empties itself, a watched directory re-lists, select follows a
     changed default, slider, button, invalid value rejected, save, and
     after a restart the controls show before anything runs and a control
     works immediately). The AoC worksheet passes `scala-cli compile`.
4. ~~Scalars as vars; input-node vars~~ SHIPPED 2026-12-01. Scalars are
   stage 3's `slider` / `select` / `text` / `button`. The input node is
   `watch(path): Var[Long]`, a stamp the server bumps when the file or
   directory changes (polled, 500ms) — one primitive covers "re-list a
   directory" and "re-read a file": read it in the cell that should
   re-run. This is "Next up" item 3's file watcher; a TIMER input node is
   still not built.
5. ~~Delete managed cells and the shadow pair~~ SHIPPED 2026-12-01.
   Removed: `notebook.kernel.Widgets` and its handles, `WidgetRuntime`,
   `Vars.reactive(name, …)` and the `ReactiveVar` handle, the
   `ReactiveVar` widget spec, `Evaluated.widgets` / `widgetWrites`,
   widget reconciliation, SetWidget-as-source-rewrite, programmatic
   widget writes, the press transaction (`alsoDependentsOf`), the
   `.pressed` / `.submitted` provenance scan, the declaration/managed-cell
   shadow pair with its duplicate-name exemption and probe special case,
   and widget lifting in the worksheet loader.
   - `Cell.managedBy` / `widget` / `registeredUnder` remain in the model
     only as the view shape described above (and so saved notebooks keep
     parsing); a SON notebook saved with managed cells has them dropped at
     load.
   - `demo/widgets` and `demo/charts` were converted through the live API
     (every cell runs; every control, the form, the code-written var and
     the button-resets-a-slider case were driven) and re-saved with their
     `.state` files. The other three demos used no widgets.
   - NOT done: the old design text in §2 above still describes managed
     cells — it is history now; a notebook saved before today that used a
     `ReactiveVar` managed cell needs its stale cells stripped by hand
     (the enum case is gone, so it no longer parses).

**The plan is complete.** Follow-ups, none blocking: a var registry in
the UI; a timer input node; `updated`'s name; several vars written in
one transaction (currently one transaction per var, in turn); a browser
check — none of this session's UI-visible behaviour was seen in a
browser.

---

## dataframe-nt expression engine — from interpreted rows to plans (2026-08-27)

The question that prompted this (Jamie): `fun`/`mapN` lift Scala functions
into frames, but routing every row through spliced lambdas is surely
inefficient — can a DSL parse expressions into efficient plans?

**What the measurements said** (1M rows, `ntdataframe.ExprBench`, best of
10, before any work): the `Expr` tree is already compiled once per op and
fused into a single row loop (no per-node materialization), so the cost is
per-row *dispatch + boxing*, not tree walking. For the finance workload's
boxed domain (BigDecimal/String/LocalDate) the interpreter is within **2×** of a hand
loop — the arithmetic dominates. On primitive columns it was **10–70×**:
Int filter 14.3 vs 1.2 ns/row; Int×Double map2 48 vs 0.7; Int sum 5.4 vs
0.5. Two distinct sins: megamorphic `ExprFunc` chains box every primitive
leaf access, and `selectRows` copied surviving rows through *reflective*
generic array access.

**Shipped in 0.1.15** (the first tier of the plan answer):
- The operator DSL (`===`/`=!=`/`<`/`<=`/`>`/`>=`/`&&`/`||`/`!`) now builds
  **reified AST nodes** (`Cmp`/`Equality`/`And`/`Or`/`Not`/`Lit`) instead of
  opaque `Splice` closures — user-invisible, plan-visible.
- `evalMask` batch-evaluates the boolean algebra column-at-a-time:
  comparisons of a dense primitive column against a literal (with its
  natural Ordering — checked by `eq` against the standard instances) run as
  monomorphic array kernels; opaque `Splice` nodes fall back to the per-row
  path *for that node only*. Wired into `filter`/`partition`/`requireRows`.
  Semantics preserved exactly (`&&` was never short-circuiting — fun2 always
  evaluated both args — so full batch evaluation is not a behavior change).
- `gather`: monomorphic per-array-type index copy replacing the reflective
  generic element access in `selectRows` — this one pays under EVERY
  materializer (filter, sort, groupBy.get/groups, joins, distinctOn,
  partition). Net: 1M-row Int filter 14.3 → **3.1 ns/row** (the residue vs
  1.2 is the column materialization the hand-loop baseline doesn't do).
  The proving ground's full live regression gate re-verified
  byte-identical on 0.1.15.

**The rest of the ladder** (deliberately not built yet):
1. **Reify arithmetic** (`+`/`-`/`*`/`/` on numeric exprs) and add a batch
   compute path to `select`/`withComputed` mirroring `evalMask` — takes the
   48 ns/row map2 case to ~1 ns for reified trees. Straightforward but only
   worth it when a primitive-heavy workload exists; the finance workload's
   money math is BigDecimal, where the ceiling is ~2×.
2. **Fusion at the op level** (lazy plans: filter+select+agg in one pass,
   predicate pushdown). Orthogonal to expr evaluation; the notebook's
   cell-level memoization already covers the interactive case, so this only
   matters for big batch pipelines.
3. **The endgame is staging, not a smarter interpreter**: `fun`'s lambda is
   opaque at runtime but KNOWN at the call site — an `inline`/macro variant
   of the eval loop could splice user lambdas into a fused monomorphic loop
   at compile time; and uniquely in this project, the notebook kernel hosts
   a resident compiler, so `scala.quoted.staging` could compile whole
   expression trees (opaque lambdas included) to bytecode at runtime. That
   is the honest answer to "parse expressions into efficient plans": in a
   Scala notebook the plan compiler is scalac itself — reification (tier 1)
   exists to serve the subset where staging is overkill, and to make plans
   *inspectable* (a future `df.explain`).

---

### Critique: cross-source cumulative totals traversal count (2026-08-31) — RESOLVED same day

Resolution: dataframe-nt 0.1.22 added `crossJoin` (the mainstream
primitive; a bespoke `complete` verb lost to
`kinds.crossJoin(months).leftJoinDefault(...)` composition), and the
net-worth computation is now whole-frame: seed scalars broadcast by join,
the dense (group x month) grid from `crossJoin`, per-group running sums
from `withScanBy` — the per-account Scala loop is gone and pass count no
longer scales with account count. Gated byte-identical against the
loop-based charts (a first "identical" gate turned out to be vacuous —
the generator had crashed on a concat density mismatch and stale HTML was
compared to itself; 0.1.23 made `concat` density-agnostic and the redone
flow-only gate is genuinely byte-identical). `scanFrom` remains unbuilt
(still just a spelling nicety). Original analysis:

Jamie: "the frame version of the calculation appears to do so
many more traversals of the data than the old nested loop. Is
that just the nature of columnar operations, or is something higher level
missing?"

Measured answer, read against the pre-frames implementation — the
impression inverts at runtime. The old code looked like one tidy loop
but was quadratic: for EVERY month it re-filtered and re-summed the whole
row list (`allMonths.map { rows.filter(between).sum }` — months x rows
element-touches per account), then assembled series via a linear `find`
inside a kinds x months double loop (a scan of a
kinds x months list per lookup), and totals via another per-month filter.
The frame version spells out ~9 verbs per account (a month/value
projection, partition, two groupBy-aggs, one whole-frame agg, two
leftJoinDefaults onto the month axis, one withScan carrying two scans,
the balance withColumns) — but each verb is ONE linear pass, so total work is
O(verbs x rows), far below the old months x rows. Columnar style makes
every traversal *visible* in the code; the old style hid them in loop
bodies. So: partly the nature of the paradigm (one pass per verb, and the
fusion endgame above is the mechanical fix for pass-count), but the
verb-count critique still lands, and two higher-level pieces ARE missing:

1. **Per-group axis completion.** "Land each account's monthly sums on the
   shared month axis" is why the computation ran a Scala loop over balance
   rows with two `leftJoinDefault`s per account. A `complete`-style verb
   (tidyr `complete`, polars `upsample`: every (group, axis-value) pair
   present, defaults filled) would make it whole-frame:
   join balances onto the ledger by group key (broadcasting the per-account
   seed scalars — already expressible), complete over (group, month), then
   `withScanBy(col.kind)` for the running sums. The per-account loop
   disappears; pass count stops scaling with account count.
2. **Seed-anchored bidirectional scan.** balance(month) =
   seed +/- directional cumsum around the seed date is today a partition +
   two scans + a three-way selector. Livable — but a `scanFrom(anchor)`
   window verb would name the actual concept. Lower priority than (1):
   the current spelling is explicit rather than wrong.

`withScanBy` (0.1.20) was the first piece of this; (1) is the next
candidate verb, then fusion subsumes the residual pass-count complaint.

## Symbol-level incremental engine — the Zinc-style rethink

**Status:** design agreed 2026-08-22 · **slices A–C SHIPPED same day**
(slice D — per-name hashing — remains open). Replaced the old codegen
outright. Supersedes "Fix 1 — skip compilation when nothing changed"
below and delivered the cascade-latency endgame: on a widget tick, zero
dependent cells compile.

**Shipped results (2026-08-22, measured):**
- Slice A (stable names + context-level bindings + typed-tree edges):
  full parity on `Bench.scala` (trivial eval 19ms, bookkeeping ~1ms);
  cross-cell givens now found by implicit search without naming
  (`summon[Int]` finds an upstream `given`); locally-shadowed names no
  longer fabricate DAG edges; type-only references DO create edges.
  `ResidentRedefinitionSuite` guards the load-bearing dotc behavior
  (in-base redefinition of a stable top-level name + cross-version
  named-type re-resolution + post-discard classpath redefinition) —
  verified empirically BEFORE the rewrite. One non-obvious runtime
  piece: `CellLayerLoader` layers are CHILD-first (stable names must
  shadow older definitions deeper in the chain), and output dirs are
  fresh per ATTEMPT, not per success (failed-compile debris in a reused
  dir would be committed by the next cell's success).
- Slice B (imports across cells): harvested post-typer as SOURCE TEXT
  (`Members.importClauses`), re-typed at injection time into each
  downstream compile's root context (`inheritedImportLayer`) — survives
  `discard()`, prefixes may reference upstream cells, renaming/given
  selectors work, def-nested imports stay local. Server side: inherited
  import clauses feed each cell's content hash
  (`Hashing.cellHashes(…, context)` + `CellScan.imports`), and an
  import edit sweeps every cell below on the next run
  (`importChangedRoots` in WorkspaceService). Verified over HTTP:
  removing names from an upstream import fails exactly the below-cells
  that used them; restoring heals. `demo/dataframes.notebook.sc` now
  imports once at the top. Editor followed 2026-08-23: the probe
  (extracted to `ProbeContext.assemble`, now unit-testable) emits the
  bare import clauses of every above-cell that is not inlined in full —
  an imported name resolves to the LIBRARY, so neither a DAG edge nor
  definition lookup ever pulled the importing cell in, and lint said
  "not in scope" for names eval accepted.
- Slice C (recompile-skip): kernel-internal, ZERO server scheduler
  changes — an eval whose source and upstream snapshot ((objectName,
  apiHash, imports) per injected cell) are unchanged reuses its
  classfiles: fresh child-first layer, re-init only. API hash v1:
  val-only cells hash name+declared type per export; anything
  structural (defs/classes/objects/givens/type aliases) hashes the
  whole source — conservative but exact where it matters (widget/var
  cells are val-only). Measured: dependent-cell tick 28ms → **1ms**
  (compile 0); the dashboard currency cascade (frame aggregation + two
  charts + a table)
  225ms → **~50ms** end-to-end, only the widget cell itself compiling
  (~15-20ms); forced re-run of an unchanged cell: compile 0, exec 1ms.

Remaining from this design:
- **Slice D — per-name precision**: per-member hashes + used-name sets,
  wildcard-exact invalidation (used names ∩ changed names), recompile
  only true consumers on structural edits; extend precise API hashing
  to def signatures (extraction would need `sym.info` capture) so
  def-only cells stop falling back to source-hashing.
- `import scala.language.*` carve-out (REPL applies language imports to
  the root context directly) — untested, likely needed for
  `strictEquality`-style flags to cross cells.
- Virtual I/O (no temp files) was deferred — disk sources/outDirs kept;
  the `-classpath` snapshot constraint makes virtual dirs awkward
  (`VirtualDirectoryClassPath` assembly) and the win is small.

**How we got here.** The itch was imports: every cell re-imports its
libraries because only bindings propagate. Reading the Scala 3 REPL
(scala3-repl_3 3.8.4 sources — the REPL is its own artifact since 3.8)
showed it propagates BOTH imports and bindings at the compiler-context
level, never by splicing source: a post-Typer phase
(`CollectTopLevelImports`) harvests each line's typed `Import` trees,
and `ReplCompiler.newRun` overrides `Run.rootContext` to fold in, per
previous line, a root-import of that line's wrapper object
(`ImportInfo.rootImport` — whose selectors include the GIVEN wildcard,
verified in 3.8.4, so givens cross lines) plus the line's user imports
via `ctx.importContext`. Later lines nest deeper → nested-scope
shadowing. Once bindings ride the context, our synthetic
`import Cell_X_gen.{...}` lines and parse-level `DepScan` are doing a
job typed trees do better — and the generation-suffixed object name
becomes the only reason a downstream cell must reCOMPILE (not merely
re-run) when an upstream value changes. Pulling that thread to the end
is Zinc's model, simplified by our acyclicity.

### The model

Each cell compiles as `object Cell_<id>` — **stable name, no generation
suffix** — from a virtual source file through the resident compiler.
The in-compile analysis phase (grown out of `MemberExtractionPhase`)
records three facts from the typed tree:

1. **Provided API** — per exported member, a signature hash: name,
   flags, full type — plus the RHS for `inline` defs and
   constant-foldable `final val`s (those inline into consumer bytecode,
   so a value change there IS an API change; re-run semantics stay
   correct by construction). Plus the cell's member-name set.
2. **Used symbols** — every reference that resolved to another cell's
   member, as (cell, name) pairs. Replaces DepScan: DAG edges become
   exact post-typer facts (a locally-shadowed name no longer fabricates
   an edge), still reported with `Evaluated` — edges were always
   consumed post-eval, so nothing needs them earlier.
3. **Used names** — simple names resolved non-locally (feeds wildcard
   invalidation, slice D).

Per cascade, each cell gets **two independent verdicts**:

- **Recompile?** — API-driven: yes iff its own source changed, or a
  name it used was added/removed/re-hashed by a cell above it.
  Otherwise its existing bytecode still links — binary compatibility
  is exactly "API hash unchanged".
- **Re-run?** — dataflow-driven: the existing DAG rule, untouched.
  Clicking run stays a forced re-run; skipping a recompile never skips
  a re-run.

The payoff case: `val rate: Double = 0.05` → `0.07` on a widget tick
changes the widget cell's source but not its API hash, so dependents
re-execute existing bytecode with **zero compilation on the drag
path**. This is what the widgets section anticipated ("dependents'
wrapper sources are unchanged on widget ticks, so even those compiles
are skippable later") — generalized to every value-only change.

**The fixpoint is one pass.** Zinc iterates to fixpoint because file
dependencies can be cyclic; our visibility is strictly
downward-positional, so the graph is acyclic by construction and the
sweep is a single top-to-bottom pass carrying accumulated dirty-name
sets. Each cell is visited at most once per cascade.

### Name resolution: context injection, not source injection

The wrapper shrinks to `object Cell_<id> { <user source> ; captures }`.
Cross-cell visibility comes from the Run's root context, folded in
**worksheet position order** over the visible-above set (which `Eval`
already carries): per upstream cell, (a) a root-import layer
`rootImport(RootRef(() => requiredModuleRef("Cell_<id>")))` — all
members INCLUDING givens, closing the cross-cell implicit gap the
display-instances direction needs — then (b) that cell's harvested
user imports. Nearest-above-wins falls out of the nesting for bindings
and imports uniformly; a cell's own defs/imports (inner scope) beat
everything injected.

**Store the injection inputs as data, not typed trees.** The REPL
caches `tpd.Import` trees, which assumes symbol-table continuity we
deliberately don't have (`discard()` rebuilds the `ContextBase`; the
bridge and TASTy paths are foreign contexts). We keep only the object
name per cell and each import's prefix/selector text, and re-type at
injection time inside the `rootContext` override — trivially cheap,
resolves via the classpath, indifferent to `discard()`. The `RootRef`
thunk is likewise re-resolved per Run.

Semantic shifts accepted knowingly:
- **Positional shadowing replaces evaluation-recency** (`globalBindings`
  is most-recent-first; `ownerFor` picks by recency among visible).
  Adding a binding above can rebind a name below at its next compile —
  possible today too, but now deterministic by position.
- **Givens cross cells** without naming their mangled form. That is the
  fix, not a regression; ambiguity between same-typed givens in two
  cells resolves nearest-above by nesting.
- `import scala.language.*` needs the REPL's carve-out (applied to the
  root context directly, not via `importContext`).

### Runtime: stable names, fresh loader chains

Each recompile emits new classfiles for the same class name; each
cascade assembles a fresh classloader chain in position order from the
latest bytes per cell, and re-run cells re-execute there (object
initializers run once per loader — the existing re-run trick).
Consumers that skipped recompilation load their existing bytecode into
the new chain and link against the new upstream classes — sound
because unchanged API hash ⇔ binary compatible. No stale-instance
mixing: values only flow between cells through member reads, and any
reader is in the re-run set by the dataflow rule.

### No temp files

Sources become `SourceFile.virtual` per cell; output goes to a
`VirtualDirectory` per (cell, compile), loaded via an
`AbstractFileClassLoader` (~120 lines; copy the pattern from
scala3-repl). The diagnostic offset shrinks to the single object-header
line. The TASTy round-trip fallback retires from the main path.
`//> using scala` bridge cells keep disk output + textual imports +
recompile-always (isolated classloader, no context to inject) — they
are already a special parse-level path.

### Wildcards — the annoying part, and Zinc's answer

You cannot know statically what a wildcard WOULD bind, so track it
from the consumer side: recompile C iff
`usedNames(C) ∩ (added(A) ∪ removed(A) ∪ apiChanged(A)) ≠ ∅` for some
A above C. One rule covers both wildcard tiers — the implicit
root-import of every upstream cell's members, and inherited user
wildcards like `import ntdataframe.*` (library scopes are stable
within a session; a BSP workspace rebuild remains a full session
reset, as today).

### API hashing — reference implementation exists

`dotty.tools.dotc.sbt.ExtractAPI` / `ExtractDependencies` — the real
Zinc phases — ship inside scala3-compiler (activate via the sbt
callback). Probably not worth taking as a dependency (xsbti machinery;
we are acyclic/one-pass and only hash object members one level deep),
but crib their edge cases: inline bodies, constant folding,
annotations, `@targetName`. Our bespoke hash lives where `TypeNode`
extraction already walks the same members.

### Ledger — deletes / survives

Deleted: generation-suffixed object names · `DepScan` +
`globalBindings`/`ownerFor` recency resolution · textual synthetic
imports · temp source files and on-disk outDirs (bridge cells
excepted) · import header-line diagnostic offsets · TASTy round trip
on the main path · the "Fix 1" cache key below.

Changed: `MemberExtractionPhase` grows into the analysis phase (API
hashes + used symbols/names + exports) · `Evaluated` gains API-hash
info, `objectName` loses the generation · server scheduler issues the
two verdicts per cell · compile-skip key = own source + upstream API
hashes · `CellScan` shrinks to UI hints (no more resolution mirroring)
· README's "precise imports" philosophy paragraph rewritten (the
precision moves from generated imports to typed used-symbol edges).

Untouched: output/sidecar cache keying (still source-hash chains over
the dependency closure — the closure just gets tighter with exact
edges) · var cells' cache exclusion · the PC probe (it already inlines
upstream sources, imports included, so eval-time behavior becomes
consistent with the editor rather than stricter).

### Watch out

- The resident-compiler constraints below still bind: one `Compiler`,
  one thread, `NoReporter` base. The classpath-snapshot note bites
  differently: virtual outDirs can't ride the `-classpath` string, so
  the platform classpath must be assembled programmatically
  (`VirtualDirectoryClassPath`) — if that fights us, fall back to disk
  outDirs; no-temp-files is a nice-to-have, not load-bearing.
- Keep per-compile output dirs (don't overwrite bytes in place) so an
  in-flight old chain never reads half-new classfiles; "latest per
  cell" is chosen at chain-assembly time.
- The API hash must include what the JVM does NOT check but inlining
  does: `inline` RHS, constant types of `final val`s.
- Skip-recompile interacts with `sessionOk`/run-dedup — the verdicts
  are per-cascade, computed after the upstream sweep reaches the cell,
  not cached across cascades.

### Staging

- **Slice A — engine core**: stable names, virtual I/O, context-level
  bindings (root-import fold, position order), used-symbol edges.
  Behavior parity plus positional shadowing plus cross-cell givens.
  `Bench.scala` must show no regression on the trivial-eval and
  dependent-tick numbers.
- **Slice B — imports across cells** (the original itch): harvest
  top-level imports in the phase, store as data, inject below.
  Conservative invalidation: import-set change dirties everything
  below; unchanged (the common case) costs nothing.
- **Slice C — incrementality v1**: whole-cell API hash; skip
  downstream recompiles when unchanged; two-verdict scheduler.
  Measure against the dashboard slider drag (30-frame drag, 88ms settle
  today) and the 225ms currency cascade — dependents' compile share
  should drop to ~0, leaving exec + render.
- **Slice D — per-name precision**: per-member hashes + used-name
  sets, wildcard-exact invalidation, recompile only true consumers on
  structural edits.

---

## Eliminate the per-evaluation cold-compile cost

**Status:** DONE for the default toolchain (2026-08-19) — `ResidentScalac` +
single `kernel-eval` thread; a one-line cell now compiles in ~15–40ms warm vs
~800ms cold. Fix 1 (classfile reuse) was dropped as unnecessary. Remaining:
the `//> using scala` bridge path is still per-invocation cold (see below).

Hard-won constraints, learned the crashy way:
- ONE `Compiler` instance must drive every run (as in `ReplDriver` /
  `dotc.Resident`) — a fresh `Compiler` per call against a shared
  `ContextBase` is unstable.
- dotc's `ContextBase` asserts against multithreaded access, so the kernel
  evaluates on one long-lived worker thread (REPL-session model), not a
  thread per eval; cancellation interrupts via the task's `Future`.
- Symbol loaders capture the base context and report through ITS reporter —
  the default `ConsoleReporter` prints to stdout, which in the kernel is the
  protocol channel. The base gets `Reporter.NoReporter`; the kernel also
  redirects stray `System.out` to stderr, and the server skips unparseable
  protocol lines.
- The platform snapshots `-classpath` at each base's FIRST compile and
  ignores later changes — so pass the full growing classpath (generation
  outDirs included) every time: pre-base generations resolve from
  classfiles/TASTy, in-base ones from the retained symbol table. (Omitting
  outDirs looked cleaner but broke dependents after a discard: "Not found:
  Cell_x_N" until the upstream re-ran.) Each compile also needs a pristine
  settings state (`settings.defaultState`), or dotc warns "Option -d was
  updated" into cell diagnostics.
- The retained state is discarded on cancellation, compiler crash, and
  session reset — the next compile pays one (JIT-warm, so mild) cold start.

**Status of original plan below:** kept for context · recorded 2026-08-18

### Problem

Every evaluation pays for a cold compiler run, even when the cell's source has
not changed. The timing split in the cell head makes it visible: a one-line
cell reports ~600–900ms of compile time that is almost entirely constant
overhead, not the cost of the cell itself.

Why it happens (see `kernel/src/notebook/kernel/Evaluator.scala`):

1. Each eval wraps the source in a **new generation object**
   (`Cell_<id>_<gen>` — the generation counter is part of the name), so even
   byte-identical source is a brand-new compilation unit. No caching layer can
   ever hit.
2. Each eval calls a **fresh `Driver().process(...)`**: a new compiler
   `Context` that re-scans the entire classpath — kernel jars, resolved deps,
   and every previous generation's output directory — and re-reads stdlib
   TASTy. This is the ~600–900ms floor, and it creeps upward as generations
   accumulate (each adds a classpath entry).

Clicking run is deliberately a forced re-evaluation (that is what makes
re-running side effects possible); unchanged cells merely *reached* through
the DAG are already skipped within a session (`sessionOk`), and the sidecar
cache serves outputs across restarts without compiling. The waste is only in
the "actually re-execute" path.

### Fix 1 — skip compilation when nothing changed (surgical, do first)

**2026-08-22: SUPERSEDED** by the symbol-level incremental engine plan
above — the API hash generalizes this section's cache key (and drops
the "same import lines" requirement entirely, since stable object
names remove the generation suffix from consumer bytecode).

If the cell's source **and** the upstream generation object names it imports
are identical to the previous generation, the old classfiles are still valid.
Re-execution only requires loading them in a **fresh classloader** (object
initializers run once per loader, so a new loader re-runs the cell).

- Key the check on (source, resolved import lines) of the previous generation
  for that cell.
- Reuse the previous `outDir`; mint a new generation number only for the
  loader chain, not for the object name — or keep the object name stable per
  content hash.
- Expected result: "run again" shows `compile 0ms`; only exec time remains.
- Watch out: the display-capture lines and the `__result` rewrite are part of
  the compiled wrapper, so the comparison must be on the *wrapper* source (or
  everything that feeds it), not the raw cell source alone.

### Fix 2 — resident compiler, REPL-style (structural, bigger win)

Scala's own REPL (`dotty.tools.repl.ReplDriver`) keeps one compiler context
alive and feeds each input through it incrementally; after warmup, per-input
compiles drop to tens of milliseconds. Restructuring the Evaluator that way
removes the floor for *changed* cells too.

- Hold a persistent compiler instance/context; add each generation's output
  to it instead of re-creating the world per eval.
- Invalidation: a toolchain change (deps / `using scala` / options) still
  requires a full compiler restart — that path already exists
  (`KernelClient.updateToolchain`).
- Complication: the `//> using scala` custom-toolchain path compiles through
  the isolated `CompilerBridge` (`Main.process` via reflection), which is
  inherently per-invocation. Plan: resident compiler for the default
  toolchain; custom toolchains keep the per-eval cost until the bridge grows
  a resident mode (would need a small reflective shim around a REPL-like
  driver inside the isolated classloader).

### Evaluated: the upstream worksheet interface (scala/scala3#27007) — NOT adopted as the engine (2026-12-01)

scala/scala3#27007 (merged 2026-11-23, labelled `needs-minor-release`;
absent from the published 3.10.1 `scala3-repl` / `scala3-interfaces` jars,
checked 2026-12-01 — so expected in the next minor after 3.10) adds a standard worksheet
evaluator built on the REPL: a Java interface
`dotty.tools.repl.worksheet.interfaces.WorksheetEvaluator` in
`scala3-interfaces`, implemented in the `repl` module and discovered via
`ServiceLoader`. `evaluate(filename, text)` returns statements
(`position`, `summary`, `details` strings) plus diagnostics; there is
`cancel()`, and `withClasspath` / `withScalacOptions` / `withScreenWidth`.
Assessed from reading the merged source (commit `3d7dd23`); nothing was run.

Why it is not a basis for the kernel engine:

- **Linear, append-only incrementality.** The session is reused only when
  the new text is the old text plus a suffix; any other edit discards it
  and re-runs everything, side effects included. The kernel re-runs only
  dataflow dependents and recompiles only on API-hash change.
- **String outputs only.** Results are REPL-rendered text fitted to a
  screen width — no value, symbol or type to hang `DisplayValue`,
  `ValueDisplay`, `Inspect.of`, table paging or charts on.
- **No compiler access.** `MemberExtraction` as a phase, API hashing,
  notebook-order scoping and import harvesting need trees and contexts;
  the implementation is all `private[worksheet]`, over `ReplCompiler`
  with a linear `objectIndex` — the generation-numbered model dropped on
  2026-08-22.
- **One worksheet per evaluator.** A single session slot; `filename` is
  an identity check, not a key, so alternating two filenames re-runs each
  from the top. Several worksheets = several evaluators, each a full
  resident compiler, with no bindings shared between them. So "one cell =
  one worksheet" is not a way round the linear model. (Thread-safety of
  running several evaluators concurrently was not checked.)
- Widgets, reactive vars and press transactions rely on re-running one
  stable `Cell_<id>` in isolation, which a prefix-append session cannot
  express.

Where it could still be useful:

- **Not as the `//> using scala` path by default.** It looks like the
  "reflective shim around a REPL-like driver" wished for under Fix 2, but
  `CompilerBridge` already serves every version with the full feature set
  (cold per compile); routing newer versions through the interface would
  make them LOSE the DAG, widgets and rich outputs relative to older
  ones. The fix for the bridge's cold cost that keeps everything is a
  resident compiler instance inside the isolated loader — needs nothing
  from this PR.
- **An explicit, opt-in "plain worksheet" mode**, if interop with other
  worksheet tooling is ever wanted. Select by capability, not version
  range: `ServiceLoader.load(WorksheetEvaluator, loader)` on the isolated
  loader (handles nightlies/RCs/backports); error naming the minimum
  version when absent. Wiring needed: `DepResolver.scalaCompiler` must
  also resolve the REPL artifact, and `CompilerBridge`'s parent loader
  must share `dotty.tools.repl.worksheet.interfaces.*` (or the kernel
  calls it reflectively — the kernel's own interfaces jar lacks the
  package until it builds against a release that has it).
- **Cancellation technique worth studying.** It stops running code via
  `ReplBytecodeInstrumentation.setStopFlag` (a bytecode-instrumented stop
  flag), not only thread interrupt — would catch tight CPU loops, and
  might avoid discarding the resident compiler state on cancel.
- **Export target.** For the "graduate to scala-cli" thread, a notebook
  flattened to a linear `.worksheet.sc` would run under any tool speaking
  this interface.

### Non-goals / notes

- JIT warmup already softens repeat compiles slightly but cannot remove the
  classpath re-scan; do not count on it.
- The compile/run split shown in the UI (`CellState.compileMs/execMs`) is the
  measurement harness for this work — verify improvements against it.
