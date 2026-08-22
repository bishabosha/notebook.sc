package notebook.kernel

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.collection.mutable

import dotty.tools.dotc.core.Contexts.Context
import dotty.tools.dotc.reporting.{Diagnostic, Reporter}

/** Guards the core assumption of the stable-name design: the resident
  * compiler's retained base tolerates re-defining the same top-level object
  * across runs, and named types written against the OLD definition re-resolve
  * against the NEW one (dotc named types resolve by name through denotations,
  * re-validated per run — not by pinned symbol identity).
  */
class ResidentRedefinitionSuite extends munit.FunSuite:

  override def munitTimeout = scala.concurrent.duration.Duration(120, "s")

  private final class ErrorReporter extends Reporter:
    val errors = mutable.Buffer.empty[String]
    override def doReport(dia: Diagnostic)(using Context): Unit =
      if dia.level >= dotty.tools.dotc.interfaces.Diagnostic.ERROR then
        errors += dia.msg.message

  test("stable object names survive in-base redefinition and cross-version type identity"):
    val work = Files.createTempDirectory("redef-spike")
    val resident = ResidentScalac()
    val kernelCp = System.getProperty("java.class.path")
    var compileSeq = 0

    // each compile gets its own source path and outDir, like real evals
    def compile(objectSrc: String, extraCp: Seq[Path]): (Vector[String], Path) =
      compileSeq += 1
      val dir = Files.createDirectories(work.resolve(s"c$compileSeq"))
      val srcFile = dir.resolve(s"src$compileSeq.scala")
      Files.write(srcFile, objectSrc.getBytes(StandardCharsets.UTF_8))
      val outDir = Files.createDirectories(dir.resolve("classes"))
      val cp = (kernelCp +: extraCp.map(_.toString)).mkString(File.pathSeparator)
      val reporter = ErrorReporter()
      resident.compile(
        Array("-d", outDir.toString, "-classpath", cp, "-color:never", srcFile.toString),
        reporter
      )
      (reporter.errors.toVector, outDir)

    val (e1, outA1) = compile(
      "object Cell_A { val x = 1; class Foo; val f = new Foo }",
      Nil
    )
    assertEquals(e1, Vector.empty)

    val (e2, outB) = compile(
      "object Cell_B { val y = Cell_A.x + 1; val g: Cell_A.Foo = Cell_A.f }",
      Nil
    )
    assertEquals(e2, Vector.empty)

    // redefinition: same object name, changed API, new source path
    val (e3, outA2) = compile(
      "object Cell_A { val x = 2; class Foo; val f = new Foo; def extra = 3 }",
      Nil
    )
    assertEquals(e3, Vector.empty)

    // the poison case: Cell_B.g was typed as v1's Cell_A.Foo; Cell_C assigns
    // it to a binding typed against v2's Cell_A.Foo
    val (e4, outC) = compile(
      "object Cell_C { val z = Cell_A.x + Cell_B.y + Cell_A.extra; val h: Cell_A.Foo = Cell_B.g }",
      Nil
    )
    assertEquals(e4, Vector.empty)

    // post-discard: the fresh base resolves everything from classfiles, with
    // only the LATEST outDir per cell on the classpath
    resident.discard()
    val (e5, _) = compile(
      "object Cell_D { val w = Cell_A.x + Cell_C.z; val i: Cell_A.Foo = Cell_C.h }",
      Seq(outA2, outB, outC)
    )
    assertEquals(e5, Vector.empty)

    // and redefinition of a name that is ALSO on the fresh base's classpath
    val (e6, _) = compile(
      "object Cell_A { val x = 99; class Foo; val f = new Foo }",
      Seq(outA2, outB, outC)
    )
    assertEquals(e6, Vector.empty)
