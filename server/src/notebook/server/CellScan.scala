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

  /** A top-level definition: its name and the `[from, to)` span of the name
    * in the source (the whole definition when the name has no span).
    */
  final case class Definition(name: String, from: Int, to: Int)

  /** Top-level definitions in source order: vals, vars, defs, objects,
    * classes, enums, type aliases, named givens, and every variable a
    * top-level pattern definition binds (`val (a, b) = …`, `val a, b = …`).
    * Anonymous definitions (`given Ord[Int] = …`, `val _ = …`) define no
    * name. Extension methods are not listed.
    */
  def definitions(source: String): Vector[Definition] =
    try
      given Context = silentCtx
      val sourceFile = SourceFile.virtual("<cell>", source)
      val parser = Parser(sourceFile)(using summon[Context].withSource(sourceFile))
      val out = Vector.newBuilder[Definition]
      def add(name: String, tree: untpd.Tree, nameSpan: dotty.tools.dotc.util.Spans.Span): Unit =
        if name.nonEmpty && name != "_" && !name.startsWith("<") then
          val span = if nameSpan.exists then nameSpan else tree.span
          if span.exists then out += Definition(name, span.start.max(0), span.end.min(source.length))
          else out += Definition(name, 0, 0)
      // variables bound by a pattern: lower-case identifiers and `x @ p`
      // binders, but not the extractor/constructor being applied
      def binds(pat: untpd.Tree): Unit = pat match
        case id: untpd.Ident =>
          // a backquoted identifier is a stable-identifier pattern, not a binder
          val n = id.name.toString
          if !id.isBackquoted && n.headOption.exists(c => c.isLower || c == '_') then add(n, id, id.span)
        case b: untpd.Bind =>
          add(b.name.toString, b, b.nameSpan)
          binds(b.body)
        case untpd.Typed(expr, _)     => binds(expr)
        case untpd.Tuple(trees)       => trees.foreach(binds)
        case untpd.Parens(inner)      => binds(inner)
        case untpd.Apply(_, args)     => args.foreach(binds)
        case untpd.InfixOp(l, _, r)   => binds(l); binds(r)
        case _                        => ()
      parser.blockStatSeq().foreach {
        case vd: untpd.ValDef    => add(vd.name.toString, vd, vd.nameSpan)
        case dd: untpd.DefDef    => add(dd.name.toString, dd, dd.nameSpan)
        case md: untpd.ModuleDef => add(md.name.toString, md, md.nameSpan)
        case td: untpd.TypeDef   => add(td.name.toString, td, td.nameSpan)
        case pd: untpd.PatDef    => pd.pats.foreach(binds)
        case _                   => ()
      }
      out.result()
    catch case NonFatal(_) => Vector.empty

  /** Top-level definition names — see [[definitions]]. */
  def defs(source: String): Set[String] =
    definitions(source).iterator.map(_.name).toSet
