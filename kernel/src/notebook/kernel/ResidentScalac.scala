package notebook.kernel

import dotty.tools.dotc.{Compiler, Driver}
import dotty.tools.dotc.core.Contexts.{Context, ContextBase, FreshContext}
import dotty.tools.dotc.reporting.Reporter

/** REPL-style resident compiler. A single [[ContextBase]] lives across
  * evaluations, so the classpath is scanned and the stdlib's TASTy loaded
  * once; each cell compile is an incremental `Run` against the retained
  * symbol table — the same architecture (and speed) as a REPL session, where
  * only the first input pays the cold-start cost.
  *
  * Consequences of the shared symbol table:
  *   - the platform's classpath scan is created once per ContextBase, from
  *     the FIRST compile's `-classpath`; later classpath changes are ignored.
  *     Callers therefore pass the full growing classpath (generation output
  *     dirs included) every time: entries present at base creation resolve
  *     from classfiles/TASTy, anything newer resolves from the retained
  *     symbol table — and a base rebuilt after [[discard]] snapshots
  *     everything compiled so far;
  *   - re-compiling an existing name is safe: dotc denotations are versioned
  *     by run, and a new run's definition supersedes the old one.
  *
  * [[discard]] drops the base — used after a cancellation or crash mid-
  * compile, when the retained state cannot be trusted, and on session reset.
  * The next compile then pays one cold start again.
  */
final class ResidentScalac:

  private def newDriver(): Driver = new Driver:
    private val base = ContextBase()
    // ONE compiler instance drives every run, like the REPL's ReplCompiler
    // and dotc's own Resident driver: phase state on the shared base is tied
    // to the compiler's identity, and a fresh Compiler per call against a
    // retained base is unstable
    private object residentCompiler extends Compiler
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

  def compile(args: Array[String], reporter: Reporter): Unit =
    try driver.process(args, reporter)
    catch
      case e: Throwable =>
        discard() // the resident state may be half-built; do not trust it
        throw e

  def discard(): Unit =
    driver = newDriver()
