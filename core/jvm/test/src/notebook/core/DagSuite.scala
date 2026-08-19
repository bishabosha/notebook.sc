package notebook.core

class DagSuite extends munit.FunSuite:

  //   a <- b <- d
  //   a <- c <- d
  val diamond = Dag.fromEdges(
    Vector(DagEdge("b", "a"), DagEdge("c", "a"), DagEdge("d", "b"), DagEdge("d", "c"))
  )

  test("dependents are direct only"):
    assertEquals(diamond.dependentsOf("a"), Set[CellId]("b", "c"))

  test("transitive dependents exclude self"):
    assertEquals(diamond.transitiveDependents("a"), Set[CellId]("b", "c", "d"))
    assertEquals(diamond.transitiveDependents("d"), Set.empty[CellId])

  test("evaluation plan is topological, dependencies first"):
    val plan = diamond.evaluationPlan("a").toOption.get
    assertEquals(plan.head, "a")
    assertEquals(plan.last, "d")
    assert(plan.indexOf("b") > plan.indexOf("a"))
    assert(plan.indexOf("c") > plan.indexOf("a"))

  test("cycles are reported"):
    val cyclic = Dag.fromEdges(Vector(DagEdge("a", "b"), DagEdge("b", "a")))
    assert(cyclic.evaluationPlan("a").isLeft)

  test("hash chain invalidates downstream"):
    val cells = Vector(
      Cell("a", CellKind.Code, "val x = 1"),
      Cell("b", CellKind.Code, "val y = x + 1"),
      Cell("z", CellKind.Code, "val unrelated = 0")
    )
    val dag = Dag.fromEdges(Vector(DagEdge("b", "a")))
    val h1 = Hashing.cellHashes(cells, dag)
    val edited = cells.updated(0, Cell("a", CellKind.Code, "val x = 2"))
    val h2 = Hashing.cellHashes(edited, dag)
    assertNotEquals(h1("a"), h2("a"))
    assertNotEquals(h1("b"), h2("b")) // downstream invalidated
    assertEquals(h1("z"), h2("z")) // unrelated cell untouched

class UsingDirectivesSuite extends munit.FunSuite:

  test("parses deps and ignores other lines"):
    val src =
      """//> using dep io.github.bishabosha::dataframe-nt::0.1.6-SNAPSHOT
        |//> using scala 3.8.4
        |// a normal comment
        |val x = 1
        |""".stripMargin
    assertEquals(
      UsingDirectives.dependencies(src),
      Vector("io.github.bishabosha::dataframe-nt::0.1.6-SNAPSHOT")
    )
    assertEquals(UsingDirectives.parse(src).map(_.key), Vector("dep", "scala"))

  test("quoted values"):
    val src = """//> using dep "org.typelevel::cats-core::2.12.0""""
    assertEquals(UsingDirectives.dependencies(src), Vector("org.typelevel::cats-core::2.12.0"))

  test("scala version and options directives"):
    val cells = Vector(
      Cell("a", CellKind.Code, "//> using scala nightly\n//> using options -Werror -Wvalue-discard\nval x = 1"),
      Cell("b", CellKind.Code, "//> using option -deprecation\nval y = 2"),
      Cell("t", CellKind.Text, "//> using scala 9.9.9")
    )
    assertEquals(UsingDirectives.scalaVersion(cells), Some("nightly"))
    assertEquals(
      UsingDirectives.scalacOptions(cells),
      Vector("-Werror", "-Wvalue-discard", "-deprecation")
    )
    assertEquals(UsingDirectives.scalaVersion(cells.drop(2)), None)

class WorkspaceFormatSuite extends munit.FunSuite:

  val ws = Workspace(
    name = "demo",
    cells = Vector(
      Cell("c1", CellKind.Code, "val x = 1\nval y = x * 2"),
      Cell("c2", CellKind.Text, "# Notes\nSome *markdown*.")
    ),
    edges = Vector(DagEdge("c2", "c1")),
    layouts = Layouts(
      notebook = Vector("c1", "c2"),
      graph = Vector(NodePos("c1", 40, 40), NodePos("c2", 40, 160))
    )
  )

  test("round-trips through scala-object-notation"):
    val text = WorkspaceFormat.render(ws)
    assertEquals(WorkspaceFormat.parse(text), Right(ws))

  test("rendered file is a bare expression, no binding"):
    val text = WorkspaceFormat.render(ws)
    assert(text.startsWith("("), text)
    assert(!text.contains("val Workspace"), text)
    assert(!text.contains("package"), text)

