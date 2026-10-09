package notebook.core

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}

import notebook.core.Protocol.wsEventCodec

class WsEventSuite extends munit.FunSuite:

  private def roundtrip(e: WsEvent): Unit =
    assertEquals(readFromString[WsEvent](writeToString(e)), e)

  test("every event kind roundtrips through JSON") {
    roundtrip(WsEvent.CellStarted("c1"))
    roundtrip(WsEvent.CellStdout("c1", "line 1\nline 2\n"))
    roundtrip(WsEvent.KernelRestarted)
    roundtrip(WsEvent.CellSourceChanged("c2--count", "val count: Int = 7"))
  }

  test("CellUpdated roundtrips with a full state (display, type tree)") {
    val tree = TypeTree.fromNode(
      TypeNode.Applied(TypeNode.Ref("Vector"), Vector(TypeNode.Ref("Int")))
    )
    val state = CellState(
      id = "c2",
      status = CellStatus.Ok,
      hash = "abc",
      display = Some(DisplayValue.Sequence("Vector[Int]", Vector(DisplayValue.Atom("Int", "1")), false, 1)),
      bindings = Vector(BindingInfo("xs", TypeInfo("Vector[Int]", "Vector[Int]", tree), DisplayValue.Atom("Int", "1"))),
      stdout = "hi\n",
      error = None,
      durationMs = 12L,
      defines = Vector("Foo"),
      resultType = Some(TypeInfo("Int", "Int"))
    )
    roundtrip(WsEvent.CellUpdated(state))
  }

  test("chart specs roundtrip verbatim") {
    val spec = """{"$schema":"https://vega.github.io/schema/vega-lite/v5.json","mark":"line"}"""
    val state = CellState(
      id = "c5",
      status = CellStatus.Ok,
      hash = "ghi",
      display = Some(DisplayValue.Chart(spec)),
      bindings = Vector.empty,
      stdout = "",
      error = None,
      durationMs = 1L
    )
    roundtrip(WsEvent.CellUpdated(state))
  }

  test("foreign html displays roundtrip verbatim") {
    val page = """<!doctype html><html><body><script>let x = "a\"b";</script></body></html>"""
    val state = CellState(
      id = "c3",
      status = CellStatus.Ok,
      hash = "def",
      display = Some(DisplayValue.Html(page)),
      bindings = Vector.empty,
      stdout = "",
      error = None,
      durationMs = 1L
    )
    roundtrip(WsEvent.CellUpdated(state))
  }

  test("plugin extensions roundtrip with a nested fallback") {
    val ext = DisplayValue.Extension(
      "potions/swatch",
      """{"r":200,"g":40,"b":"é\n"}""",
      DisplayValue.struct("Rgb", Seq("r" -> DisplayValue.Atom("Int", "200")))
    )
    val state = CellState(
      id = "c7",
      status = CellStatus.Ok,
      hash = "jkl",
      display = Some(ext),
      bindings = Vector(BindingInfo("sw", TypeInfo("Extension", "Extension"), ext)),
      stdout = "",
      error = None,
      durationMs = 1L
    )
    roundtrip(WsEvent.CellUpdated(state))
  }
