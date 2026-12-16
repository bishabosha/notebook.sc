(
  name = "widgets",
  cells = Vector(
    (
      id = "c1",
      kind = (
        Text = null
      ),
      source = "# Reactive vars and their controls\n\nA notebook has one kind of state: the **reactive var**, declared as an ordinary `val` — `val count = slider(1, 20, 6)`. The declaration names it, so the code that uses it compiles anywhere; the notebook draws a control under the cell and keeps the var's state.\n\nRead a var with `.get`: the reading cell re-runs when the value **changes**. Moving a control re-runs exactly the cells that read it — never the cell that declared it.\n\nControls: `slider` (Int), `select` (String), `text` (String), `button`, `form`; `reactive(init)` is state with no control.",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c2",
      kind = (
        Code = null
      ),
      source = "import notebook.api.*\n\nval count = slider(min = 1, max = 20, default = 6)\nval shape = select(List(\"★\", \"●\", \"▲\"))",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c3",
      kind = (
        Code = null
      ),
      source = "// reads both vars above: drag the slider or switch the shape\nval triangle = (1 to count.get).map(shape.get * _).mkString(\"\\n\")\nprintln(triangle)",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c4",
      kind = (
        Code = null
      ),
      source = "val name = text(default = \"world\")",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c5",
      kind = (
        Code = null
      ),
      source = "val greeting = s\"Hello, ${name.get.trim.capitalize}! Have ${count.get} ${shape.get}'s.\"\ngreeting",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c6",
      kind = (
        Code = null
      ),
      source = "val reroll = button(label = \"re-roll\")",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c7",
      kind = (
        Code = null
      ),
      source = "// a button is a var whose WRITES are the event: `updated` is Some(count)\n// exactly when THIS press caused the run, and asking it is what re-runs the\n// cell on every press. `peek` reads the count without subscribing to it.\nif reroll.updated.isDefined then println(\"(rolled because you pressed re-roll)\")\nval rolls = ((1 to count.get).map(i => new scala.util.Random(reroll.peek * 1000 + i).nextInt(6) + 1))\nval total = rolls.sum\nobject dice:\n  val faces = \"1️⃣2️⃣3️⃣4️⃣5️⃣6️⃣\"\n  val faceSize = faces.length / 6\n  def apply(n: Int) =\n    val idx = (n - 1)*faceSize\n    faces.subSequence(idx, idx+faceSize)\nval rolled = rolls.map(dice(_)).mkString(\" \")\nprintln(rolled)\ns\"rolled $total after ${reroll.peek} re-roll(s)\"",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c8",
      kind = (
        Code = null
      ),
      source = "// vars drive dataframes too: a reactive query over a typed frame\nimport proper.columns.DataFrame\nimport proper.columns.DataFrame.{col, fun}\ncase class Item(shape: String, size: Int, price: BigDecimal)\nval items = DataFrame.from(\n  (1 to 12).map(i => Item(List(\"★\", \"●\", \"▲\")(i % 3), i, BigDecimal(i) * 5 / 2))\n)\nval picked = shape.get\nval chosen = items.filter(fun((s: String) => s == picked)(col.shape))\nchosen",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c9",
      kind = (
        Text = null
      ),
      source = "## How it works\n\nA var's state lives in the kernel, keyed by the `val`'s name, and outlives re-runs of every cell — including the one that declares it. Its type must have a SON `ReadWriter`: the serialized value is saved with the notebook (in `<file>.state`, never in the source), restored in a new session, and folded into the hashes of the cells that read it, so their outputs stay cacheable.\n\nWhich cells re-run is decided by what they actually did while running: `get` subscribes a cell to the value, `updated` to every write, `peek` to nothing. Re-declaring a var keeps its value while it still fits; a changed default moves it.",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c14",
      kind = (
        Text = null
      ),
      source = "## Forms\n\nA form is **one var holding a named tuple**, declared from `field` descriptions and read through its field names (`order.qty`). Edits stay local to the control, and only *submit* writes the var — one atomic update, so readers re-run exactly once with a consistent snapshot.",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c15",
      kind = (
        Code = null
      ),
      source = "val order = form((\n  item = field.select(List(\"espresso\", \"flat white\", \"cortado\")),\n  qty = field.slider(min = 1, max = 12, default = 2),\n  note = field.text(default = \"to go\")\n))",
      managedBy = null,
      widget = null,
      registeredUnder = null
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
      source = "## Writing vars from code\n\n`reactive(init)` declares state with no control. Any cell can write a var — `set`, `update(f)` — and a write is a *transaction*: after the writing cell's cascade, the cells that read the var re-run. A write from code counts exactly like one from a control.\n\n`updated` is how a cell acts on a write rather than on a value: it is `Some(value)` only on a run that a write to that var caused. A cell that observes a var and then writes it runs once more for its own write, so it must not write unconditionally; a cell that both reads a var with `get` and unconditionally transforms it (`update(_ + 1)`) can never settle and is reported.\n\nAssigning to a plain `var` from another cell still compiles — but the kernel flags it, because nothing can see such writes.",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c18",
      kind = (
        Code = null
      ),
      source = "val orderLog = reactive(Vector.empty[String])",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c19",
      kind = (
        Code = null
      ),
      source = "// each submitted order is appended to the log: `order.updated` is Some only\n// on the run a submit caused, and `update` reads the log without subscribing\norder.updated.foreach(o => orderLog.update(_ :+ s\"${o.qty} × ${o.item} (${o.note})\"))\nval logged = receipt",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c20",
      kind = (
        Code = null
      ),
      source = "println(orderLog.get.mkString(\"\\n\"))\ns\"${orderLog.get.size} order(s) so far\"",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c23",
      kind = (
        Code = null
      ),
      source = "// writing ANOTHER var from code: the reset button sets the slider from c2,\n// applied after this cell's cascade\nval reset = button(label = \"reset count\")",
      managedBy = null,
      widget = null,
      registeredUnder = null
    ),
    (
      id = "c25",
      kind = (
        Code = null
      ),
      source = "if reset.updated.isDefined then count.set(6)\ns\"count resets to 6 on press #${reset.peek} (currently ${count.get})\"",
      managedBy = null,
      widget = null,
      registeredUnder = null
    )
  ),
  edges = Vector(
    (
      from = "c16",
      to = "c15"
    ),
    (
      from = "c19",
      to = "c15"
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
      from = "c20",
      to = "c18"
    ),
    (
      from = "c25",
      to = "c2"
    ),
    (
      from = "c25",
      to = "c23"
    ),
    (
      from = "c3",
      to = "c2"
    ),
    (
      from = "c5",
      to = "c2"
    ),
    (
      from = "c5",
      to = "c4"
    ),
    (
      from = "c7",
      to = "c2"
    ),
    (
      from = "c7",
      to = "c6"
    ),
    (
      from = "c8",
      to = "c2"
    )
  ),
  layouts = (
    notebook = Vector(
      "c1",
      "c2",
      "c3",
      "c4",
      "c5",
      "c6",
      "c7",
      "c8",
      "c9",
      "c14",
      "c15",
      "c16",
      "c17",
      "c18",
      "c19",
      "c20",
      "c23",
      "c25"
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
      ),
      (
        id = "c23",
        x = 1360.0,
        y = 1800.0
      ),
      (
        id = "c23--reset",
        x = 1420.0,
        y = 1880.0
      ),
      (
        id = "c25",
        x = 1480.0,
        y = 1960.0
      )
    )
  )
)