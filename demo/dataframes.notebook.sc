(
  name = "demo",
  cells = Vector(
    (
      id = "c1",
      kind = (
        Text = null
      ),
      source = "# dataframe demo\n[Proper Columns](https://github.com/bishabosha/proper-columns) on the kernel classpath: typed columnar\nframes with named-tuple schemas. Collections of records render as tables; frames render\nas *paged* tables (\"show all\" fetches from the live kernel). New in 0.1.7: row `filter`,\nmulti-column `groupBy`, `sum`/`mean`/`min`/`max` aggregations, deterministic group order.",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c2",
      kind = (
        Code = null
      ),
      source = "import proper.columns.DataFrame\n\ncase class Tx(date: java.time.LocalDate, category: String, amount: BigDecimal)\n\ndef tx(d: String, c: String, a: String) = Tx(java.time.LocalDate.parse(d), c, BigDecimal(a))\n\nval txs = List(\n  tx(\"2024-01-03\", \"food\",   \"-12.50\"), tx(\"2024-01-08\", \"travel\", \"-31.00\"),\n  tx(\"2024-01-15\", \"food\",   \"-7.25\"),  tx(\"2024-01-20\", \"rent\",   \"-900.00\"),\n  tx(\"2024-01-28\", \"salary\", \"3000.00\"),tx(\"2024-02-01\", \"food\",   \"-20.00\"),\n  tx(\"2024-02-09\", \"travel\", \"-64.30\"), tx(\"2024-02-14\", \"rent\",   \"-900.00\"),\n  tx(\"2024-02-26\", \"salary\", \"3000.00\"),tx(\"2024-03-04\", \"food\",   \"-15.75\"),\n  tx(\"2024-03-11\", \"travel\", \"-8.90\"),  tx(\"2024-03-18\", \"rent\",   \"-900.00\"),\n  tx(\"2024-03-25\", \"salary\", \"3100.00\"),tx(\"2024-03-29\", \"food\",   \"-22.10\")\n)\n\nval frame = DataFrame.from(txs)\nframe",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c3",
      kind = (
        Code = null
      ),
      source = "import proper.columns.DataFrame.{col, fun, group, sum, mean, min, max}\nimport java.time.{LocalDate, YearMonth}\n\n// computed column: derive the month; filter: rows by predicate\nval withMonth = frame.withColumns((month = fun(YearMonth.from)(col.date)))\nwithMonth.filter(fun((_: String) == \"food\")(col.category))",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c6",
      kind = (
        Code = null
      ),
      source = "// multi-column groupBy: YearMonth x category totals (fincalc's aggregateMonthlyData shape)\nval monthly = withMonth\n  .groupBy(col.month, col.category)\n  .agg(group.key ++ (total = sum(col.amount)))\n\nmonthly.sort(col.month) // TODO: dotty crash if joined with prev value",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c5",
      kind = (
        Code = null
      ),
      source = "// per-category stats via the other aggregations\nwithMonth.groupBy(col.category).agg(\n  (\n    category = group.key.category,\n    avg = mean(col.amount),\n    lo = min(col.amount),\n    hi = max(col.amount),\n    n = group.size\n  )\n)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c4",
      kind = (
        Code = null
      ),
      source = "// 200 rows: the table shows the first 50, \"show all\" pages the rest from the kernel\ncase class Reading(id: Int, sensor: String, value: Double)\nval readings = DataFrame.from((1 to 200).toList.map(i => Reading(i, s\"s${i % 5}\", (math.sin(i / 10.0) * 100).round / 1.0)))",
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
      from = "c5",
      to = "c3"
    ),
    (
      from = "c6",
      to = "c3"
    )
  ),
  layouts = (
    notebook = Vector(
      "c1",
      "c2",
      "c3",
      "c6",
      "c5",
      "c4"
    ),
    graph = Vector(
      (
        id = "c1",
        x = 40.0,
        y = 40.0
      ),
      (
        id = "c2",
        x = 40.0,
        y = 160.0
      ),
      (
        id = "c3",
        x = 320.0,
        y = 160.0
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
      )
    )
  )
)