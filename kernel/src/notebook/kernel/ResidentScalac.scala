package notebook.kernel

import scala.util.control.NonFatal

import dotty.tools.dotc.{Compiler, Driver, Run}
import dotty.tools.dotc.ast.untpd
import dotty.tools.dotc.core.Contexts.{ctx, Context, ContextBase, FreshContext}
import dotty.tools.dotc.core.Mode
import dotty.tools.dotc.core.Phases.Phase
import dotty.tools.dotc.core.StdNames.nme
import dotty.tools.dotc.core.Symbols.{defn, newImportSymbol, requiredModuleRef}
import dotty.tools.dotc.parsing.Parsers.Parser
import dotty.tools.dotc.reporting.Reporter
import dotty.tools.dotc.typer.ImportInfo
import dotty.tools.dotc.typer.ImportInfo.{withRootImports, RootRef}
import dotty.tools.dotc.typer.TyperPhase
import dotty.tools.dotc.util.SourceFile

/** REPL-style resident compiler. A single [[ContextBase]] lives across
  * evaluations, so the classpath is scanned and the stdlib's TASTy loaded
  * once; each cell compile is an incremental `Run` against the retained
  * symbol table — the same architecture (and speed) as a REPL session, where
  * only the first input pays the cold-start cost.
  *
  * Cross-cell visibility is injected at the compiler-context level, the way
  * the Scala 3 REPL propagates bindings between lines: each compile's Run
  * gets a root context with one wildcard root-import layer per visible
  * upstream cell object, folded in notebook position order so a nearer
  * cell's bindings shadow a farther one's (and givens cross cells, which
  * textual selector imports never provided). `TyperPhase` therefore runs
  * with `addRootImports = false` — the standard scala/Predef imports are
  * applied here, OUTERMOST, so cell bindings shadow Predef rather than the
  * reverse.
  *
  * Consequences of the shared symbol table:
  *   - the platform's classpath scan is created once per ContextBase, from
  *     the FIRST compile's `-classpath`; later classpath changes are ignored.
  *     Callers therefore pass the full classpath (the latest output dir of
  *     every evaluated cell included) every time: entries present at base
  *     creation resolve from classfiles/TASTy, anything newer resolves from
  *     the retained symbol table — and a base rebuilt after [[discard]]
  *     snapshots everything compiled so far;
  *   - re-compiling an existing name is safe: dotc denotations are versioned
  *     by run, and a new run's definition supersedes the old one — named
  *     types written against the old definition re-resolve against the new
  *     one ([[ResidentRedefinitionSuite]] guards this, it is what stable
  *     cell object names rely on).
  *
  * [[discard]] drops the base — used after a cancellation or crash mid-
  * compile, when the retained state cannot be trusted, and on session reset.
  * The next compile then pays one cold start again.
  */
