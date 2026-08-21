package notebook.kernel

import notebook.core.{DisplayValue, TypeNode}
import notebook.core.KernelProtocol.KernelResponse.*

class EvaluatorSuite extends munit.FunSuite:

  override def munitTimeout = scala.concurrent.duration.Duration(120, "s")

  lazy val evaluator = Evaluator(Nil)

  test("evaluates a cell and reports its bindings"):
    evaluator.eval("a", "val x = 21\nval greeting = \"hello\"") match
      case ev: Evaluated =>
        val id = ev.id
        val bindings = ev.bindings
        val display = ev.display
        val used = ev.usedNames
        val deps = ev.dependsOn
        val stdout = ev.stdout
        assertEquals(id, "a")
        assertEquals(bindings.map(_.name).sorted, Vector("greeting", "x"))
        assertEquals(bindings.map(b => b.name -> b.tpe.short).toMap, Map("x" -> "Int", "greeting" -> "String"))
        assertEquals(deps, Vector.empty)
      case other => fail(s"unexpected: $other")

  test("binding types come from TASTy, not erased signatures"):
    evaluator.eval("types", "case class Rec(label: String, n: Int)\nval recs = Vector(Rec(\"a\", 1))\nval pairs = Map(1 -> List(\"x\"))") match
      case ev: Evaluated =>
        val bindings = ev.bindings
        val types = bindings.map(b => b.name -> b.tpe.short).toMap
        assertEquals(types.get("recs"), Some("Vector[Rec]"))
        assertEquals(types.get("pairs"), Some("Map[Int, List[String]]"))
      case other => fail(s"unexpected: $other")

  test("dependent cell sees upstream bindings and reports the edge"):
    evaluator.eval("b", "val y = x * 2\ny") match
      case ev: Evaluated =>
        val bindings = ev.bindings
        val display = ev.display
        val used = ev.usedNames
        val deps = ev.dependsOn
        assertEquals(deps, Vector("a"))
        assert(used.contains("x"))
        assertEquals(display, Some(DisplayValue.Atom("Int", "42")))
      case other => fail(s"unexpected: $other")

  test("stdout is captured, not leaked"):
    evaluator.eval("c", """println("side effect")""") match
      case ev: Evaluated =>
        val stdout = ev.stdout
        assertEquals(stdout.trim, "side effect")
      case other                               => fail(s"unexpected: $other")

  test("re-evaluation shadows previous generation"):
    evaluator.eval("a", "val x = 100")
    evaluator.eval("b", "val y = x * 2\ny") match
      case ev: Evaluated =>
        val display = ev.display
        val deps = ev.dependsOn
        assertEquals(display, Some(DisplayValue.Atom("Int", "200")))
        assertEquals(deps, Vector("a"))
      case other => fail(s"unexpected: $other")

  test("compile errors surface as diagnostics"):
    evaluator.eval("bad", "val z: Int = \"nope\"") match
      case EvalFailed(_, _, diagnostics, _) =>
        assert(diagnostics.exists(_.severity == "error"))
        assertEquals(diagnostics.head.line, 1)
      case other => fail(s"unexpected: $other")

  test("runtime failures are reported with the cause"):
    evaluator.eval("boom", "val k = 1 / 0") match
      case EvalFailed(_, message, _, _) => assert(message.contains("ArithmeticException"), message)
      case other                        => fail(s"unexpected: $other")

  test("collections of case classes render as tables"):
    evaluator.eval("t", "case class P(name: String, n: Int)\nSeq(P(\"a\", 1), P(\"b\", 2))") match
      case ev: Evaluated if ev.display.exists(_.isInstanceOf[DisplayValue.Table]) =>
        val DisplayValue.Table(cols, rows, total) = ev.display.get: @unchecked
        assertEquals(cols.map(_.name), Vector("name", "n"))
        assertEquals(rows, Vector(Vector("a", "1"), Vector("b", "2")))
        assertEquals(total, 2)
      case other => fail(s"unexpected: $other")

  test("dataframes render as tables and page through fetchSlice"):
    evaluator.eval(
      "df",
      """case class Person(name: String, age: Int)
        |val people = (1 to 60).toList.map(i => Person(s"p$i", i))
        |val frame = ntdataframe.DataFrame.from(people)
        |frame""".stripMargin
    ) match
      case ev: Evaluated if ev.display.exists(_.isInstanceOf[DisplayValue.Table]) =>
        val DisplayValue.Table(cols, rows, total) = ev.display.get: @unchecked
        assertEquals(cols.map(_.name), Vector("name", "age"))
        assertEquals(total, 60)
        assertEquals(rows.length, 50)
        assertEquals(rows.head, Vector("p1", "1"))
      case other => fail(s"unexpected: $other")
    evaluator.fetchSlice("df", "frame", 50, 100) match
      case Sliced(rows, _, total) =>
        assertEquals(total, 60)
        assertEquals(rows.length, 10)
        assertEquals(rows.head, Vector("p51", "51"))
      case other => fail(s"unexpected: $other")

  test("Html-wrapped strings display as foreign html"):
    evaluator.eval("html", """notebook.kernel.Html("<h1>chart</h1>")""") match
      case ev: Evaluated =>
        val display = ev.display
        assertEquals(display, Some(DisplayValue.Html("<h1>chart</h1>")))
      case other => fail(s"unexpected: $other")

  test("Html renders foreign even without static type information"):
    evaluator.eval("htmlDyn", """val page: Any = notebook.kernel.Html("<p>x</p>")
                                |page""".stripMargin) match
      case ev: Evaluated =>
        val display = ev.display
        assertEquals(display, Some(DisplayValue.Html("<p>x</p>")))
      case other => fail(s"unexpected: $other")

  test("type definitions, methods and givens are visible in other cells"):
    evaluator.eval(
      "defs",
      """case class Shape(w: Int, h: Int)
        |object ShapeOps { val unit = Shape(1, 1) }
        |type Pair = (Int, Int)
        |def area(s: Shape): Int = s.w * s.h
        |given Ordering[Shape] = Ordering.by(area)
        |""".stripMargin
    ) match
      case e: Evaluated =>
        assert(e.exports.contains("Shape"), e.exports)
        assert(e.exports.contains("ShapeOps"), e.exports)
        assert(e.exports.contains("Pair"), e.exports)
        assert(e.exports.contains("area"), e.exports)
        assert(e.exports.exists(_.startsWith("given_")), e.exports)
      case other => fail(s"unexpected: $other")

    evaluator.eval(
      "useDefs",
      """val shapes = List(Shape(2, 3), ShapeOps.unit).sorted
        |val p: Pair = (1, 2)
        |area(shapes.head)
        |""".stripMargin
    ) match
      case e: Evaluated =>
        assertEquals(e.dependsOn, Vector("defs"))
        assertEquals(e.display, Some(DisplayValue.Atom("Int", "1")))
        assertEquals(e.bindings.map(b => b.name -> b.tpe.short).toMap.get("shapes"), Some("List[Shape]"))
      case other => fail(s"unexpected: $other")

  test("named tuples render with their labels via compile-time derivation"):
    evaluator.eval(
      "nt",
      """val row = (name = "a", n = 1)
        |val rows = Vector((name = "a", n = 1), (name = "b", n = 2))
        |val none = Vector.empty[(name: String, n: Int)]
        |""".stripMargin
    ) match
      case e: Evaluated =>
        val byName = e.bindings.map(b => b.name -> b.display).toMap
        byName("row") match
          case DisplayValue.Struct(_, names, values) =>
            assertEquals(names, Vector("name", "n"))
            assertEquals(values, Vector(DisplayValue.Atom("String", "a"), DisplayValue.Atom("Int", "1")))
          case other => fail(s"row not a labelled struct: $other")
        byName("rows") match
          case DisplayValue.Table(cols, rowsOut, total) =>
            assertEquals(cols.map(_.name), Vector("name", "n"))
            assertEquals(rowsOut, Vector(Vector("a", "1"), Vector("b", "2")))
            assertEquals(total, 2)
          case other => fail(s"rows not a labelled table: $other")
        // empty collection: schema derivable only from the static type
        byName("none") match
          case DisplayValue.Table(cols, rowsOut, total) =>
            assertEquals(cols.map(_.name), Vector("name", "n"))
            assertEquals(rowsOut, Vector.empty[Vector[String]])
            assertEquals(total, 0)
          case other => fail(s"none not a labelled table: $other")
        // instrumentation must not leak into exports
        assert(!e.exports.exists(_.startsWith("__")), e.exports)
      case other => fail(s"unexpected: $other")

  test("derivation recurses through nested collections and named-tuple fields"):
    evaluator.eval(
      "nested",
      """val grid = Vector.tabulate(2, 2)((x = _, y = _))
        |val mix = (pt = (x = 1, y = 2), tag = "t")
        |""".stripMargin
    ) match
      case e: Evaluated =>
        val byName = e.bindings.map(b => b.name -> b.display).toMap
        // Vector[Vector[(x: Int, y: Int)]] -> sequence of labelled tables
        byName("grid") match
          case DisplayValue.Sequence(_, items, _, _) =>
            assertEquals(items.length, 2)
            items.foreach {
              case DisplayValue.Table(cols, rows, _) =>
                assertEquals(cols.map(_.name), Vector("x", "y"))
                assertEquals(rows.length, 2)
              case other => fail(s"inner not a labelled table: $other")
            }
          case other => fail(s"grid not a sequence: $other")
        // labels survive inside nested named tuples
        byName("mix") match
          case DisplayValue.Struct(_, names, values) =>
            assertEquals(names, Vector("pt", "tag"))
            values.head match
              case DisplayValue.Struct(_, innerNames, _) =>
                assertEquals(innerNames, Vector("x", "y"))
              case other => fail(s"pt not a labelled struct: $other")
          case other => fail(s"mix not a struct: $other")
      case other => fail(s"unexpected: $other")

  test("truncated sequences report the full size"):
    evaluator.eval("longseq", "val many = (1 to 250).toVector") match
      case e: Evaluated =>
        e.bindings.head.display match
          case DisplayValue.Sequence(_, items, truncated, total) =>
            assertEquals(items.length, 100)
            assert(truncated)
            assertEquals(total, 250)
          case other => fail(s"not a sequence: $other")
      case other => fail(s"unexpected: $other")

  test("fetchSlice reads full data from the live value without re-evaluation"):
    evaluator.eval("sliceme", "val rows = Vector.tabulate(300)(i => (n = i, sq = i * i))\nval nums = (1 to 300).toList")
    // table-shaped: raw rows, order matching the display's columns
    evaluator.fetchSlice("sliceme", "rows", 0, 300) match
      case Sliced(rows, items, total) =>
        assertEquals(total, 300)
        assertEquals(rows.length, 300)
        assertEquals(rows(299), Vector("299", (299 * 299).toString))
        assertEquals(items, Vector.empty)
      case other => fail(s"unexpected: $other")
    // non-table collection: rendered items
    evaluator.fetchSlice("sliceme", "nums", 100, 50) match
      case Sliced(rows, items, total) =>
        assertEquals(total, 300)
        assertEquals(items.length, 50)
        assertEquals(items.head, DisplayValue.Atom("Int", "101"))
      case other => fail(s"unexpected: $other")
    // unknown binding is a clean error
    evaluator.fetchSlice("sliceme", "nope", 0, 10) match
      case SliceError(msg) => assert(msg.contains("nope"), msg)
      case other           => fail(s"unexpected: $other")

  test("bindings come back in definition order"):
    evaluator.eval("order", "val zebra = 1\nval apple = 2\nval mango = 3") match
      case e: Evaluated =>
        assertEquals(e.bindings.map(_.name), Vector("zebra", "apple", "mango"))
      case other => fail(s"unexpected: $other")

  test("Array and IArray of named tuples keep their labels"):
    evaluator.eval(
      "arrays",
      """val arr = Array((x = 1, y = 2), (x = 3, y = 4))
        |val iarr = IArray((x = 5, y = 6))
        |val emptyIarr = IArray.empty[(x: Int, y: Int)]
        |val nestedArr = Array(Vector((x = 7, y = 8)))
        |""".stripMargin
    ) match
      case e: Evaluated =>
        val byName = e.bindings.map(b => b.name -> b.display).toMap
        for name <- Vector("arr", "iarr", "emptyIarr") do
          byName(name) match
            case DisplayValue.Table(cols, _, _) =>
              assertEquals(cols.map(_.name), Vector("x", "y"), name)
            case other => fail(s"$name not a labelled table: $other")
        byName("arr") match
          case DisplayValue.Table(_, rows, total) =>
            assertEquals(rows, Vector(Vector("1", "2"), Vector("3", "4")))
            assertEquals(total, 2)
          case other => fail(s"unexpected: $other")
        // recursion through Array works too
        byName("nestedArr") match
          case DisplayValue.Sequence("Array", items, _, 1) =>
            items.head match
              case DisplayValue.Table(cols, _, _) => assertEquals(cols.map(_.name), Vector("x", "y"))
              case other                          => fail(s"inner not labelled: $other")
          case other => fail(s"nestedArr not a derived sequence: $other")
      case other => fail(s"unexpected: $other")

  test("uniform nested sequences render as a grid"):
    evaluator.eval(
      "grid",
      """val grid = Vector.tabulate(120, 3)((r, c) => r * 10 + c)
        |val jagged = Vector(Vector(1), Vector(1, 2))
        |val arrGrid = Array.tabulate(4, 2)((r, c) => r + c)
        |""".stripMargin
    ) match
      case e: Evaluated =>
        val byName = e.bindings.map(b => b.name -> b.display).toMap
        byName("grid") match
          case DisplayValue.Table(cols, rows, total) =>
            assertEquals(cols.map(_.name), Vector("0", "1", "2"))
            assertEquals(rows.length, 50) // preview capped
            assertEquals(total, 120)
            assertEquals(rows(1), Vector("10", "11", "12"))
          case other => fail(s"grid not a table: $other")
        byName("jagged") match
          case _: DisplayValue.Sequence => ()
          case other                    => fail(s"jagged should stay a sequence: $other")
        byName("arrGrid") match
          case DisplayValue.Table(cols, _, total) =>
            assertEquals(cols.map(_.name), Vector("0", "1"))
            assertEquals(total, 4)
          case other => fail(s"arrGrid not a table: $other")
      case other => fail(s"unexpected: $other")
    // show-all fetches full grid rows
    evaluator.fetchSlice("grid", "grid", 0, 120) match
      case Sliced(rows, items, total) =>
        assertEquals(rows.length, 120)
        assertEquals(total, 120)
        assertEquals(rows(119), Vector("1190", "1191", "1192"))
        assertEquals(items, Vector.empty)
      case other => fail(s"unexpected: $other")

  test("binding types carry a structural syntax tree"):
    evaluator.eval(
      "ttree",
      """case class Bar(n: Int)
        |val vec = Vector(Bar(1))
        |val mir = summon[scala.deriving.Mirror.Of[Bar]]
        |val nt = Vector((x = 1, y = 2))
        |""".stripMargin
    ) match
      case e: Evaluated =>
        val byName = e.bindings.map(b => b.name -> b.tpe.tree.root).toMap
        byName("vec") match
          case TypeNode.Applied(TypeNode.Ref(tycon), args) =>
            assertEquals(tycon, "Vector")
            assertEquals(args, Vector(TypeNode.Ref("Bar")))
          case other => fail(s"vec tree: $other")
        byName("mir") match
          case TypeNode.Refined(base, kinds, names, values) =>
            assert(names.contains("MirroredElemTypes"), names)
            assert(kinds.forall(_ == "type"), kinds)
          case other => fail(s"mir tree: $other")
        byName("nt") match
          case TypeNode.Applied(_, Vector(TypeNode.NamedTupleOf(names, values))) =>
            assertEquals(names, Vector("x", "y"))
            assertEquals(values, Vector(TypeNode.Ref("Int"), TypeNode.Ref("Int")))
          case other => fail(s"nt tree: $other")
      case other => fail(s"unexpected: $other")

  test("trailing-expression results carry their declared type"):
    evaluator.eval("restype", "case class Box(n: Int)\nVector(Box(1), Box(2))") match
      case e: Evaluated =>
        assertEquals(e.resultType.map(_.short), Some("Vector[Box]"))
        assert(e.resultType.exists(_.tree.nodes.nonEmpty))
      case other => fail(s"unexpected: $other")
    evaluator.eval("norestype", "val a = 1") match
      case e: Evaluated => assertEquals(e.resultType, None)
      case other        => fail(s"unexpected: $other")

  test("reports a compile/exec timing breakdown within the total duration"):
    evaluator.eval("timing", "val slow = { Thread.sleep(150); 1 }") match
      case ev: notebook.core.KernelProtocol.KernelResponse.Evaluated =>
        assert(ev.compileMs > 0, s"compileMs=${ev.compileMs}")
        assert(ev.execMs >= 150, s"execMs=${ev.execMs} should include the 150ms sleep")
        assert(
          ev.compileMs + ev.execMs <= ev.durationMs,
          s"compile ${ev.compileMs} + exec ${ev.execMs} must fit in total ${ev.durationMs}"
        )
      case other => fail(s"unexpected: $other")

  test("resident compiler: warm compiles are far cheaper than the session's first"):
    val fresh = Evaluator(Nil) // own instance: this test must own the cold compile
    def compileMsOf(id: String, src: String): Long = fresh.eval(id, src) match
      case e: notebook.core.KernelProtocol.KernelResponse.Evaluated => e.compileMs
      case other                                                    => fail(s"unexpected: $other")
    val cold = compileMsOf("w0", "val a0 = 1")
    // chained references also prove cross-generation resolution comes from the
    // retained symbol table (generation outDirs are not on the classpath)
    val warm = (1 to 3).map(i => compileMsOf(s"w$i", s"val a$i = a${i - 1} + 1"))
    assert(
      warm.min <= cold / 4,
      s"warm compiles $warm vs cold $cold — resident context not being reused?"
    )

  test("earlier generations survive a compiler-state discard (post-cancel bug)"):
    val fresh = Evaluator(Nil)
    def ok(id: String, src: String): Unit = fresh.eval(id, src) match
      case _: notebook.core.KernelProtocol.KernelResponse.Evaluated => ()
      case other => fail(s"eval $id failed: $other")
    ok("g1", "val base = 10")
    ok("g2", "val doubled = base * 2")
    // a cancellation mid-compile discards the resident base — cells compiled
    // before the discard must still resolve (from their classfiles) afterwards
    fresh.discardCompilerState()
    ok("g3", "val proof = base + doubled") // upstream from BEFORE the discard
    ok("g4", "val chained = proof + 1") // and mixing pre- and post-discard

  test("widget declarations register during evaluation"):
    val src =
      """notebook.kernel.Widgets.select("category", List("food", "rent"))
        |notebook.kernel.Widgets.text("pattern")
        |notebook.kernel.Widgets.button("apply")
        |val marker = 1
        |""".stripMargin
    evaluator.eval("w", src) match
      case ev: Evaluated =>
        assertEquals(
          ev.widgets.map(_.name),
          Vector("category", "pattern", "apply")
        )
        assertEquals(
          ev.widgets.head.spec,
          notebook.core.WidgetSpec.Select(Vector("food", "rent"), "food")
        )
      case other => fail(s"unexpected: $other")

  test("cells without declarations register no widgets"):
    evaluator.eval("nw", "val q = 5") match
      case ev: Evaluated => assertEquals(ev.widgets, Vector.empty)
      case other         => fail(s"unexpected: $other")

  test("a managed cell's synthesized source evaluates like any cell"):
    val src = notebook.core.WidgetSpec.sourceFor(
      "category",
      notebook.core.WidgetSpec.Select(Vector("food", "rent"), "food"),
      "rent"
    )
    evaluator.eval("w--category", src) match
      case ev: Evaluated =>
        assertEquals(ev.bindings.map(_.name), Vector("category"))
        assertEquals(ev.bindings.head.tpe.short, "String")
      case other => fail(s"unexpected: $other")

  test("form declarations register with typed fields"):
    val src =
      """notebook.kernel.Widgets.form("rule")(
        |  notebook.kernel.Widgets.field.text("pattern"),
        |  notebook.kernel.Widgets.field.select("category", List("food", "rent"))
        |)
        |val fmarker = 1
        |""".stripMargin
    evaluator.eval("wf", src) match
      case ev: Evaluated =>
        assertEquals(ev.widgets.map(_.name), Vector("rule"))
        ev.widgets.head.spec match
          case notebook.core.WidgetSpec.Form(fields) =>
            assertEquals(fields.map(_.name), Vector("pattern", "category"))
          case other => fail(s"not a form: $other")
      case other => fail(s"unexpected: $other")

  test("a form's managed-cell source evaluates to a named tuple"):
    val form = notebook.core.WidgetSpec.Form(
      Vector(
        notebook.core.FormField("pattern", notebook.core.FieldSpec.TextInput("")),
        notebook.core.FormField("weight", notebook.core.FieldSpec.IntSlider(0, 9, 1, 3))
      )
    )
    val value = notebook.core.WidgetSpec.encodeFields(Seq("pattern" -> "x\"y", "weight" -> "7"))
    val src = notebook.core.WidgetSpec.sourceFor("rule", form, value)
    evaluator.eval("wf--rule", src) match
      case ev: Evaluated =>
        assertEquals(ev.bindings.map(_.name), Vector("rule"))
      case other => fail(s"unexpected: $other")
    evaluator.eval("wfuse", "val chosen = rule.pattern + \"/\" + rule.weight\nchosen") match
      case ev: Evaluated =>
        assertEquals(ev.display, Some(DisplayValue.Atom("String", "x\"y/7")))
      case other => fail(s"unexpected: $other")

  test("reactive vars: declare, read via managed source, set reports the write"):
    evaluator.eval("rv", "notebook.kernel.Vars.reactive(\"counter\", List(1, 2))") match
      case ev: Evaluated =>
        assertEquals(ev.widgets.map(_.name), Vector("counter"))
        assertEquals(ev.widgets.head.spec, notebook.core.WidgetSpec.ReactiveVar("scala.collection.immutable.List[scala.Int]"))
      case other => fail(s"unexpected: $other")
    val managedSrc = notebook.core.WidgetSpec
      .sourceFor("counter", notebook.core.WidgetSpec.ReactiveVar("scala.collection.immutable.List[scala.Int]"), "")
    evaluator.eval("rv--counter", managedSrc) match
      case ev: Evaluated => assertEquals(ev.bindings.map(_.name), Vector("counter"))
      case other         => fail(s"unexpected: $other")
    evaluator.eval("rvwrite", "notebook.kernel.Vars.update[List[Int]](\"counter\", 3 :: _)\nval done = true") match
      case ev: Evaluated => assertEquals(ev.varWrites, Vector("counter"))
      case other         => fail(s"unexpected: $other")
    // the managed cell re-read sees the updated value
    evaluator.eval("rv--counter", managedSrc) match
      case ev: Evaluated =>
        assert(ev.bindings.head.display.toString.contains("3"), ev.bindings.head.display.toString)
      case other => fail(s"unexpected: $other")

  test("writing an upstream cell's var raises a warning"):
    evaluator.eval("vo", "var counterVar = 1")
    evaluator.eval("vw", "counterVar = 5\nval touched = counterVar") match
      case ev: Evaluated =>
        assert(ev.warnings.nonEmpty, "expected a cross-cell var write warning")
        assert(ev.warnings.head.contains("counterVar"), ev.warnings.head)
        assert(ev.warnings.head.contains("'vo'"), ev.warnings.head)
      case other => fail(s"unexpected: $other")

  test("compound assignment to an upstream var also warns"):
    evaluator.eval("vw2", "counterVar += 1\nval touched2 = counterVar") match
      case ev: Evaluated =>
        assert(ev.warnings.nonEmpty, "expected a warning for +=")
      case other => fail(s"unexpected: $other")

  test("cells mutating their own vars do not warn"):
    evaluator.eval("vown", "var local = 0\nlocal += 41\nval r = local + 1") match
      case ev: Evaluated => assertEquals(ev.warnings, Vector.empty)
      case other         => fail(s"unexpected: $other")

  test("reactive var handle: typed writes and an automatic writer edge"):
    evaluator.eval("rvh", "val gauge = notebook.kernel.Vars.reactive(\"gauge\", 10)") match
      case ev: Evaluated =>
        assertEquals(ev.widgets.map(_.name), Vector("gauge"))
        val handle = ev.bindings.find(_.name == "gauge")
        assert(handle.exists(_.tpe.short.contains("ReactiveVar[Int]")), handle.map(_.tpe.short).toString)
      case other => fail(s"unexpected: $other")
    // writer references the handle binding — no name string, no type param,
    // and the dependency on the declaring cell comes from ordinary scanning
    evaluator.eval("rvhw", "gauge.update(_ + 5)\nval bumped = true") match
      case ev: Evaluated =>
        assertEquals(ev.varWrites, Vector("gauge"))
        assertEquals(ev.dependsOn, Vector("rvh"))
      case other => fail(s"unexpected: $other")
    // typed misuse fails at compile time, not at runtime
    evaluator.eval("rvhbad", "gauge.update(_ :+ \"nope\")") match
      case _: EvalFailed => ()
      case other         => fail(s"expected a compile error, got: $other")

  test("a trailing assignment is not captured as a named tuple"):
    evaluator.eval("assignEnd", "var testWrite = 23\ntestWrite = 47") match
      case ev: Evaluated =>
        assertEquals(ev.display, None)
        assertEquals(ev.resultType, None)
        assertEquals(ev.bindings.map(_.name), Vector("testWrite"))
      case other => fail(s"unexpected: $other")
    // a real trailing read still captures normally
    evaluator.eval("assignEnd", "var testWrite = 23\ntestWrite = 47\ntestWrite") match
      case ev: Evaluated =>
        assertEquals(ev.display, Some(DisplayValue.Atom("Int", "47")))
      case other => fail(s"unexpected: $other")
    // and an intentional named-tuple result is untouched
    evaluator.eval("ntEnd", "val n = 5\n(testValue = n)") match
      case ev: Evaluated =>
        assert(ev.resultType.exists(_.short.contains("testValue")), ev.resultType.toString)
      case other => fail(s"unexpected: $other")

  test("writing an unchanged value does not propagate"):
    evaluator.eval("cv", "val cvh = notebook.kernel.Vars.reactive(\"conv\", 56)")
    evaluator.eval("cvw", "cvh.set(56)\nval same = true") match
      case ev: Evaluated => assertEquals(ev.varWrites, Vector.empty)
      case other         => fail(s"unexpected: $other")
    evaluator.eval("cvw", "cvh.set(57)\nval bumped = true") match
      case ev: Evaluated => assertEquals(ev.varWrites, Vector("conv"))
      case other         => fail(s"unexpected: $other")
    // and back-to-back: second identical write in a fresh eval stays silent
    evaluator.eval("cvw", "cvh.set(57)\nval again = true") match
      case ev: Evaluated => assertEquals(ev.varWrites, Vector.empty)
      case other         => fail(s"unexpected: $other")

  test("writer cells read through the handle: peek/updateAndGet, no binding edge"):
    evaluator.eval("pk", "val ph = notebook.kernel.Vars.reactive(\"pkv\", 10)")
    // multi-step read-modify-write: local seeded from peek, one final set
    val src =
      """var acc0 = ph.peek
        |acc0 += 5
        |acc0 *= 2
        |ph.set(acc0)
        |val result = ph.updateAndGet(_ + 1)
        |result
        |""".stripMargin
    evaluator.eval("pkw", src) match
      case ev: Evaluated =>
        assertEquals(ev.display, Some(DisplayValue.Atom("Int", "31")))
        assertEquals(ev.varWrites, Vector("pkv"))
        // depends only on the declarer (handle binding) — never on the
        // managed var cell, so no self-loop
        assertEquals(ev.dependsOn, Vector("pk"))
      case other => fail(s"unexpected: $other")

  test("notebook-order scoping: bindings resolve only from visible cells"):
    evaluator.eval("below", "val onlyBelow = 99")
    // unrestricted (empty visible): resolves as before
    evaluator.eval("above", "onlyBelow + 1") match
      case ev: Evaluated => assertEquals(ev.dependsOn, Vector("below"))
      case other         => fail(s"unexpected: $other")
    // restricted: 'below' is not visible -> the name does not resolve
    evaluator.eval("above", "onlyBelow + 1", visible = Vector("a", "b")) match
      case ef: EvalFailed => assert(ef.message.contains("compilation failed"), ef.message)
      case other          => fail(s"expected failure, got: $other")

  test("shadowed names fall back to an older visible owner"):
    evaluator.eval("shadow1", "val shared = \"first\"")
    evaluator.eval("shadow2", "val shared = \"second\"")
    // shadow2 evaluated later and owns the head slot; restricting visibility
    // to shadow1 resolves the older definer instead
    evaluator.eval("reader", "shared", visible = Vector("shadow1")) match
      case ev: Evaluated =>
        assertEquals(ev.dependsOn, Vector("shadow1"))
        assertEquals(ev.display, Some(DisplayValue.Atom("String", "first")))
      case other => fail(s"unexpected: $other")
    evaluator.eval("reader", "shared", visible = Vector("shadow1", "shadow2")) match
      case ev: Evaluated =>
        assertEquals(ev.dependsOn, Vector("shadow2"))
        assertEquals(ev.display, Some(DisplayValue.Atom("String", "second")))
      case other => fail(s"unexpected: $other")
