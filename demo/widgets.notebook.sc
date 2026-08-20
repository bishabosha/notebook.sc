(
  name = "widgets",
  cells = Vector(
    (
      id = "c1",
      kind = (
        Text = null
      ),
      source = "# Widgets\n\nA cell that calls `notebook.kernel.Widgets.*` **declares** controls; running it materializes one *managed cell* per widget, right below. The managed cell **exports the value** under the widget's name — the declaring cell never sees it. Any cell that mentions the name depends on the managed cell, so moving a control re-runs exactly the dependents, never the declarer.\n\nBuilt-ins: `slider` (Int), `select` (String), `text` (String), `button` (Int click counter).",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c2",
      kind = (
        Code = null
      ),
      source = "notebook.kernel.Widgets.slider(\"count\", min = 1, max = 20, default = 6)\nnotebook.kernel.Widgets.select(\"shape\", List(\"★\", \"●\", \"▲\"))",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c2--count",
      kind = (
        Code = null
      ),
      source = "val count: Int = 4",
      managedBy = "c2",
      widget = (
        name = "count",
        spec = (
          IntSlider = (
            min = 1,
            max = 20,
            step = 1,
            default = 6
          )
        )
      ),
      registeredUnder = "f8082f4360b8e3ee"
    ),
    (
      id = "c2--shape",
      kind = (
        Code = null
      ),
      source = "val shape: String = \"▲\"",
      managedBy = "c2",
      widget = (
        name = "shape",
        spec = (
          Select = (
            options = Vector(
              "★",
              "●",
              "▲"
            ),
            default = "★"
          )
        )
      ),
      registeredUnder = "f8082f4360b8e3ee"
    ),
    (
      id = "c3",
      kind = (
        Code = null
      ),
      source = "// reacts to both controls above: drag the slider or switch the shape\nval triangle = (1 to count).map(shape * _).mkString(\"\\n\")\nprintln(triangle)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c4",
      kind = (
        Code = null
      ),
      source = "notebook.kernel.Widgets.text(\"name\", default = \"world\")",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c4--name",
      kind = (
        Code = null
      ),
      source = "val name: String = \"jamie\"",
      managedBy = "c4",
      widget = (
        name = "name",
        spec = (
          TextInput = (
            default = "world"
          )
        )
      ),
      registeredUnder = "1868fdeaca7f9161"
    ),
    (
      id = "c5",
      kind = (
        Code = null
      ),
      source = "val greeting = s\"Hello, ${name.trim.capitalize}! Have ${count} ${shape}'s.\"\ngreeting",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c6",
      kind = (
        Code = null
      ),
      source = "notebook.kernel.Widgets.button(\"reroll\", label = \"re-roll\")",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c6--reroll",
      kind = (
        Code = null
      ),
      source = "val reroll: Int = 1",
      managedBy = "c6",
      widget = (
        name = "reroll",
        spec = (
          Button = (
            label = "re-roll"
          )
        )
      ),
      registeredUnder = "da8a767563dad098"
    ),
    (
      id = "c7",
      kind = (
        Code = null
      ),
      source = "// the button's value is its click count — perfect as a reproducible seed:\n// every press is a new deterministic roll, re-running only this cell\nval rolls = ((1 to count).map(i => new scala.util.Random(reroll * 1000 + i).nextInt(6) + 1))\nval total = rolls.sum\nprintln(rolls.map(r => \"⚀⚁⚂⚃⚄⚅\"(r - 1)).mkString(\" \"))\ns\"rolled $total after $reroll re-roll(s)\" ",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c8",
      kind = (
        Code = null
      ),
      source = "// widgets drive dataframes too: a reactive query over a typed frame\nimport ntdataframe.DataFrame\nimport ntdataframe.DataFrame.{col, fun}\ncase class Item(shape: String, size: Int, price: BigDecimal)\nval items = DataFrame.from(\n  (1 to 12).map(i => Item(List(\"★\", \"●\", \"▲\")(i % 3), i, BigDecimal(i) * 5 / 2))\n)\nval chosen = items.filter(fun((s: String) => s == shape)(col.shape))\nchosen",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c9",
      kind = (
        Text = null
      ),
      source = "## How it works\n\nThe managed cell's whole source is one literal binding (e.g. `val count: Int = 6`) — setting a widget rewrites that source and runs the cell, so content-hash caching, staleness, the file format, and the inspector treat it like any hand-typed edit. Declarations are reconciled on every run of the owner: change a widget's spec and its value resets to the new default; delete the declaration and the managed cell (plus its dependents' freshness) goes with it. Values persist in the workspace file on save.",
      managedBy = null,
      widget = null,
      registeredUnder = null
    )
  ),
  edges = Vector(
    (
      from = "c2--count",
      to = "c2"
    ),
    (
      from = "c2--shape",
      to = "c2"
    ),
    (
      from = "c3",
      to = "c2--count"
    ),
    (
      from = "c3",
      to = "c2--shape"
    ),
    (
      from = "c4--name",
      to = "c4"
    ),
    (
      from = "c5",
      to = "c2--count"
    ),
    (
      from = "c5",
      to = "c2--shape"
    ),
    (
      from = "c5",
      to = "c4--name"
    ),
    (
      from = "c6--reroll",
      to = "c6"
    ),
    (
      from = "c7",
      to = "c2--count"
    ),
    (
      from = "c7",
      to = "c6--reroll"
    ),
    (
      from = "c8",
      to = "c2--shape"
    )
  ),
  layouts = (
    notebook = Vector(
      "c1",
      "c2",
      "c2--count",
      "c2--shape",
      "c3",
      "c4",
      "c4--name",
      "c5",
      "c6",
      "c6--reroll",
      "c7",
      "c8",
      "c9"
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
        id = "c7",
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
        id = "c2--count",
        x = 580.0,
        y = 760.0
      ),
      (
        id = "c2--shape",
        x = 640.0,
        y = 840.0
      ),
      (
        id = "c4--name",
        x = 700.0,
        y = 920.0
      ),
      (
        id = "c6--reroll",
        x = 760.0,
        y = 1000.0
      )
    )
  )
)