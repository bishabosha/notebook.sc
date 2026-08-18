package notebook.server

class DirectiveDiagnosticsSuite extends munit.FunSuite:

  test("unsupported directive keys get a warning on the key"):
    val src = "//> using jvm 17\nval x = 1"
    val diags = DirectiveDiagnostics.check(src, None, None)
    assertEquals(diags.length, 1)
    assertEquals(src.substring(diags.head.from, diags.head.to), "jvm")
    assertEquals(diags.head.severity, "warning")
    assert(diags.head.message.contains("unsupported"), diags.head.message)

  test("directive without a value gets a warning"):
    val diags = DirectiveDiagnostics.check("//> using scala", None, None)
    assertEquals(diags.map(_.severity), Vector("warning"))
    assert(diags.head.message.contains("needs a value"))

  test("scala resolution failure lands on the version token"):
    val src = "//> using scala 3.10.0-RC1-bin-x-NIGHTLY\nval x = 1"
    val diags =
      DirectiveDiagnostics.check(src, Some(("3.10.0-RC1-bin-x-NIGHTLY", "Error downloading ...")), None)
    assertEquals(diags.length, 1)
    assertEquals(diags.head.severity, "error")
    assertEquals(src.substring(diags.head.from, diags.head.to), "3.10.0-RC1-bin-x-NIGHTLY")

  test("scala error for a different version does not mark this directive"):
    val diags = DirectiveDiagnostics.check(
      "//> using scala 3.8.4",
      Some(("nightly", "boom")),
      None
    )
    assertEquals(diags, Vector.empty)

  test("dep resolution failure is attributed to the named coordinate"):
    val src = "//> using dep org.good::fine:1.0 com.example::nope:9.9\nval x = 1"
    val diags =
      DirectiveDiagnostics.check(src, None, Some("Error downloading com.example:nope_3:9.9"))
    val errs = diags.filter(_.severity == "error")
    assert(errs.exists(d => src.substring(d.from, d.to) == "com.example::nope:9.9"), errs)

  test("unattributable dep failure marks the first dep coordinate"):
    val src = "val a = 1\n//> using dep org.x::y:1.0"
    val diags = DirectiveDiagnostics.check(src, None, Some("something unrelated went wrong"))
    assertEquals(diags.count(_.severity == "error"), 1)
    assertEquals(src.substring(diags.head.from, diags.head.to), "org.x::y:1.0")

class BspDiscoverySuite extends munit.FunSuite:

  test("parses connection files, skipping malformed ones"):
    val dir = java.nio.file.Files.createTempDirectory("bsp-test")
    val bsp = java.nio.file.Files.createDirectories(dir.resolve(".bsp"))
    java.nio.file.Files.writeString(
      bsp.resolve("mill-bsp.json"),
      """{"name":"mill-bsp","argv":["./mill","--bsp"],"millVersion":"1.1.8","bspVersion":"2.1.1","languages":["scala","java"]}"""
    )
    java.nio.file.Files.writeString(bsp.resolve("broken.json"), "{nope")
    val conns = BspDiscovery.connections(dir)
    assertEquals(conns.map(_.name), Seq("mill-bsp"))
    assertEquals(conns.head.argv, List("./mill", "--bsp"))
    assertEquals(BspDiscovery.connections(dir.resolve("missing")), Seq.empty)
