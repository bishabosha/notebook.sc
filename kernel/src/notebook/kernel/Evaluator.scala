package notebook.kernel

import java.io.{ByteArrayOutputStream, PrintStream}
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.collection.mutable
import scala.util.control.NonFatal

import dotty.tools.dotc.Driver
import dotty.tools.dotc.core.Contexts.Context
import dotty.tools.dotc.reporting.{Diagnostic, Reporter}
import dotty.tools.dotc.interfaces

import notebook.core.*
import notebook.core.KernelProtocol.*

/** Compiles and runs cells. Each evaluation wraps the cell source in a fresh
  * generation object (`Cell_<id>_<gen>`), importing referenced bindings from
  * the generations that currently own them, REPL-style: values are computed
  * once per generation, and re-evaluating a cell simply appends a new
  * generation whose bindings shadow the old ones.
  */
final class Evaluator(depsClasspath: Seq[Path]):

  private final case class CellUnit(
      id: CellId,
      objectName: String,
      outDir: Path,
      exports: Vector[String]
  )

  private val workDir = Files.createTempDirectory("notebook-kernel")
  private val depsLoader = URLClassLoader(depsClasspath.map(_.toUri.toURL).toArray, getClass.getClassLoader)

  private var chainLoader: ClassLoader = depsLoader
  private var generation = 0
  private var units = Map.empty[CellId, CellUnit]
  private var outDirs = Vector.empty[Path]
  // binding name -> cell that most recently defined it
  private var globalBindings = Map.empty[String, CellId]

  def reset(): Unit =
    chainLoader = depsLoader
    units = Map.empty
    outDirs = Vector.empty
    globalBindings = Map.empty

  def invalidate(id: CellId): Unit =
    units -= id
    globalBindings = globalBindings.filterNot((_, owner) => owner == id)

  def eval(id: CellId, source: String): KernelResponse =
    try evalImpl(id, source)
    catch case NonFatal(e) => KernelResponse.Crashed(s"kernel internal error: $e")

  /** Read a slice of an evaluated binding's live value; no re-execution — the
    * wrapper object is already initialized, this just re-reads its field.
    */
  def fetchSlice(id: CellId, binding: String, offset: Int, count: Int): KernelResponse =
    try
      units.get(id) match
        case None => KernelResponse.SliceError(s"cell $id has not been evaluated in this session")
        case Some(unit) =>
          val cls = Class.forName(unit.objectName + "$", true, chainLoader)
          val module = cls.getField("MODULE$").get(null)
          cls.getDeclaredMethods.find(m => m.getName == binding && m.getParameterCount == 0) match
            case None => KernelResponse.SliceError(s"no binding '$binding' in cell $id")
            case Some(accessor) =>
              val bounded = count.max(0).min(10_000)
              accessor.invoke(module) match
                case it: Iterable[?] => sliceOf(it.iterator, it.size, offset, bounded)
                case arr: Array[?]   => sliceOf(arr.iterator, arr.length, offset, bounded)
                case other =>
                  KernelResponse.SliceError(s"'$binding' (${Render.typeName(other)}) is not sliceable")
    catch case NonFatal(e) => KernelResponse.SliceError(s"slice failed: $e")

  private def sliceOf(it: Iterator[Any], total: Int, offset: Int, count: Int): KernelResponse =
    val elems = it.slice(offset.max(0), offset.max(0) + count).toVector
    val tableShaped = elems.headOption match
      case Some(head: Product) if head.productArity > 0 && !head.isInstanceOf[Iterable[?]] =>
        val cls = head.getClass
        elems.forall(_.getClass == cls)
      case _ => false
    if tableShaped then
      val rows = elems.collect { case p: Product =>
        p.productIterator.map(v => Render.truncate(String.valueOf(v))).toVector
      }
      KernelResponse.Sliced(rows, Vector.empty, total)
    else KernelResponse.Sliced(Vector.empty, elems.map(Render.item), total)

  private def evalImpl(id: CellId, source: String): KernelResponse =
    val started = System.nanoTime()
    val scan = DepScan.scan(source).getOrElse(DepScan.emptyScan)

    val used = scan.referencedNames
      .filter(globalBindings.contains)
      .filter(n => globalBindings(n) != id)
      .toVector
      .sorted
    val importsByCell: Vector[(CellId, Vector[String])] =
      used.groupBy(globalBindings(_)).toVector.sortBy(_._1)
    val importLines = importsByCell.map { (owner, names) =>
      s"import ${units(owner).objectName}.{${names.mkString(", ")}}"
    }

    val rewritten = scan.lastExprSpan match
      case Some((start, end)) =>
        source.substring(0, start) + "val __result = (\n" + source.substring(start, end) + "\n)" + source.substring(end)
      case None => source

    val objectName = s"Cell_${sanitize(id)}_$generation"
    val headerLines = 1 + importLines.length
    // Display captures are compiled with the cell, so ValueDisplay derivation
    // sees the bindings' static types (e.g. named-tuple labels). Appended
    // after the source: they never disturb user-facing diagnostic positions.
    val capturedNames = scan.valNames ++ (if scan.lastExprSpan.isDefined then Vector("__result") else Vector.empty)
    val captureLines = capturedNames.distinct.map { n =>
      s"val `__display_$n` = notebook.kernel.Inspect.of(`$n`)"
    }
    val wrapper =
      s"object $objectName {\n${importLines.mkString("\n")}${if importLines.isEmpty then "" else "\n"}$rewritten\n${captureLines.mkString("\n")}\n}\n"

    val genDir = Files.createDirectories(workDir.resolve(s"gen$generation"))
    val srcFile = genDir.resolve(s"$objectName.scala")
    Files.write(srcFile, wrapper.getBytes(StandardCharsets.UTF_8))
    val outDir = Files.createDirectories(genDir.resolve("classes"))

    val classpathEntries =
      System.getProperty("java.class.path").split(java.io.File.pathSeparator).toSeq
        ++ (depsClasspath ++ outDirs).map(_.toString)
    val classpath = classpathEntries.mkString(java.io.File.pathSeparator)

    val reporter = new CollectingReporter
    // -experimental: cells may use experimental features, and the kernel's own
    // classes (Inspect, dataframe-nt) referenced by the wrapper carry the flag
    Driver().process(
      Array("-d", outDir.toString, "-classpath", classpath, "-experimental", "-color:never", srcFile.toString),
      reporter
    )
    if reporter.hasErrors then
      val diags = reporter.collected.toVector.map { d =>
        Diagnostic0(d, headerLines)
      }
      return KernelResponse.EvalFailed(id, "compilation failed", diags, "")

    val loader = URLClassLoader(Array(outDir.toUri.toURL), chainLoader)
    val (initResult, stdout) = captureOutput {
      try
        val cls = Class.forName(objectName + "$", true, loader)
        val module = cls.getField("MODULE$").get(null)
        Right((cls, module))
      catch
        case e: ExceptionInInitializerError => Left(Option(e.getCause).getOrElse(e))
        case NonFatal(e)                    => Left(e)
    }

    initResult match
      case Left(e) =>
        val stack = e.getStackTrace.iterator
          .takeWhile(f => !f.getClassName.startsWith("notebook.kernel."))
          .take(10)
          .map(_.toString)
          .toVector
        KernelResponse.EvalFailed(
          id,
          e.toString,
          stack.map(s => KernelProtocol.Diagnostic(s, 0, 0, "stack")),
          stdout
        )

      case Right((cls, module)) =>
        // commit this generation
        chainLoader = loader
        generation += 1
        outDirs :+= outDir

        // declared types and the full export list from the compiler's TASTy output
        val members =
          TastyBindings.readMembers(outDir.resolve(objectName + ".tasty"), classpathEntries, objectName)
        val tastyTypes = members.valTypes

        val fieldNames = cls.getDeclaredFields.map(_.getName).toSet
        val allAccessors = cls.getDeclaredMethods.toVector
          .filter(m =>
            m.getParameterCount == 0
              && Modifier.isPublic(m.getModifiers)
              && fieldNames.contains(m.getName)
          )
        // compile-time-derived displays captured by the wrapper (`__display_x`)
        val capturedDisplays: Map[String, DisplayValue] = allAccessors
          .filter(_.getName.startsWith("__display_"))
          .map(m => m.getName.stripPrefix("__display_") -> m.invoke(module).asInstanceOf[DisplayValue])
          .toMap
        val accessors = allAccessors
          .filter(m => !m.getName.startsWith("__display_") && !m.getName.contains("$"))
          .sortBy(_.getName)

        def bindingOf(m: java.lang.reflect.Method): BindingInfo =
          val tpe = tastyTypes.getOrElse(
            m.getName,
            shortTypeName(m.getGenericReturnType.getTypeName) // fallback: erased signature
          )
          val display = capturedDisplays.getOrElse(m.getName, Render(m.invoke(module)))
          BindingInfo(m.getName, tpe, display)

        val (resultAccessor, namedAccessors) = accessors.partition(_.getName == "__result")
        // definition order: TASTy traversal is source order; fall back to the
        // parser's val order when TASTy inspection failed
        val rank =
          val names =
            if members.exports.nonEmpty then members.exports.map(_.name) else scan.valNames
          names.zipWithIndex.toMap
        val bindings = namedAccessors
          .map(bindingOf)
          .sortBy(b => rank.getOrElse(b.name, Int.MaxValue))
        val display = resultAccessor.headOption.map(m =>
          capturedDisplays.getOrElse("__result", Render(m.invoke(module)))
        )

        // everything importable by other cells: vals, defs, classes, objects,
        // enums, type aliases, givens; fall back to the vals if TASTy failed
        val exports =
          if members.exports.nonEmpty then members.exports.map(_.name)
          else bindings.map(_.name)

        units = units.updated(id, CellUnit(id, objectName, outDir, exports))
        globalBindings = globalBindings.filterNot((_, owner) => owner == id)
          ++ exports.map(_ -> id)

        val dependsOn = importsByCell.map(_._1)
        val durationMs = (System.nanoTime() - started) / 1_000_000
        KernelResponse.Evaluated(
          id, bindings, display, used, dependsOn, stdout, durationMs, objectName, outDir.toString,
          exports
        )

  private def captureOutput[A](body: => A): (A, String) =
    val buf = ByteArrayOutputStream()
    val capture = PrintStream(buf, true, "UTF-8")
    val oldOut = System.out
    val oldErr = System.err
    System.setOut(capture)
    System.setErr(capture)
    try
      val result = Console.withOut(capture)(Console.withErr(capture)(body))
      (result, buf.toString(StandardCharsets.UTF_8))
    finally
      System.setOut(oldOut)
      System.setErr(oldErr)

  private def sanitize(id: CellId): String =
    id.map(c => if c.isLetterOrDigit then c else '_')

  private def shortTypeName(name: String): String =
    name
      .replace("java.lang.", "")
      .replace("scala.collection.immutable.", "")
      .replace("scala.", "")

  private object Diagnostic0:
    def apply(d: Diagnostic, headerLines: Int): KernelProtocol.Diagnostic =
      val line = if d.pos.exists then d.pos.line + 1 - headerLines else 0
      val col = if d.pos.exists then d.pos.column else 0
      val severity = d.level match
        case interfaces.Diagnostic.ERROR   => "error"
        case interfaces.Diagnostic.WARNING => "warning"
        case _                             => "info"
      KernelProtocol.Diagnostic(d.msg.message, line, col, severity)

private final class CollectingReporter extends Reporter:
  private val buf = mutable.Buffer.empty[Diagnostic]
  def collected: Seq[Diagnostic] = buf.toSeq
  override def doReport(dia: Diagnostic)(using Context): Unit = buf += dia
