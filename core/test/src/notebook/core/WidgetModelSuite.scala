package notebook.core

class WidgetModelSuite extends munit.FunSuite:

  test("sourceFor/parseValue round-trip for string widgets"):
    val spec = WidgetSpec.Select(Vector("food", "rent"), "food")
    for value <- List("food", "with \"quotes\"", "line\nbreak", "tab\there", "") do
      val src = WidgetSpec.sourceFor("category", spec, value)
      assertEquals(WidgetSpec.parseValue("category", spec, src), Some(value), src)

  test("sourceFor/parseValue round-trip for int widgets"):
    val spec = WidgetSpec.IntSlider(0, 100, 5, 50)
    val src = WidgetSpec.sourceFor("n", spec, "35")
    assertEquals(src, "val n: Int = 35")
    assertEquals(WidgetSpec.parseValue("n", spec, src), Some("35"))

  test("validate enforces the spec"):
    assert(WidgetSpec.validate(WidgetSpec.Select(Vector("a", "b"), "a"), "b"))
    assert(!WidgetSpec.validate(WidgetSpec.Select(Vector("a", "b"), "a"), "c"))
    assert(WidgetSpec.validate(WidgetSpec.IntSlider(0, 10, 1, 0), "10"))
    assert(!WidgetSpec.validate(WidgetSpec.IntSlider(0, 10, 1, 0), "11"))
    assert(!WidgetSpec.validate(WidgetSpec.IntSlider(0, 10, 1, 0), "x"))
    assert(WidgetSpec.validate(WidgetSpec.TextInput(""), "anything at all"))
    assert(WidgetSpec.validate(WidgetSpec.Button("apply"), "3"))

  val form = WidgetSpec.Form(
    Vector(
      FormField("pattern", FieldSpec.TextInput("")),
      FormField("category", FieldSpec.Select(Vector("food", "rent"), "food")),
      FormField("weight", FieldSpec.IntSlider(0, 10, 1, 5))
    )
  )

  test("form fields encode/decode round-trip, hostile values included"):
    val values = Seq(
      "pattern" -> "line\nbreak \\ and = sign",
      "category" -> "rent",
      "weight" -> "7"
    )
    val encoded = WidgetSpec.encodeFields(values)
    assertEquals(WidgetSpec.decodeFields(encoded), values.toMap)

  test("form sourceFor emits a named-tuple binding and parseValue inverts it"):
    val value = WidgetSpec.encodeFields(
      Seq("pattern" -> "TESCO \"metro\", (aisle)", "category" -> "rent", "weight" -> "3")
    )
    val src = WidgetSpec.sourceFor("rule", form, value)
    assert(
      src.startsWith("val rule: (pattern: String, category: String, weight: Int) = ("),
      src
    )
    assertEquals(WidgetSpec.parseValue("rule", form, src), Some(value))

  test("form default value and validation"):
    val d = WidgetSpec.defaultValue(form)
    assert(WidgetSpec.validate(form, d))
    val bad = WidgetSpec.encodeFields(Seq("pattern" -> "x", "category" -> "nope", "weight" -> "3"))
    assert(!WidgetSpec.validate(form, bad))
    val missing = WidgetSpec.encodeFields(Seq("pattern" -> "x"))
    assert(!WidgetSpec.validate(form, missing))

  test("reactive var sourceFor reads the kernel store; not UI-settable"):
    val spec = WidgetSpec.ReactiveVar("List[Int]")
    assertEquals(
      WidgetSpec.sourceFor("acc", spec, ""),
      "val acc: List[Int] = notebook.kernel.Vars.get[List[Int]](\"acc\")"
    )
    assert(!WidgetSpec.validate(spec, "anything"))
    assertEquals(WidgetSpec.parseValue("acc", spec, "whatever"), None)

  test("workspace round-trips widget cells through the file format"):
    val widget = Widget("category", WidgetSpec.Select(Vector("food", "rent"), "food"))
    val ws = Workspace(
      "demo",
      Vector(
        Cell("c1", CellKind.Code, "notebook.kernel.Widgets.select(\"category\", List(\"food\"))"),
        Cell(
          "c1--category",
          CellKind.Code,
          WidgetSpec.sourceFor("category", widget.spec, "food"),
          managedBy = Some("c1"),
          widget = Some(widget),
          registeredUnder = Some("abcd1234")
        ),
        Cell(
          "c1--rule",
          CellKind.Code,
          WidgetSpec.sourceFor("rule", form, WidgetSpec.defaultValue(form)),
          managedBy = Some("c1"),
          widget = Some(Widget("rule", form)),
          registeredUnder = Some("abcd1234")
        ),
        Cell(
          "c1--acc",
          CellKind.Code,
          WidgetSpec.sourceFor("acc", WidgetSpec.ReactiveVar("Int"), ""),
          managedBy = Some("c1"),
          widget = Some(Widget("acc", WidgetSpec.ReactiveVar("Int"))),
          registeredUnder = Some("abcd1234")
        )
      ),
      Vector(DagEdge("c1--category", "c1")),
      Layouts(Vector("c1", "c1--category"), Vector.empty)
    )
    val rendered = WorkspaceFormat.render(ws)
    assertEquals(WorkspaceFormat.parse(rendered), Right(ws))

  test("pre-widget workspace files still parse (legacy shape upgrade)"):
    // render with the shape the format had before Cell carried
    // managedBy/widget/registeredUnder
    import scalanotation.{ReadWriter, Writers}
    case class OldCell(id: CellId, kind: CellKind, source: String) derives ReadWriter
    case class OldWorkspace(
        name: String,
        cells: Vector[OldCell],
        edges: Vector[DagEdge],
        layouts: Layouts
    ) derives ReadWriter
    val legacy = Writers.writePretty(
      OldWorkspace(
        "old",
        Vector(OldCell("c1", CellKind.Code, "1 + 1")),
        Vector.empty,
        Layouts(Vector("c1"), Vector.empty)
      )
    )
    WorkspaceFormat.parse(legacy) match
      case Right(ws) =>
        assertEquals(ws.name, "old")
        assertEquals(ws.cells.map(_.id), Vector("c1"))
        assertEquals(ws.cells.head.widget, None)
        assertEquals(ws.cells.head.managedBy, None)
      case Left(err) => fail(s"legacy parse failed: $err")

  test("a form's text-area field round-trips multi-line text"):
    val spec = WidgetSpec.Form(Vector(
      FormField("file", FieldSpec.TextInput("day01")),
      FormField("text", FieldSpec.TextArea(""))
    ))
    val value = WidgetSpec.encodeFields(Vector("file" -> "day01_sample", "text" -> "L68\nR30\n\"q\" \\ end\n"))
    assert(WidgetSpec.validate(spec, value))
    val src = WidgetSpec.sourceFor("paste", spec, value)
    assert(src.startsWith("val paste: (file: String, text: String) = ("), src)
    assertEquals(src.linesIterator.length, 1, src)
    assertEquals(WidgetSpec.parseValue("paste", spec, src), Some(value))
end WidgetModelSuite
