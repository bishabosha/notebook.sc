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
      source = "import java.time.YearMonth\nimport ntdataframe.DataFrame\nimport ntdataframe.TupleUtils.given\n\nval sales = DataFrame.from(\n  for\n    m <- 1 to 12\n    (product, base) <- List((\"widgets\", 40.0), (\"gears\", 25.0), (\"sprockets\", 10.0))\n  yield (\n    month = YearMonth.of(2024, m),\n    product = product,\n    total = BigDecimal(base + 12 * math.sin(base + m / 2.0))\n  )\n)",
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
      source = "val points: Int = 300",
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
      registeredUnder = "c80dd76bfac5a910"
    ),
    (
      id = "c6",
      kind = (
        Code = null
      ),
      source = "import ntdataframe.DataFrame\nimport ntdataframe.DataFrame.col\nimport ntdataframe.TupleUtils.given\n\nval wave = DataFrame.from(\n  (0 until points).map(i => (x = i / 20.0, y = math.sin(i / 20.0) * math.exp(-i / 200.0)))\n)\nwave.plot.titled(s\"damped sine, $points points\").line(x = col.x, y = col.y)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    )
  ),
  edges = Vector(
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
      "c6"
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
      )
    )
  )
)