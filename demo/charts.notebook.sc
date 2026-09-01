(
  name = "charts",
  cells = Vector(
    (
      id = "c1",
      kind = (
        Text = null
      ),
      source = "# Charts\n\n`df.plot` turns typed column refs into a **Vega-Lite spec** (`ntdataframe.VegaChart`), displayed as `DisplayValue.Chart` — declarative data the UI renders with its own vendored renderer and theme, no iframe, no script. Marks: `line`, `bar`, `area`, `point`, each with an optional `series` column; options (`titled`, `sized`, `maxSeries`) chain before the mark call. Past `maxSeries` (default 8, the palette size) the smallest series fold into *Other* — colors are never cycled.\n\nA raw spec passes through via `VegaChart(json)`.",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c2",
      kind = (
        Code = null
      ),
      source = "import java.time.YearMonth\nimport ntdataframe.DataFrame\n\nval sales = DataFrame.from(\n  for\n    m <- 1 to 12\n    (product, base) <- List((\"widgets\", 40.0), (\"gears\", 25.0), (\"sprockets\", 10.0))\n  yield (\n    month = YearMonth.of(2024, m),\n    product = product,\n    total = BigDecimal(base + 12 * math.sin(base + m / 2.0))\n  )\n)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c3",
      kind = (
        Code = null
      ),
      source = "import ntdataframe.DataFrame.col\n\nsales.plot.titled(\"Monthly sales\").line(x = col.month, y = col.total, series = col.product)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c4",
      kind = (
        Code = null
      ),
      source = "import ntdataframe.DataFrame.col\n\nsales.plot.titled(\"Monthly sales, stacked\").bar(x = col.month, y = col.total, series = col.product)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c5",
      kind = (
        Code = null
      ),
      source = "notebook.kernel.Widgets.slider(\"points\", min = 10, max = 400, default = 120)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c5--points",
      kind = (
        Code = null
      ),
      source = "val points: Int = 279",
      managedBy = "c5",
      widget = (
        name = "points",
        spec = (
          IntSlider = (
            min = 10,
            max = 400,
            step = 1,
            default = 120
          )
        )
      ),
      registeredUnder = "d026e9e4123e1fc0"
    ),
    (
      id = "c6",
      kind = (
        Code = null
      ),
      source = "import ntdataframe.DataFrame\nimport ntdataframe.DataFrame.col\n\nval wave = DataFrame.from(\n  (0 until points).map(i => (x = i / 20.0, y = math.sin(i / 20.0) * math.exp(-i / 200.0)))\n)\nwave.plot.titled(s\"damped sine, $points points\").line(x = col.x, y = col.y)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c8",
      kind = (
        Text = null
      ),
      source = "## Animated charts\n\nThree tiers (TODO §1b): **scrub** — a slider drive is just the ordinary widget cascade; **loop** — `animate(col.phase, fps)` ships every phase once and the *browser* steps a filter param (zero kernel/server cost, `usermeta.animate`); **tick** — only for genuinely live data (a timer input node, not yet built). Quantitative axes are pinned to the whole column’s extent so frames don’t re-scale.",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c9",
      kind = (
        Code = null
      ),
      source = "import notebook.kernel.Widgets\n\nWidgets.slider(\"phase\", min = 0, max = 62, default = 0)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c9--phase",
      kind = (
        Code = null
      ),
      source = "val phase: Int = 0",
      managedBy = "c9",
      widget = (
        name = "phase",
        spec = (
          IntSlider = (
            min = 0,
            max = 62,
            step = 1,
            default = 0
          )
        )
      ),
      registeredUnder = "c0dab3502e32875a"
    ),
    (
      id = "c11",
      kind = (
        Code = null
      ),
      source = "// TIER 1 — scrub: drag the phase slider, the cascade recomputes ~50ms\nval scrub = DataFrame.from(\n  (0 until 240).map(i => (x = i / 24.0, y = math.sin(i / 24.0 + phase / 10.0)))\n)\nscrub.plot.titled(\"scrub me (slider-driven)\").sized(420, 180).line(x = col.x, y = col.y)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c12",
      kind = (
        Code = null
      ),
      source = "// TIER 2 — loop: every phase ships once; the BROWSER steps the filter param\nval phases = DataFrame.from(\n  for p <- 0 until 60; i <- 0 until 120\n  yield (phase = p, x = i / 12.0, y = math.sin(i / 12.0 + p * math.Pi / 30))\n)\nval looping = phases.plot.titled(\"looping sine (animate, 20fps)\")\nlooping.animate(col.phase, fps = 20).sized(420, 180).line(x = col.x, y = col.y)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c13",
      kind = (
        Code = null
      ),
      source = "// wave interference: two counter-traveling waves, animated over time\nval interference = DataFrame.from(\n  for t <- 0 until 60; i <- 0 until 160\n  yield (t = t, x = i / 16.0, y = math.sin(i / 16.0 - t * math.Pi / 30) + math.sin(1.15 * i / 16.0 + t * math.Pi / 30))\n)\nval ip = interference.plot.titled(\"interference (two traveling waves)\").sized(400, 160)\nip.animate(col.t, fps = 24).line(x = col.x, y = col.y)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c14",
      kind = (
        Code = null
      ),
      source = "// Lissajous morph: x = sin(3u + phase), y = sin(2u) — the figure breathes\nval lissajous = DataFrame.from(\n  for p <- 0 until 72; i <- 0 until 180\n  yield (p = p, x = math.sin(3 * i * math.Pi / 90 + p * math.Pi / 36), y = math.sin(2 * i * math.Pi / 90))\n)\nval lp = lissajous.plot.titled(\"Lissajous 3:2, morphing phase\").sized(240, 240)\nlp.animate(col.p, fps = 24).point(x = col.x, y = col.y)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c15",
      kind = (
        Code = null
      ),
      source = "// random-walk race: frame k shows the first k steps of each walker —\n// series + animate compose (deterministic seeds, so re-runs are stable)\nval walkers = List(\"ada\", \"gauss\", \"euler\", \"emmy\")\nval steps = 50\nval paths =\n  for w <- walkers\n  yield w -> (0 until steps).scanLeft(0.0)((acc, i) => acc + new scala.util.Random(w.## * 1000 + i).nextGaussian())\nval race = DataFrame.from(\n  for (w, path) <- paths; frame <- 1 to steps; i <- 0 to frame\n  yield (frame = frame, step = i, value = path(i), who = w)\n)\nval rp = race.plot.titled(\"random-walk race (lines grow)\").sized(400, 180)\nrp.animate(col.frame, fps = 12).line(x = col.step, y = col.value, series = col.who)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    )
  ),
  edges = Vector(
    (
      from = "c11",
      to = "c9--phase"
    ),
    (
      from = "c3",
      to = "c2"
    ),
    (
      from = "c4",
      to = "c2"
    ),
    (
      from = "c5--points",
      to = "c5"
    ),
    (
      from = "c6",
      to = "c5--points"
    ),
    (
      from = "c9--phase",
      to = "c9"
    )
  ),
  layouts = (
    notebook = Vector(
      "c1",
      "c2",
      "c3",
      "c4",
      "c5",
      "c5--points",
      "c6",
      "c8",
      "c9",
      "c9--phase",
      "c11",
      "c12",
      "c13",
      "c14",
      "c15"
    ),
    graph = Vector(
      (
        id = "c1",
        x = 40.0,
        y = 40.0
      ),
      (
        id = "c2",
        x = 100.0,
        y = 120.0
      ),
      (
        id = "c3",
        x = 160.0,
        y = 200.0
      ),
      (
        id = "c4",
        x = 220.0,
        y = 280.0
      ),
      (
        id = "c5",
        x = 280.0,
        y = 360.0
      ),
      (
        id = "c6",
        x = 340.0,
        y = 440.0
      ),
      (
        id = "c5--points",
        x = 400.0,
        y = 520.0
      ),
      (
        id = "c8",
        x = 460.0,
        y = 600.0
      ),
      (
        id = "c9",
        x = 520.0,
        y = 680.0
      ),
      (
        id = "c9--phase",
        x = 580.0,
        y = 760.0
      ),
      (
        id = "c11",
        x = 640.0,
        y = 840.0
      ),
      (
        id = "c12",
        x = 700.0,
        y = 920.0
      ),
      (
        id = "c13",
        x = 760.0,
        y = 1000.0
      ),
      (
        id = "c14",
        x = 820.0,
        y = 1080.0
      ),
      (
        id = "c15",
        x = 880.0,
        y = 1160.0
      )
    )
  )
)