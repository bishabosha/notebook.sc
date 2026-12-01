package notebook.server

import notebook.core.{Cell, CellKind}

class DuplicateNamesSuite extends munit.FunSuite:

  private def names(source: String) = CellScan.definitions(source).map(_.name)

  private def cells(sources: (String, String)*): Vector[Cell] =
    sources.toVector.map((id, src) => Cell(id, CellKind.Code, src))

  private def clashes(id: String, ordered: Vector[Cell]) =
    DuplicateNames.clashes(id, ordered.find(_.id == id).get.source, ordered)

  test("definitions lists every kind of named top-level definition") {
    val src =
      """val a = 1
        |var b = 2
        |def c(x: Int) = x
        |object D
        |class E
        |case class F(x: Int)
        |enum G { case H }
        |type I = Int
        |given j: Ordering[Int] = Ordering.Int
        |lazy val k = 3
        |""".stripMargin
    assertEquals(names(src), Vector("a", "b", "c", "D", "E", "F", "G", "I", "j", "k"))
  }

  test("definitions includes the variables of top-level patterns") {
    assertEquals(names("val (a, b) = (1, 2)"), Vector("a", "b"))
    assertEquals(names("val x, y = 0"), Vector("x", "y"))
    assertEquals(names("val Some(n) = Option(1): @unchecked"), Vector("n"))
    assertEquals(names("val whole @ (h :: _) = List(1): @unchecked"), Vector("whole", "h"))
  }

  test("anonymous and wildcard definitions define no name") {
    assertEquals(names("given Ordering[Int] = Ordering.Int"), Vector.empty)
    assertEquals(names("val _ = println(1)"), Vector.empty)
    assertEquals(names("println(1)\n1 + 1"), Vector.empty)
  }

  test("a definition's span covers its name") {
    val src = "val answer = 42"
    val d = CellScan.definitions(src).head
    assertEquals(src.substring(d.from, d.to), "answer")
  }

  test("the lower definer clashes with the one above, and vice versa") {
    val ws = cells("c1" -> "val x = 1", "c2" -> "val y = x", "c3" -> "val x = 2")
    assertEquals(
      clashes("c3", ws),
      Vector(DuplicateNames.Clash("x", 4, 5, "c1", otherIsAbove = true))
    )
    assertEquals(
      clashes("c1", ws),
      Vector(DuplicateNames.Clash("x", 4, 5, "c3", otherIsAbove = false))
    )
    assertEquals(clashes("c2", ws), Vector.empty)
  }

  test("only the lower definer fails at run time") {
    val ws = cells("c1" -> "val x = 1", "c2" -> "val x = 2\nval z = 3")
    assertEquals(DuplicateNames.runError(clashes("c1", ws)), None)
    val err = DuplicateNames.runError(clashes("c2", ws)).get
    assert(err.contains("`x` is already defined above in cell c1"), err)
    assert(!err.contains("`z`"), err)
  }

  test("the nearest definer above is the one named") {
    val ws = cells("c1" -> "val x = 1", "c2" -> "def x = 2", "c3" -> "val x = 3")
    assertEquals(clashes("c3", ws).map(_.other), Vector("c2"))
  }

  test("clashes are by plain name across definition kinds") {
    val ws = cells("c1" -> "class A", "c2" -> "object A", "c3" -> "def f(x: Int) = x", "c4" -> "def f(s: String) = s")
    assertEquals(clashes("c2", ws).map(_.name), Vector("A"))
    assertEquals(clashes("c4", ws).map(_.name), Vector("f"))
  }

  test("an unsaved edit is checked instead of the stored source") {
    val ws = cells("c1" -> "val x = 1", "c2" -> "val y = 2")
    assertEquals(DuplicateNames.clashes("c2", "val x = 5", ws).map(_.name), Vector("x"))
    assertEquals(DuplicateNames.clashes("c1", "val renamed = 1", ws), Vector.empty)
  }

  test("text cells and a cell's own repeated name are not clashes") {
    val ws = Vector(
      Cell("t", CellKind.Text, "val x = 1"),
      Cell("c1", CellKind.Code, "val x = 1")
    )
    assertEquals(clashes("c1", ws), Vector.empty)
  }

  test("editor diagnostics are errors at the name") {
    val ws = cells("c1" -> "val x = 1", "c2" -> "val x = 2")
    val d = DuplicateNames.diagnostics(clashes("c1", ws)).head
    assertEquals((d.from, d.to, d.severity), (4, 5, "error"))
    assert(d.message.contains("also defined below in cell c2"), d.message)
  }

  test("a widget declaration and its managed cell are the one sanctioned duplicate") {
    val ws = Vector(
      Cell("n", CellKind.Code, "val n = slider(1, 10, 4)"),
      Cell("n--n", CellKind.Code, "val n: Int = 7", managedBy = Some("n")),
      Cell("other", CellKind.Code, "val n = 99")
    )
    val pair = ws.take(2)
    assertEquals(clashes("n", pair), Vector.empty)
    assertEquals(clashes("n--n", pair), Vector.empty)
    // the declaration still clashes with any OTHER definer
    assertEquals(clashes("n", ws).map(_.other), Vector("other"))
    assertEquals(clashes("other", ws).map(c => (c.other, c.otherIsAbove)), Vector(("n--n", true)))
  }

