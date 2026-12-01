package notebook.server

import java.nio.file.Files

import notebook.core.{Cell, CellKind}

class WorksheetStateSuite extends munit.FunSuite:

  test("widget values round-trip through the companion file") {
    val dir = Files.createTempDirectory("ws-state")
    val worksheet = dir.resolve("day01.worksheet.sc")
    assertEquals(WorksheetState.read(worksheet), Map.empty)
    WorksheetState.write(worksheet, Vector("suffix" -> "_example", "level" -> "7", "note" -> "a \"b\"\nc"))
    assertEquals(WorksheetState.pathFor(worksheet).getFileName.toString, "day01.worksheet.sc.state")
    assertEquals(
      WorksheetState.read(worksheet),
      Map("suffix" -> "_example", "level" -> "7", "note" -> "a \"b\"\nc")
    )
  }

  test("an unreadable companion file is ignored") {
    val dir = Files.createTempDirectory("ws-state")
    val worksheet = dir.resolve("day01.worksheet.sc")
    Files.writeString(WorksheetState.pathFor(worksheet), "not son at all {")
    assertEquals(WorksheetState.read(worksheet), Map.empty)
  }

  test("the companion file is not something scala-cli would compile") {
    assert(!WorksheetState.Suffix.endsWith(".sc"))
    assert(!WorksheetState.Suffix.endsWith(".scala"))
  }

  test("notebook-api is host-provided, other dependencies are not") {
    assert(DepResolver.isHostProvided("io.github.bishabosha::notebook-api:0.1.0"))
    assert(DepResolver.isHostProvided("io.github.bishabosha:notebook-api_3:0.1.0") == false)
    assert(!DepResolver.isHostProvided("com.lihaoyi::os-lib:0.11.8"))
    assert(!DepResolver.isHostProvided("io.github.bishabosha::dataframe-nt:0.1.24"))
  }

  test("a probe never inlines a widget declaration beside its managed cell") {
    val cells = Vector(
      Cell("n", CellKind.Code, "val n = notebook.api.slider(1, 10, 4)"),
      Cell("n--n", CellKind.Code, "val n: Int = 7", managedBy = Some("n")),
      Cell("reader", CellKind.Code, "n * 2")
    )
    val layout = cells.map(_.id)
    val deps = Map("n--n" -> Set("n"), "reader" -> Set("n--n"))
    val forReader = ProbeContext.assemble(cells, layout, id => deps.getOrElse(id, Set.empty), "reader", "n * 2")
    assertEquals(forReader, Vector("val n: Int = 7"))
    // probing the managed cell itself: its declaration would double-define n
    val forManaged = ProbeContext.assemble(cells, layout, id => deps.getOrElse(id, Set.empty), "n--n", "val n: Int = 7")
    assertEquals(forManaged, Vector.empty)
    // probing the declaration: the managed cell is below, out of scope
    val forOwner = ProbeContext.assemble(cells, layout, id => deps.getOrElse(id, Set.empty), "n", cells.head.source)
    assertEquals(forOwner, Vector.empty)
  }
