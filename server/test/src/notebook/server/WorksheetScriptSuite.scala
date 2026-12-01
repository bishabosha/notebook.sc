package notebook.server

import notebook.core.{CellKind, DagEdge}

class WorksheetScriptSuite extends munit.FunSuite:

  private def split(text: String) = WorksheetScript.split(text)

  test("a blank line between top-level statements separates cells") {
    val text =
      """val xs = List(1, 2, 3)
        |val ys = xs.map(_ * 2)
        |
        |ys.sum
        |""".stripMargin
    assertEquals(
      split(text),
      Vector("val xs = List(1, 2, 3)\nval ys = xs.map(_ * 2)", "ys.sum")
    )
  }

  test("statements with no blank line between them share a cell") {
    assertEquals(split("val a = 1\nval b = 2\nprintln(a + b)\n"), Vector("val a = 1\nval b = 2\nprintln(a + b)"))
  }

  test("a blank line inside a definition's body does not split the cell") {
    val text =
      """def solve(input: String): Int =
        |  val lines = input.linesIterator.toVector
        |
        |  lines.length
        |
        |val answer = solve("a\nb")
        |""".stripMargin
    val cells = split(text)
    assertEquals(cells.length, 2)
    assert(cells(0).startsWith("def solve"), cells(0))
    assert(cells(0).endsWith("lines.length"), cells(0))
    assertEquals(cells(1), "val answer = solve(\"a\\nb\")")
  }

  test("several blank lines are one separator") {
    assertEquals(split("val a = 1\n\n\n\nval b = 2\n"), Vector("val a = 1", "val b = 2"))
  }

  test("whitespace-only lines count as blank") {
    assertEquals(split("val a = 1\n   \nval b = 2\n"), Vector("val a = 1", "val b = 2"))
  }

  test("a directive header separated by a blank line is its own cell") {
    val text =
      """//> using dep com.lihaoyi::os-lib:0.11.6
        |//> using scala 3.8.4
        |
        |val a = 1
        |""".stripMargin
    assertEquals(
      split(text),
      Vector("//> using dep com.lihaoyi::os-lib:0.11.6\n//> using scala 3.8.4", "val a = 1")
    )
  }

  test("a header with no blank line after it joins the first cell") {
    assertEquals(split("//> using scala 3.8.4\nval a = 1\n"), Vector("//> using scala 3.8.4\nval a = 1"))
  }

  test("comments attach to the statement they sit beside") {
    val text =
      """val a = 1 // trailing
        |// still about a
        |
        |// about b
        |val b = 2
        |""".stripMargin
    assertEquals(
      split(text),
      Vector("val a = 1 // trailing\n// still about a", "// about b\nval b = 2")
    )
  }

  test("a standalone comment paragraph joins the cell below it") {
    val text = "val a = 1\n\n// a note\n\nval b = 2\n"
    assertEquals(split(text), Vector("val a = 1", "// a note\n\nval b = 2"))
  }

  test("a blank line inside a block comment does not split") {
    val text =
      """val a = 1
        |/* a comment
        |
        |   with an empty line */
        |val b = 2
        |""".stripMargin
    assertEquals(split(text).length, 1)
  }

  test("no non-blank text is lost") {
    val text =
      """//> using scala 3.8.4
        |
        |import scala.collection.mutable
        |
        |// parse
        |case class P(x: Int, y: Int)
        |def parse(s: String): P = s match
        |  case s"$x,$y" => P(x.toInt, y.toInt)
        |
        |val p = parse("1,2") // trailing
        |
        |p.x + p.y
        |""".stripMargin
    def squash(s: String) = s.filterNot(_.isWhitespace)
    assertEquals(split(text).map(squash).mkString, squash(text))
    assertEquals(split(text).length, 5)
  }

  test("empty and blank files have no cells") {
    assertEquals(split(""), Vector.empty)
    assertEquals(split("\n\n  \n"), Vector.empty)
  }

  test("a comment-only file is one cell") {
    assertEquals(split("// nothing here yet\n"), Vector("// nothing here yet"))
  }

  test("ids come from the first defined name, else the position") {
    val text =
      """//> using scala 3.8.4
        |
        |val input = "abc"
        |
        |def solve1(s: String) = s.length
        |val extra = 1
        |
        |solve1(input)
        |""".stripMargin
    assertEquals(
      WorksheetScript.assignIds(split(text)).map(_._1),
      Vector("c1", "input", "solve1", "c4")
    )
  }

  test("ids are made unique and symbolic names fall back to the position") {
    val ids = WorksheetScript.assignIds(Vector("val a = 1", "val a = 2", "def +++(x: Int) = x")).map(_._1)
    assertEquals(ids, Vector("a", "a_2", "c3"))
  }

  test("load builds code cells in notebook order") {
    val ws = WorksheetScript.load("day01", "val a = 1\n\nval b = a + 1\n")
    assertEquals(ws.name, "day01")
    assertEquals(ws.cells.map(_.id), Vector("a", "b"))
    assert(ws.cells.forall(_.kind == CellKind.Code))
    assertEquals(ws.layouts.notebook, Vector("a", "b"))
    assertEquals(ws.edges, Vector(DagEdge("b", "a")))
  }

  test("seeded edges point at the nearest definer above, never below") {
    val text =
      """val a = 1
        |
        |val b = a + 1
        |
        |def f(x: Int) = x + later
        |
        |val later = 3
        |
        |f(a) + b
        |""".stripMargin
    val ws = WorksheetScript.load("w", text)
    assertEquals(ws.cells.map(_.id), Vector("a", "b", "f", "later", "c5"))
    assertEquals(
      ws.edges.toSet,
      Set(DagEdge("b", "a"), DagEdge("c5", "a"), DagEdge("c5", "b"), DagEdge("c5", "f"))
    )
  }

  test("a widget statement is lifted into a cell of its own") {
    val text =
      """import notebook.api.*
        |val suffix = select(Seq("", "_example")) // which input
        |val input = "day01" + suffix
        |val n = notebook.api.slider(1, 10, 4)
        |val t = api.text("x"); val after = 1
        |""".stripMargin
    assertEquals(
      split(text),
      Vector(
        "import notebook.api.*",
        "val suffix = select(Seq(\"\", \"_example\")) // which input",
        "val input = \"day01\" + suffix",
        "val n = notebook.api.slider(1, 10, 4)",
        "val t = api.text(\"x\");",
        "val after = 1"
      )
    )
  }

  test("only a whole-right-hand-side widget call is lifted") {
    assertEquals(split("val a = 1\nval b = slider(1, 10, 4) * 2\nval c = xs.select(1)\n").length, 1)
  }

