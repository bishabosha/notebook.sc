package notebook.server

import java.nio.file.Files

import notebook.core.{Cell, CellKind}

class WorksheetStateSuite extends munit.FunSuite:

  test("state round-trips through the companion file") {
    val dir = Files.createTempDirectory("ws-state")
    val worksheet = dir.resolve("day01.worksheet.sc")
    assert(WorksheetState.read(worksheet).isEmpty)
    val state = WorksheetState.State(
      widgets = Vector(WorksheetState.WidgetValue("suffix", "_example"), WorksheetState.WidgetValue("note", "a \"b\"\nc")),
      vars = Vector(WorksheetState.VarValue("count", "7"), WorksheetState.VarValue("paste", "(file = \"day01\", body = \"a\\nb\")")),
      reads = Vector(WorksheetState.CellReads("doubled", Vector("count"))),
      edges = Vector(notebook.core.DagEdge("doubled", "counter")),
      controls = Vector(
        WorksheetState.ControlEntry("size", "size", Some(notebook.core.WidgetSpec.IntSlider(1, 10, 1, 4)), None, "7"),
        WorksheetState.ControlEntry("inputsDir", "inputsDir", None, Some("inputs"), "12345"),
        WorksheetState.ControlEntry(
          "paste", "paste",
          Some(notebook.core.WidgetSpec.Form(Vector(
            notebook.core.FormField("file", notebook.core.FieldSpec.TextInput("day01")),
            notebook.core.FormField("body", notebook.core.FieldSpec.TextArea(""))
          ))),
          None, "file=day01\nbody="
        )
      )
    )
    WorksheetState.write(worksheet, state)
    assertEquals(WorksheetState.pathFor(worksheet).getFileName.toString, "day01.worksheet.sc.state")
    val back = WorksheetState.read(worksheet)
    assertEquals(back, state)
    assertEquals(back.widgetValues, Map("suffix" -> "_example", "note" -> "a \"b\"\nc"))
    assertEquals(back.varValues("count"), "7")
    assertEquals(back.readsByCell, Map("doubled" -> Set("count")))
  }

  test("a state file from before vars existed still reads") {
    val old = "(\n  widgets = Vector(\n    (\n      name = \"file\",\n      value = \"2026_day01\"\n    )\n  )\n)\n"
    assertEquals(
      WorksheetState.parse(old),
      Right(WorksheetState.State(widgets = Vector(WorksheetState.WidgetValue("file", "2026_day01"))))
    )
  }

  test("a state file from before controls were saved still reads") {
    val old = "(widgets = Vector(), vars = Vector((name = \"count\", son = \"5\")), reads = Vector(), edges = Vector())"
    assertEquals(WorksheetState.parse(old).map(_.varValues), Right(Map("count" -> "5")))
  }

  test("an unreadable companion file is ignored") {
    val dir = Files.createTempDirectory("ws-state")
    val worksheet = dir.resolve("day01.worksheet.sc")
    Files.writeString(WorksheetState.pathFor(worksheet), "not son at all {")
    assert(WorksheetState.read(worksheet).isEmpty)
  }

  test("the companion file is not something scala-cli would compile") {
    assert(!WorksheetState.Suffix.endsWith(".sc"))
    assert(!WorksheetState.Suffix.endsWith(".scala"))
  }

  test("notebook-api and proper-columns are host-provided, other dependencies are not") {
    assert(DepResolver.isHostProvided("io.github.bishabosha::notebook-api:0.1.0"))
    assert(DepResolver.isHostProvided("io.github.bishabosha:notebook-api_3:0.1.0") == false)
    assert(!DepResolver.isHostProvided("com.lihaoyi::os-lib:0.11.8"))
    assert(DepResolver.isHostProvided("io.github.bishabosha::proper-columns:0.1.24"))
    assert(!DepResolver.isHostProvided("io.github.bishabosha::scala-object-notation:0.4.3"))
  }

