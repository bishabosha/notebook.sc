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
