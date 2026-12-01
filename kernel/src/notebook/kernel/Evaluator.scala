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

/** Compiles and runs cells. Each cell wraps in an object with a STABLE name
  * (`Cell_<id>`); re-evaluation recompiles the same name into a fresh output
  * dir and a fresh child-first classloader layer, so downstream bytecode
  * keeps linking across upstream re-runs. Cross-cell visibility is injected
  * at the compiler-context level ([[ResidentScalac]]): one wildcard
  * root-import layer per visible upstream cell, folded in notebook position
  * order — nearest cell above wins name collisions, givens cross cells, and
  * no synthetic import lines pollute the wrapper source. DAG edges come from
  * the typed trees (references that actually resolved into another cell's
  * object), collected by the same in-compile phase as member extraction.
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
      exports: Vector[String],
      /** the cell's top-level `import` clauses (source text), injected into
        * cells below so imports propagate down the notebook
        */
      imports: Vector[String],
      /** the source this unit was compiled from */
      source: String,
      /** whole-cell API hash — see [[apiHashOf]] */
      apiHash: String,
      /** the extraction result of the compile, kept for recompile-skipped
        * re-runs (exports, types, used symbols are all still valid)
        */
      members: TastyBindings.Members,
      /** the upstream world this unit compiled against: (objectName,
        * apiHash, imports) per injected cell, in injection order. A re-run
        * may skip recompilation iff this snapshot is unchanged.
        */
      compiledAgainst: Vector[(String, String, Vector[String])]
  )

  /** Whole-cell API hash — v1 of the incremental contract. A cell exporting
    * only vals hashes their names and full declared types: a value-only
    * change (a slider tick rewriting `val rate = 0.05`) keeps the hash, so
    * downstream bytecode keeps linking and downstream cells re-run without
    * recompiling. Anything structural — defs, classes, objects, givens,
    * type aliases (signatures the extraction does not fully capture, or
    * members that participate in implicit search / inline into consumers) —
    * falls back to hashing the source, i.e. downstream always recompiles
    * when the source changed. Per-name precision is a later slice.
    */
  private def apiHashOf(source: String, members: TastyBindings.Members): String =
    val valsOnly = members.exports.nonEmpty && members.exports.forall(_.kind == "val")
    if valsOnly then
      Hashing.hashParts(
        members.exports.map(m => s"${m.name}:${members.valTypes.get(m.name).fold("?")(_.full)}")
      )
    else Hashing.hashParts(Vector(source))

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
  // per-evaluation output directory counter — naming only, object names are
  // stable per cell
  private var generation = 0
  private var units = Map.empty[CellId, CellUnit]
  // successful evaluations, oldest first (a re-evaluation moves to the end):
  // the injection order for unrestricted evals, and the classpath assembly
  // order for a base rebuilt after a compiler-state discard
  private var evalOrder = Vector.empty[CellId]
  // parse-level top-level imports seeded by the server for cells NOT yet
  // evaluated this session (compile-scope dependencies): injected as
  // imports-only layers (empty object name), re-typed at injection like any
  // inherited import. A real evaluation supersedes the seed.
  private var importSeeds = Map.empty[CellId, Vector[String]]
  // binding name -> owning cells, most recent evaluation first — parse-level
  // resolution for the bridge path (textual imports) and the
  // extraction-failure fallback for DAG edges
  private var globalBindings = Map.empty[String, Vector[CellId]]

  /** Child-first classloader layer holding one cell evaluation's classes.
    * Object names are stable across re-evaluations, so a re-evaluated cell's
    * classes must shadow the same names deeper in the chain — a plain
    * parent-first URLClassLoader would keep resolving the oldest definition.
    * Each layer's directory contains only its own cell's classes, so
    * child-first lookups cannot shadow kernel or library classes.
    */
  private final class CellLayerLoader(outDir: Path, parent: ClassLoader)
      extends URLClassLoader(Array(outDir.toUri.toURL), parent):
    override protected def loadClass(name: String, resolve: Boolean): Class[?] =
      getClassLoadingLock(name).synchronized {
        val c = findLoadedClass(name) match
          case null =>
            try findClass(name)
            catch case _: ClassNotFoundException => super.loadClass(name, false)
          case loaded => loaded
        if resolve then resolveClass(c)
        c
      }

  /** Stable wrapper-object name per cell — re-evaluations recompile the same
    * name, so consumers' bytecode keeps linking across upstream re-runs.
    * When sanitization is lossy (managed-cell ids like `owner--name`), a
    * stable hash of the raw id disambiguates colliding ids.
    */
  private def objectNameFor(id: CellId): String =
    val s = sanitize(id)
    if s == id then s"Cell_$s"
    else s"Cell_${s}_${java.lang.Integer.toString(id.hashCode & 0x7fffffff, 36)}"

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
    evalOrder = Vector.empty
    importSeeds = Map.empty
    globalBindings = Map.empty
    Vars.clear()
    resident.discard()

  def invalidate(id: CellId): Unit =
    units -= id
    importSeeds -= id
    evalOrder = evalOrder.filterNot(_ == id)
    globalBindings = globalBindings.view
      .mapValues(_.filterNot(_ == id))
      .filter((_, owners) => owners.nonEmpty)
      .toMap

  /** `onStdout` receives pieces of the cell's stdout as they are printed —
    * used to stream output while the evaluation is still running. The full
    * aggregated stdout is still returned in the response.
    */
  /** Register a not-yet-evaluated cell's top-level imports (parse-level,
    * from the server's scan) so cells below can compile against them without
    * the cell ever running — evaluation later replaces the seed.
    */
  def seedImports(id: CellId, imports: Vector[String]): Unit =
    if !units.contains(id) then importSeeds = importSeeds.updated(id, imports)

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

    // parse-level name resolution — most recently evaluated VISIBLE owner
    // per referenced name. The BRIDGE path still links cells with textual
    // selector imports (an isolated compiler has no context to inject), and
    // the resident path falls back to this for DAG edges when the extraction
    // phase failed.
    val visibleSet = visible.toSet
    def ownerFor(n: String): Option[CellId] =
      globalBindings
        .getOrElse(n, Vector.empty)
        .filterNot(_ == id)
        .find(owner => visible.isEmpty || visibleSet(owner))
    lazy val resolved: Map[String, CellId] =
      scan.referencedNames.iterator.flatMap(n => ownerFor(n).map(n -> _)).toMap
    lazy val importsByCell: Vector[(CellId, Vector[String])] =
      resolved.keys.toVector.sorted.groupBy(resolved(_)).toVector.sortBy(_._1)
    val importLines =
      if bridge.isEmpty then Vector.empty
      else
        importsByCell.map { (owner, names) =>
          s"import ${units(owner).objectName}.{${names.mkString(", ")}}"
        }

    val rewritten = scan.lastExprSpan match
      case Some((start, end)) =>
        source.substring(0, start) + "val __result = (\n" + source.substring(start, end) + "\n)" + source.substring(end)
      case None => source

    // cross-cell visibility, REPL-style: one root-import layer (plus that
    // cell's inherited-import layers) per upstream cell object, in notebook
    // position order (unrestricted evals fall back to evaluation order, most
    // recent innermost). Never the cell itself — a re-evaluation must not
    // resolve names against its own previous bindings.
    // full layers (bindings + imports) for evaluated cells; imports-only
    // layers (empty object name) for cells whose imports were seeded but
    // never evaluated
    val injectionLayers: Vector[(String, Vector[String])] =
      (if visible.nonEmpty then visible else evalOrder)
        .filter(_ != id)
        .flatMap(v =>
          units.get(v).map(u => (u.objectName, u.imports))
            .orElse(importSeeds.get(v).filter(_.nonEmpty).map(("", _)))
        )
    // the compile inputs beyond the cell's own source: upstream object
    // names, API hashes and inherited imports, in injection order
    val snapshot = injectionLayers.map((obj, im) =>
      (obj, units.values.find(_.objectName == obj).map(_.apiHash).getOrElse(""), im)
    )
    // recompile-skip: same source compiled against the same upstream world —
    // the existing classfiles still link (binary compatibility IS "upstream
    // API hashes unchanged"), so re-running needs only a fresh loader layer
    // whose init re-executes the cell. This is what keeps value-only
    // cascades (slider drags) compile-free.
    val reusedUnit = units.get(id).filter(u =>
      bridge.isEmpty && u.source == source && u.compiledAgainst == snapshot
    )

    val objectName = reusedUnit.fold(objectNameFor(id))(_.objectName)
    val headerLines = 1 + importLines.length

    // With a custom compiler, its own stdlib replaces the kernel's on the
    // compile classpath — two stdlib versions confuse TASTy reading in both
    // directions. (Runtime still uses the kernel's stdlib via the classloader
    // chain.)
    def isStdlibJar(p: String): Boolean =
      val n = p.substring(p.lastIndexOf(java.io.File.separatorChar) + 1)
      n.startsWith("scala3-library") || n.startsWith("scala-library")
    val kernelCp = System.getProperty("java.class.path").split(java.io.File.pathSeparator).toSeq
    // full classpath including the LATEST output dir of every evaluated cell
    // (stable object names: exactly one dir per cell, no duplicates). The
    // resident compiler's platform snapshots the classpath at each base's
    // FIRST compile and ignores later changes — which is exactly right:
    // cells compiled before the base resolve from their classfiles/TASTy,
    // cells compiled in the base resolve from its retained symbol table.
    // Without these dirs, a base rebuilt after a discard (cancellation,
    // crash) lost every earlier cell: "Not found: Cell_x" until the upstream
    // cell was re-evaluated.
    val classpathEntries =
      bridge.map(_.libraryJars.map(_.toString)).getOrElse(Nil)
        ++ (if bridge.isDefined then kernelCp.filterNot(isStdlibJar) else kernelCp)
        ++ (depsClasspath ++ evalOrder.flatMap(units.get).map(_.outDir)).map(_.toString)
    val classpath = classpathEntries.mkString(java.io.File.pathSeparator)

    val compileStarted = System.nanoTime()
    // members extracted during the resident compile itself (None on the
    // bridge path or if the phase failed — those fall back to TASTy reading);
    // a recompile-skipped re-run reuses the stored extraction unchanged
    var extracted: Option[TastyBindings.Members] = reusedUnit.map(_.members)
    var outDir: Path = reusedUnit.map(_.outDir).orNull
    val compileErrors: Vector[KernelProtocol.Diagnostic] =
      if reusedUnit.isDefined then Vector.empty
      else
        // Display captures are compiled with the cell, so ValueDisplay
        // derivation sees the bindings' static types (e.g. named-tuple
        // labels). Appended after the source: they never disturb user-facing
        // diagnostic positions.
        val capturedNames =
          if skipCaptures then Vector.empty
          else scan.valNames ++ (if scan.lastExprSpan.isDefined then Vector("__result") else Vector.empty)
        val captureLines = capturedNames.distinct.map { n =>
          s"val `__display_$n` = notebook.kernel.Inspect.of(`$n`)"
        }
        val wrapper =
          s"object $objectName {\n${importLines.mkString("\n")}${if importLines.isEmpty then "" else "\n"}$rewritten\n${captureLines.mkString("\n")}\n}\n"

        // fresh dir per ATTEMPT (not per success): with stable object names,
        // a failed compile's debris in a reused dir would be committed by the
        // next cell's successful eval and shadow real classes in its layer
        val genDir = Files.createDirectories(workDir.resolve(s"gen$generation"))
        generation += 1
        val srcFile = genDir.resolve(s"$objectName.scala")
        Files.write(srcFile, wrapper.getBytes(StandardCharsets.UTF_8))
        outDir = Files.createDirectories(genDir.resolve("classes"))

        // -experimental: cells may use experimental features, and the
        // kernel's own classes (Inspect, dataframe-nt) referenced by the
        // wrapper carry the flag
        def argsWith(cp: String) =
          Vector("-d", outDir.toString, "-classpath", cp)
            ++ (if supportsExperimentalFlag then Vector("-experimental") else Vector.empty)
            ++ scalacOptions
            ++ Vector("-color:never", srcFile.toString)

        bridge match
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
            val injectRoots = injectionLayers
            val reporter = new CollectingReporter
            extracted = resident.compile(
              argsWith(classpath).toArray,
              reporter,
              extractFor = Some(objectName),
              injectRoots = injectRoots
            )
            if reporter.hasErrors then
              reporter.collected.toVector.map(d => Diagnostic0(d, headerLines))
            else Vector.empty

    val compileMs = (System.nanoTime() - compileStarted) / 1_000_000

    if compileErrors.nonEmpty then
      return KernelResponse.EvalFailed(id, "compilation failed", compileErrors, "")

    val loader = CellLayerLoader(outDir, chainLoader)
    val execStarted = System.nanoTime()
    WidgetRuntime.begin(id) // registrations are a side effect of class init below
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
    // a `notebook.api` widget takes the name of the cell's one top-level
    // val (`val n = slider(…)`): the managed cell then exports `n` right
    // below, shadowing this cell's default for every cell further down
    val selfDeclared = WidgetRuntime.endSelfDeclared()
    val (apiWidgets, apiWidgetWarnings) = selfDeclared match
      case Vector() => (Vector.empty[notebook.core.Widget], Vector.empty[String])
      case Vector(spec) if scan.valNames.sizeIs == 1 && scan.definedNames.sizeIs == 1 =>
        (Vector(notebook.core.Widget(scan.valNames.head, spec)), Vector.empty[String])
      case _ =>
        (
          Vector.empty[notebook.core.Widget],
          Vector(
            "a notebook.api widget is live only as the whole right-hand side of its own " +
              "top-level val, alone in its cell (`val n = slider(1, 10, 4)`); here it is just " +
              "its default value"
          )
        )
    val widgets = WidgetRuntime.end() ++ apiWidgets
    val widgetWrites = WidgetRuntime.endWrites().map(KernelProtocol.WidgetWrite(_, _))
    val varWrites = Vars.endWrites()
    val varTouches = Vars.endTouches()
    val varReads = Vars.endReads()
    val varObserves = Vars.endObserves()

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
        // commit this evaluation: its layer becomes the chain head, its
        // outDir the cell's latest
        chainLoader = loader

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

        units = units.updated(
          id,
          CellUnit(
            id,
            objectName,
            outDir,
            exports,
            imports = members.importClauses,
            source = source,
            apiHash = apiHashOf(source, members),
            members = members,
            compiledAgainst = snapshot
          )
        )
        evalOrder = evalOrder.filterNot(_ == id) :+ id
        globalBindings = {
          val cleared = globalBindings.view
            .mapValues(_.filterNot(_ == id))
            .toMap
          exports
            .foldLeft(cleared)((m, n) => m.updated(n, id +: m.getOrElse(n, Vector.empty)))
            .filter((_, owners) => owners.nonEmpty)
        }

        val objectToCell = units.values.map(u => u.objectName -> u.id).toMap

        // DAG edges: post-typer used symbols when the extraction phase ran
        // (references that actually resolved into another cell's object);
        // parse-level resolution otherwise (bridge cells, phase failure)
        val (used, dependsOn) = extracted match
          case Some(m) =>
            val owners = m.usedMembers
              .flatMap((ownerObject, _) => objectToCell.get(ownerObject))
              .filterNot(_ == id)
              .distinct
              .sorted
            val names = m.usedMembers
              .map(_._2)
              .filterNot(_.startsWith("Cell_"))
              .distinct
              .sorted
            (names, owners)
          case None =>
            (resolved.keys.toVector.sorted, importsByCell.map(_._1))

        // writes to another cell's `var` bypass the DAG: dependents of the
        // owner won't re-run and cached results go silently stale
        val warnings = members.foreignVarWrites.map { (ownerObject, varName) =>
          val ownerCell = objectToCell.getOrElse(ownerObject, ownerObject.stripPrefix("Cell_"))
          s"this cell assigns to var '$varName' defined in cell '$ownerCell' — the DAG cannot see " +
            s"writes: dependents of '$ownerCell' will not re-run and cached results go stale. " +
            "Use a reactive var instead: notebook.kernel.Vars.reactive/set."
        }

        val durationMs = (System.nanoTime() - started) / 1_000_000
        KernelResponse.Evaluated(
          id, bindings, display, used, dependsOn, stdout, durationMs, objectName, outDir.toString,
          exports, resultType, compileMs, execMs, widgets, varWrites, widgetWrites,
          warnings ++ apiWidgetWarnings,
          varTouches = varTouches, varReads = varReads, varObserves = varObserves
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
