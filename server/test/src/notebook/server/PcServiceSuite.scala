package notebook.server

import notebook.core.*

class PcServiceSuite extends munit.FunSuite:

  override def munitTimeout = scala.concurrent.duration.Duration(120, "s")

  lazy val pc = PcService(DepResolver.scalaRuntime("3.8.4"))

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
    val p = PcService(DepResolver.scalaRuntime("3.8.4"))
    p.contextProvider = {
      case "dep1" => Vector("case class Point(label: String, x: Int)\nval points = Vector(Point(\"a\", 1))")
      case _      => Vector.empty
    }
    p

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
