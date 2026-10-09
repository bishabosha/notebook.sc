package notebook.core

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}

class PluginsSuite extends munit.FunSuite:

  test("kinds split into a URL-safe plugin id and a renderer name"):
    assertEquals(Plugins.parseKind("potions/mixer"), Some(("potions", "mixer")))
    assertEquals(Plugins.parseKind("my-plugin_2/Swatch.v2"), Some(("my-plugin_2", "Swatch.v2")))
    assertEquals(Plugins.moduleUrl("potions"), "/plugins/potions/main.js")

  test("malformed kinds are rejected (no path escapes through the id)"):
    for bad <- Seq("", "mixer", "/mixer", "potions/", "../x/y", "Potions/mixer", "a.b/c", "p/q/r", "p/ x", "p/.hidden")
    do assertEquals(Plugins.parseKind(bad), None, bad)

  test("isJson accepts any well-formed document and nothing else"):
    for ok <- Seq("{}", """{"r":1,"g":[1,2],"n":null}""", "3", "-0.5e+3", "\"s\\u00e9\\n\"", "[]", " true ", """{"a":{"b":[{}]}}""")
    do assert(Plugins.isJson(ok), ok)
    for bad <- Seq("", "{", "{r:1}", "{} {}", "nope", "[1,]", "01", "1.", "\"a", "{\"a\" 1}", "[" * 600 + "]" * 600)
    do assert(!Plugins.isJson(bad), bad)

  private val custom =
    WidgetSpec.Custom("potions/mixer", """{"max":255}""", "Rgb", """{"r":0,"g":0,"b":0}""")

  test("custom widget sourceFor/parseValue round-trips arbitrary JSON"):
    for v <- Seq("""{"r":1,"g":2,"b":3}""", """{"s":"quote \" back \\ nl \n tab \t é"}""", "[]")
    do
      val src = WidgetSpec.sourceFor("mix", custom, v)
      assert(src.startsWith("val mix: Rgb = notebook.kernel.Widgets.fromJson[Rgb](\""), src)
      assert(!src.contains('\n'), src)
      assertEquals(WidgetSpec.parseValue("mix", custom, src), Some(v), src)

  test("custom widget validation: well-formed JSON only, default is the initial value"):
    assert(WidgetSpec.validate(custom, """{"r":9}"""))
    assert(!WidgetSpec.validate(custom, "{r:9}"))
    assert(!WidgetSpec.validate(custom, "x" * (WidgetSpec.MaxCustomValue + 1)))
    assertEquals(WidgetSpec.defaultValue(custom), """{"r":0,"g":0,"b":0}""")
    assertEquals(WidgetSpec.parseValue("mix", custom, "val mix: Rgb = Rgb(1,2,3)"), None)

  test("custom widgets survive the workspace file format and the wire codec"):
    val w = Widget("mix", custom)
    val ws = Workspace(
      "p",
      Vector(
        Cell(
          "c1--mix",
          CellKind.Code,
          WidgetSpec.sourceFor("mix", custom, WidgetSpec.defaultValue(custom)),
          managedBy = Some("c1"),
          widget = Some(w)
        )
      ),
      Vector.empty,
      Layouts(Vector("c1--mix"), Vector.empty)
    )
    assertEquals(WorkspaceFormat.parse(WorkspaceFormat.render(ws)), Right(ws))
    import Protocol.workspaceViewCodec
    val view = WorkspaceView(ws, Vector.empty)
    assertEquals(readFromString[WorkspaceView](writeToString(view)), view)
