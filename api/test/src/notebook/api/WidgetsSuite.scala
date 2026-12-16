package notebook.api

class WidgetsSuite extends munit.FunSuite:

  override def afterEach(context: AfterEach): Unit = NotebookHost.uninstall()

  test("without a host a var is a holder of its initial value") {
    assert(!NotebookHost.isHosted)
    val counter = reactive(3)
    val size = slider(1, 10, 99)
    val pick = select(Seq("a", "b"), default = "nope")
    val note = text("hello")
    val go = button()
    assertEquals((counter.name, size.name, pick.name), ("counter", "size", "pick"))
    assertEquals((counter.get, size.get, pick.get, note.get, go.get), (3, 10, "a", "hello", 0))
    assertEquals(counter.peek, 3)
    assertEquals(counter.updated, None)
    counter.set(5); counter.update(_ + 1)
    assertEquals(counter.get, 6)
    assertEquals(counter.updated, None)
    assertEquals(select(Seq.empty).get, "")
  }

  test("without a host a form is its fields' defaults, read through its field names") {
    val paste = form((file = field.text("day01"), body = field.textArea(), weight = field.slider(0, 10, 5)))
    assertEquals(paste.name, "paste")
    assertEquals((paste.file, paste.body, paste.weight), ("day01", "", 5))
    assertEquals(paste.get, (file = "day01", body = "", weight = 5))
    assertEquals(paste.updated, None)
    paste.set((file = "day02", body = "x", weight = 1))
    assertEquals(paste.file, "day02")
  }

  test("a host is handed each var and then owns its state") {
    val declared = Vector.newBuilder[(String, Option[Control], Any, String)]
    val state = scala.collection.mutable.Map.empty[String, Any]
    var updating = Set.empty[String]
    val reads = Vector.newBuilder[String]
    NotebookHost.install(new Host:
      def declare(name: String, control: Option[Control], init: () => Any, write: Any => String, read: String => Option[Any]): Unit =
        val v = init()
        state(name) = v
        declared += ((name, control, read(write(v)).get, write(v)))
      def get(name: String): Any = { reads += s"get $name"; state(name) }
      def peek(name: String): Any = state(name)
      def updated(name: String): Option[Any] = { reads += s"updated $name"; if updating(name) then Some(state(name)) else None }
      def set(name: String, value: Any): Unit = state(name) = value
    )
    val size = slider(1, 10, 4, step = 0)
    val paste = form((file = field.text("day01"), body = field.textArea()))
    assertEquals(
      declared.result(),
      Vector(
        ("size", Some(Control.Slider(1, 10, 1)), 4, "4"),
        (
          "paste",
          Some(Control.Form(Vector("file" -> Control.Text, "body" -> Control.TextArea))),
          (file = "day01", body = ""),
          "(file = \"day01\", body = \"\")"
        )
      )
    )
    assertEquals(size.get, 4)
    state("paste") = (file = "day02", body = "a\nb")
    assertEquals(paste.body, "a\nb")
    assertEquals(paste.updated, None)
    updating = Set("paste")
    assertEquals(paste.updated, Some((file = "day02", body = "a\nb")))
    paste.set((file = paste.file, body = ""))
    assertEquals(state("paste"), (file = "day02", body = ""))
    assertEquals(size.peek, 4)
    assertEquals(reads.result(), Vector("get size", "get paste", "updated paste", "updated paste", "get paste"))
  }

  test("a stamp follows a file and a directory") {
    val dir = java.nio.file.Files.createTempDirectory("api-stamp")
    assertEquals(Var.stamp(dir.resolve("missing").toString), 0L)
    val before = Var.stamp(dir.toString)
    java.nio.file.Files.writeString(dir.resolve("a.txt"), "x")
    assertNotEquals(Var.stamp(dir.toString), before)
    assert(Var.stamp(dir.resolve("a.txt").toString) > 0L)
  }