final class ResidentScalac:

  // the state armed before a compile and read after it — dotc instantiates
  // fresh Phase objects per compile plan, so the plan gets thin phases that
  // all write here (kernel evals are single-threaded)
  private val membersCollector = MemberCollector()
  // per visible upstream cell, outermost first (notebook position order: the
  // LAST entry is the nearest cell above and wins name collisions): the
  // wrapper object to root-import, plus that cell's harvested top-level
  // import clauses, re-typed here so imports propagate to cells below
  private var injectedRoots: Vector[(String, Vector[String])] = Vector.empty

  private def newDriver(): Driver = new Driver:
    private val base = ContextBase()
    // ONE compiler instance drives every run, like the REPL's ReplCompiler
    // and dotc's own Resident driver: phase state on the shared base is tied
    // to the compiler's identity, and a fresh Compiler per call against a
    // retained base is unstable
    private object residentCompiler extends Compiler:
      // member extraction rides the compile itself (end of the frontend —
      // exactly the trees the pickler writes), replacing the per-eval
      // TastyInspector round trip. Fresh phase per plan: dotc asserts a
      // Phase object is never installed twice. TyperPhase must not add the
      // standard root imports per unit — they would nest INSIDE the cell
      // layers and let Predef shadow cell bindings.
      override protected def frontendPhases: List[List[Phase]] =
        super.frontendPhases.map(_.map {
          case _: TyperPhase => TyperPhase(addRootImports = false)
          case p             => p
        }) ++ List(List(MemberExtractionPhase(membersCollector)))

      // mirrors Compiler.newRun, returning a Run whose root context carries
      // the cell root-import layers (the ReplCompiler.newRun pattern)
      override def newRun(using Context): Run =
        reset()
        val roots = injectedRoots
        val rctx =
          if ctx.settings.Xsemanticdb.value || ctx.settings.YsafeInitGlobal.value then
            ctx.addMode(Mode.ReadPositions)
          else ctx
        new Run(this, rctx):
          override protected def rootContext(using Context): Context =
            val rootCtx = super.rootContext.fresh
              .withRootImports // scala, java.lang, Predef — outermost
              .fresh
              .setOwner(defn.EmptyPackageClass): Context
            roots.foldLeft(rootCtx) { case (c, (objName, importTexts)) =>
              // an empty object name is an imports-only layer: a cell whose
              // top-level imports were seeded without evaluating it (the
              // compile-scope half of the dependency graph) — bindings stay
              // invisible until the cell really runs
              val withCell: Context =
                if objName.isEmpty then c
                else
                  given Context = c
                  c.fresh
                    .setNewScope
                    .withRootImports(
                      List(RootRef(() => requiredModuleRef(nme.EMPTY_PACKAGE ++ "." ++ objName)))
                    )
              importTexts.foldLeft(withCell)(inheritedImportLayer)
            }

          /** One context layer per inherited import clause, re-typed against
            * the chain built so far (so a prefix may itself come from a cell
            * above). A clause that no longer resolves is dropped silently —
            * the code that needed it then fails at ITS use site, instead of
            * an inherited-import diagnostic the cell never wrote.
            */
          private def inheritedImportLayer(c: Context, text: String): Context =
            try
              val src = SourceFile.virtual("<inherited-import>", text)
              val stats = Parser(src)(using c.fresh.setSource(src)).blockStatSeq()
              stats.foldLeft(c) {
                case (cc, imp: untpd.Import) =>
                  given Context = cc
                  val silent = cc.fresh.setReporter(Reporter.NoReporter)
                  val prefix = cc.typer.typedExpr(imp.expr)(using silent)
                  if prefix.tpe.isError then cc
                  else
                    val sym = newImportSymbol(cc.owner, prefix)
                    cc.fresh.setNewScope
                      .setImportInfo(ImportInfo(sym, imp.selectors, imp.expr))
                case (cc, _) => cc
              }
            catch case NonFatal(_) => c

    override protected def newCompiler(using Context): Compiler = residentCompiler
    locally {
      // symbol loaders capture the base context at platform init and report
      // through ITS reporter — the default ConsoleReporter, which prints to
      // stdout. In the kernel, stdout is the protocol channel: a lazily
      // triggered warning (e.g. duplicate stdlib on the deps classpath) would
      // corrupt it. Per-compile diagnostics still flow through the reporter
      // handed to `process`.
      base.initialCtx match
        case f: FreshContext => f.setReporter(Reporter.NoReporter)
        case _               => ()
    }
    override protected def initCtx: Context =
      // shared ContextBase (symbol table, platform) but a pristine settings
      // state per compile — dotc mutates the state during argument
      // distillation, and reusing it makes every later `-d` assignment warn
      // "Option -d was updated" into the cell's diagnostics
      val root = base.initialCtx
      root.fresh.setSettings(root.settings.defaultState)

  private var driver: Driver = newDriver()

  /** Compile; `injectRoots` carries, per visible upstream cell (outermost
    * first), the wrapper object whose members become visible to this compile
    * via a root-import layer, plus its top-level import clauses to re-type
    * on top. When `extractFor` names the wrapper object, the compile also
    * collects the cell's members and returns them (None when extraction is
    * off or failed — callers then fall back to TASTy inspection).
    */
  def compile(
      args: Array[String],
      reporter: Reporter,
      extractFor: Option[String] = None,
      injectRoots: Vector[(String, Vector[String])] = Vector.empty
  ): Option[TastyBindings.Members] =
    membersCollector.prepare(extractFor)
    injectedRoots = injectRoots
    try
      driver.process(args, reporter)
      membersCollector.take()
    catch
      case e: Throwable =>
        discard() // the resident state may be half-built; do not trust it
        throw e
    finally injectedRoots = Vector.empty

  def discard(): Unit =
    driver = newDriver()
