package notebook.kernel

import java.io.{ByteArrayOutputStream, PrintStream}
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.collection.mutable
import scala.util.control.NonFatal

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
final class Evaluator(
    depsClasspath: Seq[Path],
    compilerJars: Seq[Path] = Nil,
    scalacOptions: Seq[String] = Nil
):

  private final case class CellUnit(
      id: CellId,
      objectName: String,
      outDir: Path,
      exports: Vector[String]
  )

  private val workDir = Files.createTempDirectory("notebook-kernel")
  private val depsLoader = URLClassLoader(depsClasspath.map(_.toUri.toURL).toArray, getClass.getClassLoader)

  /** `//> using scala` support: compile cells with an isolated, coursier-
    * resolved compiler instead of the embedded one.
    */
  private val bridge: Option[CompilerBridge] =
    if compilerJars.isEmpty then None
    else
      try
        val b = CompilerBridge(compilerJars)
        System.err.println(s"[kernel] using custom compiler ${b.versionString}")
        Some(b)
      catch
        case NonFatal(e) =>
          System.err.println(s"[kernel] failed to load custom compiler, falling back: $e")
          None

  private val kernelScala = dotty.tools.dotc.config.Properties.simpleVersionString
  // display captures reference kernel classes whose TASTy an OLDER compiler
  // cannot read; a newer (nightly) compiler reads them fine
  private val skipCaptures = bridge.exists(b => numericVersionLt(b.versionString, kernelScala))
  private val supportsExperimentalFlag =
    bridge.forall(b => !numericVersionLt(b.versionString, "3.4.0"))

  private def numericVersionLt(a: String, b: String): Boolean =
    def core(v: String) =
      v.takeWhile(c => c.isDigit || c == '.').split('.').filter(_.nonEmpty).map(_.toLong)
    val (x, y) = (core(a), core(b))
    x.zipAll(y, 0L, 0L).find((p, q) => p != q).exists((p, q) => p < q)

  private var chainLoader: ClassLoader = depsLoader
  private var generation = 0
  private var units = Map.empty[CellId, CellUnit]
  private var outDirs = Vector.empty[Path]
  // binding name -> owning cells, most recent evaluation first. A vector so
  // notebook-order scoping can skip an owner the requesting cell must not
  // see and still find an older visible definer of the same name.
  private var globalBindings = Map.empty[String, Vector[CellId]]

  /** REPL-style incremental compilation for the default toolchain: earlier
    * generations resolve from the retained symbol table, so only the first
    * compile of a session is cold. (The custom-compiler bridge stays
    * per-invocation.)
    */
  private val resident = ResidentScalac()

  /** Drop the resident compiler's retained state — called after a cancelled
    * evaluation, whose interrupt may have landed mid-compile.
    */
  def discardCompilerState(): Unit = resident.discard()

  def reset(): Unit =
    chainLoader = depsLoader
    units = Map.empty
    outDirs = Vector.empty
    globalBindings = Map.empty
    Vars.clear()
    resident.discard()

  def invalidate(id: CellId): Unit =
    units -= id
    globalBindings = globalBindings.view
      .mapValues(_.filterNot(_ == id))
      .filter((_, owners) => owners.nonEmpty)
      .toMap

  /** `onStdout` receives pieces of the cell's stdout as they are printed —
    * used to stream output while the evaluation is still running. The full
    * aggregated stdout is still returned in the response.
    */
  def eval(
      id: CellId,
      source: String,
      onStdout: String => Unit = _ => (),
      visible: Vector[CellId] = Vector.empty
  ): KernelResponse =
    try evalImpl(id, source, onStdout, visible)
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
                case df: ntdataframe.DataFrame[?] =>
                  val from = offset.max(0)
                  val rows = df.rowStrings(from, from + bounded).map(_.toVector).toVector
                  KernelResponse.Sliced(rows, Vector.empty, df.len)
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
    else
      Render.asGrid(elems, total, maxRows = elems.length) match
        case Some(grid) => KernelResponse.Sliced(grid.rows, Vector.empty, total)
        case None       => KernelResponse.Sliced(Vector.empty, elems.map(Render.item), total)

  private def evalImpl(
      id: CellId,
      source: String,
      onStdout: String => Unit,
      visible: Vector[CellId]
  ): KernelResponse =
    val started = System.nanoTime()
    val scan = DepScan.scan(source).getOrElse(DepScan.emptyScan)

    // notebook-order scoping: resolve each referenced name to its most
    // recently evaluated VISIBLE owner (empty `visible` = unrestricted)
    val visibleSet = visible.toSet
    def ownerFor(n: String): Option[CellId] =
      globalBindings
        .getOrElse(n, Vector.empty)
        .filterNot(_ == id)
        .find(owner => visible.isEmpty || visibleSet(owner))
    val resolved: Map[String, CellId] =
      scan.referencedNames.iterator.flatMap(n => ownerFor(n).map(n -> _)).toMap
    val used = resolved.keys.toVector.sorted
    val importsByCell: Vector[(CellId, Vector[String])] =
      used.groupBy(resolved(_)).toVector.sortBy(_._1)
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
    val capturedNames =
      if skipCaptures then Vector.empty
      else scan.valNames ++ (if scan.lastExprSpan.isDefined then Vector("__result") else Vector.empty)
    val captureLines = capturedNames.distinct.map { n =>
      s"val `__display_$n` = notebook.kernel.Inspect.of(`$n`)"
    }
    val wrapper =
      s"object $objectName {\n${importLines.mkString("\n")}${if importLines.isEmpty then "" else "\n"}$rewritten\n${captureLines.mkString("\n")}\n}\n"

    val genDir = Files.createDirectories(workDir.resolve(s"gen$generation"))
    val srcFile = genDir.resolve(s"$objectName.scala")
    Files.write(srcFile, wrapper.getBytes(StandardCharsets.UTF_8))
    val outDir = Files.createDirectories(genDir.resolve("classes"))

    // With a custom compiler, its own stdlib replaces the kernel's on the
    // compile classpath — two stdlib versions confuse TASTy reading in both
    // directions. (Runtime still uses the kernel's stdlib via the classloader
    // chain.)
    def isStdlibJar(p: String): Boolean =
      val n = p.substring(p.lastIndexOf(java.io.File.separatorChar) + 1)
      n.startsWith("scala3-library") || n.startsWith("scala-library")
    val kernelCp = System.getProperty("java.class.path").split(java.io.File.pathSeparator).toSeq
    // full classpath including generation outDirs. The resident compiler's
    // platform snapshots the classpath at each base's FIRST compile and
    // ignores later changes — which is exactly right: generations older than
    // the base resolve from their classfiles/TASTy, generations compiled in
    // the base resolve from its retained symbol table. Without the outDirs, a
    // discarded base (cancellation, crash) lost every earlier generation:
    // "Not found: Cell_x_N" until the upstream cell was re-evaluated.
    val classpathEntries =
      bridge.map(_.libraryJars.map(_.toString)).getOrElse(Nil)
        ++ (if bridge.isDefined then kernelCp.filterNot(isStdlibJar) else kernelCp)
        ++ (depsClasspath ++ outDirs).map(_.toString)
    val classpath = classpathEntries.mkString(java.io.File.pathSeparator)

    // -experimental: cells may use experimental features, and the kernel's own
    // classes (Inspect, dataframe-nt) referenced by the wrapper carry the flag
    def argsWith(cp: String) =
      Vector("-d", outDir.toString, "-classpath", cp)
        ++ (if supportsExperimentalFlag then Vector("-experimental") else Vector.empty)
        ++ scalacOptions
        ++ Vector("-color:never", srcFile.toString)

    val compileStarted = System.nanoTime()
    // members extracted during the resident compile itself (None on the
    // bridge path or if the phase failed — those fall back to TASTy reading)
    var extracted: Option[TastyBindings.Members] = None
    val compileErrors: Vector[KernelProtocol.Diagnostic] = bridge match
      case Some(b) =>
        val (hasErrors, diags) = b.compile(argsWith(classpath).toArray)
        if hasErrors then
          diags.map(d =>
            KernelProtocol.Diagnostic(
              d.message,
              if d.line >= 0 then d.line + 1 - headerLines else 0,
              d.col,
              d.severity
            )
          )
        else Vector.empty
      case None =>
        val reporter = new CollectingReporter
        extracted = resident.compile(argsWith(classpath).toArray, reporter, extractFor = Some(objectName))
        if reporter.hasErrors then reporter.collected.toVector.map(d => Diagnostic0(d, headerLines))
        else Vector.empty

    val compileMs = (System.nanoTime() - compileStarted) / 1_000_000

    if compileErrors.nonEmpty then
      return KernelResponse.EvalFailed(id, "compilation failed", compileErrors, "")

    val loader = URLClassLoader(Array(outDir.toUri.toURL), chainLoader)
    val execStarted = System.nanoTime()
    WidgetRuntime.begin() // registrations are a side effect of class init below
    Vars.beginWrites()
    val (initResult, stdout) = captureOutput(onStdout) {
      try
        val cls = Class.forName(objectName + "$", true, loader)
        val module = cls.getField("MODULE$").get(null)
        Right((cls, module))
      catch
        case e: ExceptionInInitializerError => Left(Option(e.getCause).getOrElse(e))
        case NonFatal(e)                    => Left(e)
    }

    val execMs = (System.nanoTime() - execStarted) / 1_000_000
    val widgets = WidgetRuntime.end()
    val varWrites = Vars.endWrites()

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

        // declared types and the full export list, preferably collected by
        // the extraction phase during the compile; the TASTy read is the
        // fallback (bridge-compiled cells of our own version, phase failure).
        // Custom-VERSION cells stay parse-level: their TASTy is unreadable.
        val members =
          if bridge.exists(_.versionString != kernelScala) then TastyBindings.Members.empty
          else
            extracted.getOrElse(
              TastyBindings.readMembers(outDir.resolve(objectName + ".tasty"), classpathEntries, objectName)
            )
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
            TypeInfo.of(shortTypeName(m.getGenericReturnType.getTypeName)) // fallback: erased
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
        val resultType = resultAccessor.headOption.map(m =>
          tastyTypes.getOrElse(
            "__result",
            TypeInfo.of(shortTypeName(m.getGenericReturnType.getTypeName))
          )
        )

        // everything importable by other cells: vals, defs, classes, objects,
        // enums, type aliases, givens; when TASTy inspection is unavailable
        // (nightly-compiled cells), fall back to parse-level definitions
        val exports =
          if members.exports.nonEmpty then members.exports.map(_.name)
          else (scan.definedNames ++ bindings.map(_.name)).distinct

        units = units.updated(id, CellUnit(id, objectName, outDir, exports))
        globalBindings = {
          val cleared = globalBindings.view
            .mapValues(_.filterNot(_ == id))
            .toMap
          exports
            .foldLeft(cleared)((m, n) => m.updated(n, id +: m.getOrElse(n, Vector.empty)))
            .filter((_, owners) => owners.nonEmpty)
        }

        val dependsOn = importsByCell.map(_._1)

        // writes to another cell's `var` bypass the DAG: dependents of the
        // owner won't re-run and cached results go silently stale
        val objectToCell = units.values.map(u => u.objectName -> u.id).toMap
        val warnings = members.foreignVarWrites.map { (ownerObject, varName) =>
          val ownerCell = objectToCell.getOrElse(
            ownerObject,
            ownerObject.replaceFirst("""^Cell_""", "").replaceFirst("""_\d+$""", "")
          )
          s"this cell assigns to var '$varName' defined in cell '$ownerCell' — the DAG cannot see " +
            s"writes: dependents of '$ownerCell' will not re-run and cached results go stale. " +
            "Use a reactive var instead: notebook.kernel.Vars.reactive/set."
        }

        val durationMs = (System.nanoTime() - started) / 1_000_000
        KernelResponse.Evaluated(
          id, bindings, display, used, dependsOn, stdout, durationMs, objectName, outDir.toString,
          exports, resultType, compileMs, execMs, widgets, varWrites, warnings
        )

  private def captureOutput[A](onChunk: String => Unit)(body: => A): (A, String) =
    val buf = ByteArrayOutputStream()
    // forward complete lines (and oversized partials) as they are written, so
    // output streams while the cell is still running; `buf` keeps everything
    // for the response
    val forwarding = new java.io.OutputStream:
      private val pending = ByteArrayOutputStream()
      private def emit(): Unit =
        if pending.size > 0 then
          val chunk = pending.toString(StandardCharsets.UTF_8)
          pending.reset()
          try onChunk(chunk)
          catch case NonFatal(_) => ()
      override def write(b: Int): Unit = synchronized {
        buf.write(b)
        pending.write(b)
        if b == '\n' || b == '\r' || pending.size >= 8192 then emit()
      }
      override def write(bs: Array[Byte], off: Int, len: Int): Unit = synchronized {
        buf.write(bs, off, len)
        pending.write(bs, off, len)
        var hasBreak = false
        var i = off
        while !hasBreak && i < off + len do
          if bs(i) == '\n' || bs(i) == '\r' then hasBreak = true
          i += 1
        if hasBreak || pending.size >= 8192 then emit()
      }
      override def flush(): Unit = synchronized(emit())
    val capture = PrintStream(forwarding, true, "UTF-8")
    val oldOut = System.out
    val oldErr = System.err
    System.setOut(capture)
    System.setErr(capture)
    try
      val result = Console.withOut(capture)(Console.withErr(capture)(body))
      capture.flush()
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
