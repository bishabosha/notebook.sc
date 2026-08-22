package notebook.server

import notebook.core.*

class ProbeContextSuite extends munit.FunSuite:

  private def cell(id: CellId, source: String) = Cell(id, CellKind.Code, source)

  private def assemble(
      cells: Vector[Cell],
      layout: Vector[CellId],
      id: CellId,
      source: String,
      deps: Map[CellId, Set[CellId]] = Map.empty
  ) = ProbeContext.assemble(cells, layout, cid => deps.getOrElse(cid, Set.empty), id, source)

  test("an upstream import reaches the probe without any DAG edge or name match"):
    // the dataframes-demo c4 shape: `DataFrame` resolves to the LIBRARY, so
    // no edge and no cell-defined name ever pulls the importing cell in
    val a = cell("a", "import scala.collection.mutable\nval seed = 1")
    val ctx = assemble(Vector(a), Vector("a", "b"), "b", "val m = mutable.Map(\"k\" -> 2)")
    assertEquals(ctx, Vector("import scala.collection.mutable"))

  test("import-only contribution does not inline the rest of the cell"):
    val a = cell("a", "import scala.collection.mutable\nval hidden = someUndefinedName")
    val ctx = assemble(Vector(a), Vector("a", "b"), "b", "val m = 1")
    // the broken `hidden` binding must not leak diagnostics into b's probe
    assert(!ctx.exists(_.contains("hidden")), ctx)
    assertEquals(ctx, Vector("import scala.collection.mutable"))

  test("imports never leak upward"):
    val below = cell("below", "import scala.collection.mutable\nval x = 1")
    val ctx = assemble(Vector(below), Vector("above", "below"), "above", "val m = 2")
    assertEquals(ctx, Vector.empty)

  test("an inlined dependency contributes its full source exactly once"):
    val a = cell("a", "import scala.collection.mutable\nval seed = 1")
    val ctx = assemble(
      Vector(a),
      Vector("a", "b"),
      "b",
      "val out = seed + 1",
      deps = Map("b" -> Set("a"))
    )
    assertEquals(ctx, Vector(a.source))

  test("name-resolution inlining still works and carries the imports along"):
    val a = cell("a", "import scala.collection.mutable\nval buf = mutable.ArrayBuffer(1)")
    // never evaluated (no edges): `buf` pulls a in by definition lookup
    val ctx = assemble(Vector(a), Vector("a", "b"), "b", "val n = buf.length")
    assertEquals(ctx, Vector(a.source))

  test("import contributions keep notebook position order"):
    val a = cell("a", "import java.time.LocalDate\nval one = 1")
    val b = cell("b", "import scala.collection.mutable\nval two = 2")
    val ctx = assemble(Vector(a, b), Vector("a", "b", "c"), "c", "val three = 3")
    assertEquals(ctx, Vector("import java.time.LocalDate", "import scala.collection.mutable"))
