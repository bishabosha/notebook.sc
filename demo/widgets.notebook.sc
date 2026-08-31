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
      source = "import notebook.kernel.Widgets\n\nWidgets.slider(\"count\", min = 1, max = 20, default = 6)\nWidgets.select(\"shape\", List(\"★\", \"●\", \"▲\"))",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c2--count",
      kind = (
        Code = null
      ),
      source = "val count: Int = 3",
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
      registeredUnder = "a3e4aef4f34393f7"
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
      registeredUnder = "a3e4aef4f34393f7"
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
      source = "Widgets.text(\"name\", default = \"world\")",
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
      registeredUnder = "e954c7cdc1d6ae39"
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
      source = "Widgets.button(\"reroll\", label = \"re-roll\")",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c6--reroll",
      kind = (
        Code = null
      ),
      source = "val reroll: Int = 22",
      managedBy = "c6",
      widget = (
        name = "reroll",
        spec = (
          Button = (
            label = "re-roll"
          )
        )
      ),
      registeredUnder = "966a01cbb7ab93f4"
    ),
    (
      id = "c7",
      kind = (
        Code = null
      ),
      source = "// the button's value is its click count — perfect as a reproducible seed:\n// every press is a new deterministic roll, re-running only this cell\nval rolls = ((1 to count).map(i => new scala.util.Random(reroll * 1000 + i).nextInt(6) + 1))\nval total = rolls.sum\nobject dice:\n  val faces = \"1️⃣2️⃣3️⃣4️⃣5️⃣6️⃣\"\n  val faceSize = faces.length / 6\n  def apply(n: Int) =\n    val idx = (n - 1)*faceSize\n    faces.subSequence(idx, idx+faceSize)\nprintln(rolls.map(dice(_)).mkString(\" \"))\ns\"rolled $total after $reroll re-roll(s)\" ",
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
    ),
    (
      id = "c14",
      kind = (
        Text = null
      ),
      source = "## Forms\n\nA form is **one widget with several fields**: edits stay local to the control, and only *submit* sends the value — one atomic named-tuple update, so dependents re-run exactly once with a consistent snapshot. Submit gating without a separate button.",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c15",
      kind = (
        Code = null
      ),
      source = "Widgets.form(\"order\")(\n  Widgets.field.select(\"item\", List(\"espresso\", \"flat white\", \"cortado\")),\n  Widgets.field.slider(\"qty\", min = 1, max = 12, default = 2),\n  Widgets.field.text(\"note\", default = \"to go\")\n)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c15--order",
      kind = (
        Code = null
      ),
      source = "val order: (item: String, qty: Int, note: String) = (item = \"flat white\", qty = 1, note = \"typed handles\")",
      managedBy = "c15",
      widget = (
        name = "order",
        spec = (
          Form = (
            fields = Vector(
              (
                name = "item",
                spec = (
                  Select = (
                    options = Vector(
                      "espresso",
                      "flat white",
                      "cortado"
                    ),
                    default = "espresso"
                  )
                )
              ),
              (
                name = "qty",
                spec = (
                  IntSlider = (
                    min = 1,
                    max = 12,
                    step = 1,
                    default = 2
                  )
                )
              ),
              (
                name = "note",
                spec = (
                  TextInput = (
                    default = "to go"
                  )
                )
              )
            )
          )
        )
      ),
      registeredUnder = "de593801e0112923"
    ),
    (
      id = "c16",
      kind = (
        Code = null
      ),
      source = "val receipt = s\"${order.qty} × ${order.item} (${order.note})\"\nreceipt",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c17",
      kind = (
        Text = null
      ),
      source = "## Reactive vars\n\n`Vars.reactive` is the DAG-honest cross-cell `var`: the value materializes downstream in a managed cell (like a widget without a control), and writes are *transactions* — after the writing cell's cascade, the var's cell and its dependents re-run. The declaration returns a **typed write handle**; writers reference the handle binding, so they get a real dependency on the declaring cell and type errors are compile errors.\n\n**Reading**: reactive readers use the exported binding (`orderLog`) — they re-run on change. **Writers that need the current value read through the handle**: `peek` (no dependency, so no self-loop), `update(f)` / `updateAndGet(f)` for read-modify-write; seed a local from `peek`, compute, `set` once at the end. A cell that reads the *binding* and writes the same var re-runs after its own write — fine when the write converges (writes only propagate when the value changes), but an unconditional `update(_ + 1)` there can never stabilize and is flagged.\n\nIn-memory only: a kernel restart clears the store and the declaration re-seeds it; cells reading a reactive var are excluded from the output cache. Assigning to a plain `var` from another cell still compiles — but the kernel flags it with a warning, because the DAG cannot see such writes.",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c18",
      kind = (
        Code = null
      ),
      source = "val log = notebook.kernel.Vars.reactive(\"orderLog\", Vector.empty[String])",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c18--orderLog",
      kind = (
        Code = null
      ),
      source = "val orderLog: scala.collection.immutable.Vector[scala.Predef.String] = notebook.kernel.Vars.get[scala.collection.immutable.Vector[scala.Predef.String]](\"orderLog\")",
      managedBy = "c18",
      widget = (
        name = "orderLog",
        spec = (
          ReactiveVar = (
            tpe = "scala.collection.immutable.Vector[scala.Predef.String]"
          )
        )
      ),
      registeredUnder = "688cd4a35171b528"
    ),
    (
      id = "c19",
      kind = (
        Code = null
      ),
      source = "// every new receipt appends to the log via the typed handle; the write\n// cascades into the orderLog cell and its readers after this cell finishes\nlog.update(_ :+ receipt)\nval logged = receipt",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c20",
      kind = (
        Code = null
      ),
      source = "println(orderLog.mkString(\"\\n\"))\ns\"${orderLog.size} order(s) so far\"",
      managedBy = null,
      widget = null,
      registeredUnder = null
    )
  ),
  edges = Vector(
    (
      from = "c15--order",
      to = "c15"
    ),
    (
      from = "c16",
      to = "c15--order"
    ),
    (
      from = "c18--orderLog",
      to = "c18"
    ),
    (
      from = "c19",
      to = "c16"
    ),
    (
      from = "c19",
      to = "c18"
    ),
    (
      from = "c2--count",
      to = "c2"
    ),
    (
      from = "c2--shape",
      to = "c2"
    ),
    (
      from = "c20",
      to = "c18--orderLog"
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
      "c9",
      "c14",
      "c15",
      "c15--order",
      "c16",
      "c17",
      "c18",
      "c18--orderLog",
      "c19",
      "c20"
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
      ),
      (
        id = "c16",
        x = 940.0,
        y = 1240.0
      ),
      (
        id = "c17",
        x = 1000.0,
        y = 1320.0
      ),
      (
        id = "c18",
        x = 1060.0,
        y = 1400.0
      ),
      (
        id = "c19",
        x = 1120.0,
        y = 1480.0
      ),
      (
        id = "c20",
        x = 1180.0,
        y = 1560.0
      ),
      (
        id = "c15--order",
        x = 1240.0,
        y = 1640.0
      ),
      (
        id = "c18--orderLog",
        x = 1300.0,
        y = 1720.0
      )
    )
  )
)