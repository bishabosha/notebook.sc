package notebook.server

import notebook.core.*

class PcServiceSuite extends munit.FunSuite:

  override def munitTimeout = scala.concurrent.duration.Duration(120, "s")

  lazy val pc = PcService(DepResolver.scalaRuntime("3.9.0"))

  test("diagnostics report type errors at cell-local offsets"):
    val source = "val x: Int = \"nope\""
    val result = pc.diagnostics(DiagnosticsRequest("d1", source))
    assert(result.items.nonEmpty, result)
    val diag = result.items.head
    assertEquals(diag.severity, "error")
    // the squiggle must cover the string literal, in cell coordinates
    assert(diag.from >= source.indexOf("\"nope\""), diag)
    assert(diag.to <= source.length, diag)

  test("clean sources produce no error diagnostics"):
    val result = pc.diagnostics(DiagnosticsRequest("d2", "val ok = List(1, 2, 3).sum"))
    assert(!result.items.exists(_.severity == "error"), result)

  test("completions carry insert text"):
    val source = "val s = \"hello\".toUpp"
    val result = pc.complete(CompletionRequest("d3", source, source.length))
    assert(result.items.nonEmpty)
    val item = result.items.head
    assert(item.label.startsWith("toUpperCase"), item)
    assert(item.insert.startsWith("toUpperCase"), item)

  test("hover returns a signature"):
    val source = "val v = Vector(1, 2, 3)"
    val result = pc.hover(HoverRequest("d4", source, source.indexOf("Vector") + 2))
    assert(result.content.exists(_.contains("Vector")), result)

class PcSourceContextSuite extends munit.FunSuite:

  override def munitTimeout = scala.concurrent.duration.Duration(120, "s")

  lazy val pc =
    val p = PcService(DepResolver.scalaRuntime("3.9.0"))
    p.contextProvider = (id, _) =>
      id match
        case "dep1" => Vector("case class Point(label: String, x: Int)\nval points = Vector(Point(\"a\", 1))")
        // an inherited-import contribution: ProbeContext emits bare import
        // clauses for above-cells that are not inlined in full
        case "imp1" => Vector("import scala.collection.mutable")
        case _      => Vector.empty
    p

  test("inherited imports resolve names with no local import"):
    val result = pc.diagnostics(DiagnosticsRequest("imp1", "val m = mutable.Map(\"k\" -> 1)"))
    assertEquals(result.items.filter(_.severity == "error"), Vector.empty)

  test("completions work on names provided by an inherited import"):
    val source = "val m = mutable.ArrayBuf"
    val result = pc.complete(CompletionRequest("imp1", source, source.length))
    assert(result.items.exists(_.insert.startsWith("ArrayBuffer")), result.items.take(5))

  test("cross-cell names resolve from sources alone (no evaluation)"):
    val result = pc.diagnostics(DiagnosticsRequest("dep1", "val total = points.map(_.x).sum"))
    assertEquals(result.items.filter(_.severity == "error"), Vector.empty)

  test("completions see upstream source bindings"):
    val source = "points.ma"
    val result = pc.complete(CompletionRequest("dep1", source, source.length))
    assert(result.items.exists(_.insert.startsWith("map")), result.items.take(5))

  test("errors in upstream context are not reported on this cell"):
    // upstream defines `points`; this cell's own error must be the only one,
    // at cell-local offsets
    val source = "val bad: Int = \"str\"\nval ok = points.length"
    val result = pc.diagnostics(DiagnosticsRequest("dep1", source))
    assertEquals(result.items.map(_.severity), Vector("error"))
    assertEquals(source.substring(result.items.head.from, result.items.head.to), "\"str\"")

class PcResultRewriteSuite extends munit.FunSuite:

  override def munitTimeout = scala.concurrent.duration.Duration(120, "s")

  lazy val pc = PcService(DepResolver.scalaRuntime("3.9.0"))

  test("no pure-expression warning for a trailing expression"):
    val result = pc.diagnostics(DiagnosticsRequest("r1", "val x = 2\nx * 2"))
    assertEquals(result.items, Vector.empty)
    // whole-source expression too
    assertEquals(pc.diagnostics(DiagnosticsRequest("r2", "1 + 1")).items, Vector.empty)

  test("a mid-cell pure statement still warns"):
    val src = "1 + 1\nval x = 2"
    val result = pc.diagnostics(DiagnosticsRequest("r3", src))
    assert(result.items.exists(d => d.severity == "warning" && d.message.contains("pure expression")), result)

  test("errors inside a rewritten trailing expression keep exact spans"):
    val src = "val y = 2\ny.noSuchMethod"
    val result = pc.diagnostics(DiagnosticsRequest("r4", src))
    val errs = result.items.filter(_.severity == "error")
    assertEquals(errs.length, 1)
    assertEquals(src.substring(errs.head.from, errs.head.to), "y.noSuchMethod")

  test("completions work at a cursor inside the trailing expression"):
    val src = "val s = \"hi\"\ns.toUpp"
    val result = pc.complete(CompletionRequest("r5", src, src.length))
    assert(result.items.exists(_.insert.startsWith("toUpperCase")), result.items.take(5))
    assert(!result.items.exists(_.label.startsWith("__result")))

class PcUpstreamResultSuite extends munit.FunSuite:

  override def munitTimeout = scala.concurrent.duration.Duration(120, "s")

  lazy val pc =
    val p = PcService(DepResolver.scalaRuntime("3.9.0"))
    p.contextProvider = (id, _) =>
      id match
        // both upstreams end in a trailing (pure) expression, like real cells
        // whose results were captured by the kernel
        case "down" => Vector("val base = 10\nbase * 2", "val extra = \"hi\"\nextra.length")
        case _      => Vector.empty
    p

  test("upstream trailing expressions neither warn nor clash"):
    // target also has a trailing expression -> only IT gets the __result rewrite
    val result = pc.diagnostics(DiagnosticsRequest("down", "val use = base + extra.length\nuse * 3"))
    assertEquals(result.items, Vector.empty)

  test("completions on upstream bindings still work through the inlining"):
    val src = "base.toBin"
    val result = pc.complete(CompletionRequest("down", src, src.length))
    assert(result.items.exists(_.insert.startsWith("toBinaryString")), result.items.take(5))

  test("genuine errors in the target keep exact spans despite upstream inlining"):
    val src = "val z: String = base"
    val result = pc.diagnostics(DiagnosticsRequest("down", src))
    val errs = result.items.filter(_.severity == "error")
    assertEquals(errs.length, 1)
    assertEquals(src.substring(errs.head.from, errs.head.to), "base")
