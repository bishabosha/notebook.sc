package notebook.server

class WorksheetSyncSuite extends munit.FunSuite:

  private val base = Vector("a" -> "val a = 1", "b" -> "val b = 2", "c" -> "val c = 3")

  private def merge(mine: Vector[(String, String)], theirs: Vector[(String, String)]) =
    WorksheetSync.merge(base, mine, theirs)

  private def edit(cells: Vector[(String, String)], id: String, src: String) =
    cells.map((i, s) => if i == id then i -> src else i -> s)

  test("nothing changed anywhere") {
    assertEquals(merge(base, base), WorksheetSync.Merged(base, Vector.empty))
  }

  test("a disk edit is followed") {
    val theirs = edit(base, "b", "val b = 20")
    assertEquals(merge(base, theirs), WorksheetSync.Merged(theirs, Vector.empty))
  }

  test("an unsaved notebook edit survives a disk edit elsewhere") {
    val mine = edit(base, "a", "val a = 10")
    val theirs = edit(base, "c", "val c = 30")
    assertEquals(
      merge(mine, theirs),
      WorksheetSync.Merged(Vector("a" -> "val a = 10", "b" -> "val b = 2", "c" -> "val c = 30"), Vector.empty)
    )
  }

  test("a cell edited on both sides keeps the notebook's version and is reported") {
    val mine = edit(base, "b", "val b = 200")
    val theirs = edit(base, "b", "val b = 20")
    val m = merge(mine, theirs)
    assertEquals(m.cells, mine)
    assertEquals(m.conflicts, Vector("b"))
  }

  test("the same edit on both sides is not a conflict") {
    val both = edit(base, "b", "val b = 20")
    assertEquals(merge(both, both), WorksheetSync.Merged(both, Vector.empty))
  }

  test("cells added and removed on disk; order follows the disk") {
    val theirs = Vector("c" -> "val c = 3", "n" -> "val n = 9", "a" -> "val a = 1")
    assertEquals(merge(base, theirs), WorksheetSync.Merged(theirs, Vector.empty))
  }

  test("a cell added in the notebook stays after the cell it follows") {
    val mine = Vector(base(0), "c9" -> "val mineOnly = 0", base(1), base(2))
    val theirs = Vector("z" -> "val z = 0") ++ edit(base, "c", "val c = 30")
    assertEquals(
      merge(mine, theirs).cells.map(_._1),
      Vector("z", "a", "c9", "b", "c")
    )
    // its anchor removed on disk: falls back to the nearest surviving cell above, or the top
    assertEquals(merge(mine, base.drop(1)).cells.map(_._1), Vector("c9", "b", "c"))
  }

  test("a cell deleted in the notebook stays deleted, unless the disk changed it") {
    val mine = Vector(base(0), base(2))
    assertEquals(merge(mine, base), WorksheetSync.Merged(mine, Vector.empty))
    val theirs = edit(base, "b", "val b = 20")
    assertEquals(merge(mine, theirs).cells, theirs)
  }

  test("a cell deleted on disk goes, unless the notebook was editing it") {
    val theirs = Vector(base(0), base(2))
    assertEquals(merge(base, theirs), WorksheetSync.Merged(theirs, Vector.empty))
    val mine = edit(base, "b", "val b = 200")
    val m = merge(mine, theirs)
    assertEquals(m.cells, mine)
    assertEquals(m.conflicts, Vector("b"))
  }
