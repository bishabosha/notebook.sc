package notebook.api

class WidgetsSuite extends munit.FunSuite:

  override def afterEach(context: AfterEach): Unit = NotebookHost.uninstall()

  test("without a host, widgets are their defaults") {
    assert(!NotebookHost.isHosted)
    assertEquals(select(Seq("a", "b")), "a")
    assertEquals(select(Seq("a", "b"), default = "b"), "b")
    assertEquals(select(Seq("a", "b"), default = "nope"), "a")
    assertEquals(select(Seq.empty), "")
    assertEquals(text(), "")
    assertEquals(text("hello"), "hello")
    assertEquals(slider(1, 10, 4), 4)
    assertEquals(slider(1, 10, 99), 10)
    assertEquals(slider(1, 10, -5), 1)
  }

  test("a host is told each declaration, with the normalized default") {
    val seen = Vector.newBuilder[WidgetDecl]
    NotebookHost.install(seen += _)
    val s = select(Seq("a", "b"), default = "zzz")
    val n = slider(0, 5, 9, step = 0)
    val t = text("x")
    assertEquals((s, n, t), ("a", 5, "x"))
    assertEquals(
      seen.result(),
      Vector(
        WidgetDecl.Select(Vector("a", "b"), "a"),
        WidgetDecl.Slider(0, 5, 1, 5),
        WidgetDecl.Text("x")
      )
    )
  }