class WorkspaceEditSuite extends munit.FunSuite:

  val ws = Workspace(
    name = "w",
    cells = Vector(Cell("a", CellKind.Code, ""), Cell("b", CellKind.Code, "")),
    edges = Vector.empty,
    layouts = Layouts(Vector("a", "b"), Vector.empty)
  )

  test("addCell with after=None inserts at the top"):
    val out = ws.addCell(Cell("t", CellKind.Code, ""), after = None)
    assertEquals(out.cells.map(_.id), Vector[CellId]("t", "a", "b"))
    assertEquals(out.layouts.notebook, Vector[CellId]("t", "a", "b"))

  test("addCell inserts after the given cell"):
    val out = ws.addCell(Cell("m", CellKind.Code, ""), after = Some("a"))
    assertEquals(out.cells.map(_.id), Vector[CellId]("a", "m", "b"))
    assertEquals(out.layouts.notebook, Vector[CellId]("a", "m", "b"))

  test("addCell after the last cell appends"):
    val out = ws.addCell(Cell("z", CellKind.Code, ""), after = Some("b"))
    assertEquals(out.cells.map(_.id), Vector[CellId]("a", "b", "z"))

  test("addCell after a missing cell appends"):
    val out = ws.addCell(Cell("z", CellKind.Code, ""), after = Some("gone"))
    assertEquals(out.cells.map(_.id), Vector[CellId]("a", "b", "z"))


class TypeInfoSuite extends munit.FunSuite:

  test("simple types pass through"):
    val t = TypeInfo.of("Vector[Point]")
    assertEquals(t.short, "Vector[Point]")
    assertEquals(t.full, "Vector[Point]")

  test("ANSI escapes are stripped"):
    val esc = "\u001b"
    val t = TypeInfo.of(s"${esc}[33mMirror${esc}[0m.Of[${esc}[35mFoo${esc}[0m]")
    assertEquals(t.short, "Mirror.Of[Foo]")
    assertEquals(t.full, "Mirror.Of[Foo]")

  test("refinements collapse in short, indent in full"):
    val raw = "Mirror.Product{ type MirroredType = Foo; type MirroredLabel = \"Foo\" }"
    val t = TypeInfo.of(raw)
    assertEquals(t.short, "Mirror.Product{…}")
    assert(t.full.contains("\n"), t.full)
    assert(t.full.linesIterator.exists(_.trim == "type MirroredType = Foo"), t.full)

  test("overlong shorts truncate"):
    val t = TypeInfo.of("A" * 100)
    assert(t.short.length <= 60)
    assert(t.short.endsWith("…"))


class TypeTreeSuite extends munit.FunSuite:

  import TypeNode.*

  test("round-trips through the flat arena encoding"):
    val node = Refined(
      Ref("Mirror.Product"),
      Vector("type", "type"),
      Vector("MirroredType", "MirroredLabel"),
      Vector(Ref("Foo"), Constant("\"Foo\""))
    )
    assertEquals(TypeTree.fromNode(node).root, node)
    val nested = Applied(Ref("Vector"), Vector(NamedTupleOf(Vector("x", "y"), Vector(Ref("Int"), Ref("Int")))))
    assertEquals(TypeTree.fromNode(nested).root, nested)
    val fn = FunctionOf(Vector(Ref("Int"), Ref("String")), Infix("|", Vector(Ref("A"), Ref("B"))))
    assertEquals(TypeTree.fromNode(fn).root, fn)

  test("empty and malformed trees decode safely"):
    assertEquals(TypeTree.empty.root, Other(""))
    // backwards/self child indices are ignored rather than looping
    val bad = TypeTree(Vector(TypeTree.Node("applied", children = Vector(0))))
    assertEquals(bad.root, Other(""))
