package notebook.server

import scala.collection.mutable
import scala.util.control.NonFatal

import dotty.tools.dotc.ast.untpd
import dotty.tools.dotc.core.Contexts.{Context, ContextBase}
import dotty.tools.dotc.parsing.Parsers.Parser
import dotty.tools.dotc.reporting.Reporter
import dotty.tools.dotc.util.SourceFile

/** Parse-level view of a cell for probe-context selection: the names it
  * references and the names it defines at the top level. Mirrors the
  * kernel's `DepScan` extraction (kept in sync by hand — the server does not
  * depend on the kernel module).
  */
object CellScan:

  // the default context reports through ConsoleReporter — parse errors in a
  // half-typed (or non-Scala text) cell would print straight to the server's
  // stdout; scanning must be silent, the errors are not ours to report
  private def silentCtx: Context =
    ContextBase().initialCtx.fresh.setReporter(Reporter.NoReporter)

  /** Every identifier the source mentions. Noisy by design (locals, method
    * names) — callers intersect with names other cells actually define.
    */
  def refs(source: String): Set[String] =
    try
      given Context = silentCtx
      val sourceFile = SourceFile.virtual("<cell>", source)
      val parser = Parser(sourceFile)(using summon[Context].withSource(sourceFile))
      val stats = parser.blockStatSeq()
      val out = mutable.Set.empty[String]
      object collector extends untpd.UntypedTreeTraverser:
        def traverse(tree: untpd.Tree)(using Context): Unit = tree match
          case untpd.Ident(name) => out += name.toString
          case _                 => traverseChildren(tree)
      stats.foreach(collector.traverse)
      out.toSet
    catch case NonFatal(_) => Set.empty

  /** Top-level `import` clauses as source text (normalized to start with the
    * keyword — later clauses of a multi-clause statement have keyword-less
    * spans). Mirrors the kernel's post-typer harvest: the kernel injects
    * these into cells below; the server folds them into cell hashes and the
    * import-change invalidation rule, from sources alone.
    */
  def imports(source: String): Vector[String] =
    try
      given Context = silentCtx
      val sourceFile = SourceFile.virtual("<cell>", source)
      val parser = Parser(sourceFile)(using summon[Context].withSource(sourceFile))
      val out = mutable.LinkedHashSet.empty[String]
      parser.blockStatSeq().foreach {
        case imp: untpd.Import if imp.span.exists =>
          val raw = source.substring(imp.span.start, imp.span.end.min(source.length)).trim
          out += (if raw.startsWith("import") then raw else "import " + raw)
        case _ => ()
      }
      out.toVector
    catch case NonFatal(_) => Vector.empty

  /** Top-level definition names: vals, vars, defs, objects, classes, enums,
    * type aliases, givens.
    */
  def defs(source: String): Set[String] =
    try
      given Context = silentCtx
      val sourceFile = SourceFile.virtual("<cell>", source)
      val parser = Parser(sourceFile)(using summon[Context].withSource(sourceFile))
      parser
        .blockStatSeq()
        .collect {
          case vd: untpd.ValDef                                      => vd.name.toString
          case dd: untpd.DefDef if !dd.name.toString.startsWith("<") => dd.name.toString
          case md: untpd.ModuleDef                                   => md.name.toString
          case td: untpd.TypeDef                                     => td.name.toString
        }
        .toSet
    catch case NonFatal(_) => Set.empty
