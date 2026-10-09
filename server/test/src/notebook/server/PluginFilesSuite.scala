package notebook.server

import java.nio.file.{Files, Path}

class PluginFilesSuite extends munit.FunSuite:

  private val root: Path =
    val r = Files.createTempDirectory("plugins")
    Files.createDirectories(r.resolve("potions/sub"))
    Files.writeString(r.resolve("potions/main.js"), "export function mount() {}")
    Files.writeString(r.resolve("potions/sub/chunk.js"), "export const x = 1")
    Files.writeString(r.resolve("potions/.secret"), "nope")
    Files.writeString(r.resolve("outside.txt"), "nope")
    r

  test("serves files under <root>/<id>/ with a JavaScript MIME type"):
    val Right((ct, bytes)) = PluginFiles.read(Some(root), List("potions", "main.js")): @unchecked
    assertEquals(ct, "text/javascript; charset=utf-8")
    assertEquals(String(bytes), "export function mount() {}")
    assertEquals(
      PluginFiles.resolve(root, List("potions", "sub", "chunk.js")),
      Right(root.resolve("potions/sub/chunk.js").normalize)
    )

  test("rejects path escapes, hidden files and malformed ids"):
    val refused = List(
      List("potions", "..", "outside.txt"),
      List("..", "outside.txt"),
      List("potions", "sub", "..", "..", "outside.txt"),
      List("potions", ".secret"),
      List("potions", "a/../../outside.txt"),
      List("potions", "..\\outside.txt"),
      List("Potions", "main.js"),
      List("potions"),
      List("potions", ""),
      List(),
      List("pot.ions", "main.js")
    )
    for segs <- refused do assert(PluginFiles.resolve(root, segs).isLeft, segs.toString)

  test("missing files and an unconfigured root are 404s, not errors"):
    assert(PluginFiles.read(Some(root), List("potions", "nope.js")).isLeft)
    assert(PluginFiles.read(Some(root), List("absent", "main.js")).isLeft)
    assert(PluginFiles.read(None, List("potions", "main.js")).isLeft)

  test("files are read fresh on every request (rebuild while running)"):
    val f = root.resolve("potions/main.js")
    Files.writeString(f, "v2")
    val Right((_, bytes)) = PluginFiles.read(Some(root), List("potions", "main.js")): @unchecked
    assertEquals(String(bytes), "v2")

  test("installed lists ids that have a main.js"):
    Files.createDirectories(root.resolve("empty"))
    assertEquals(PluginFiles.installed(root), Vector("potions"))
