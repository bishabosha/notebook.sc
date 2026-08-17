package notebook.kernel

import scala.collection.mutable

import dotty.tools.dotc.ast.untpd
import dotty.tools.dotc.core.Contexts.{Context, ContextBase}
import dotty.tools.dotc.parsing.Parsers.Parser
import dotty.tools.dotc.parsing.Tokens
import dotty.tools.dotc.util.SourceFile

/** Uses the Scala 3 parser to inspect cell sources before compilation: which
  * names a cell references (to wire the DAG and generate precise imports) and
  * whether the final statement is a bare expression (to capture it as the
  * cell's result). This is the first level of "compiler instrumentation";
  * deeper tracking can hook the typed trees later.
  */
object DepScan:

  final case class Scan(
      referencedNames: Set[String],
      /** [start, end) span of the trailing expression in the source, if any. */
      lastExprSpan: Option[(Int, Int)],
      /** plain top-level `val` names, for display-capture instrumentation */
      valNames: Vector[String]
  )

  val emptyScan: Scan = Scan(Set.empty, None, Vector.empty)

  def scan(source: String): Either[String, Scan] =
    given Context = ContextBase().initialCtx.fresh
    try
      val sourceFile = SourceFile.virtual("<cell>", source)
      val parser = Parser(sourceFile)(using summon[Context].withSource(sourceFile))
      val stats = parser.blockStatSeq()
      val refs = mutable.Set.empty[String]
      object collector extends untpd.UntypedTreeTraverser:
        def traverse(tree: untpd.Tree)(using Context): Unit = tree match
          case untpd.Ident(name) => refs += name.toString
          case _                 => traverseChildren(tree)
      stats.foreach(collector.traverse)
      val lastExpr = stats.lastOption.collect {
        case t if t.isTerm && t.span.exists => (t.span.start, t.span.end)
      }
      val valNames = stats.collect {
        case vd: untpd.ValDef
            if !vd.mods.is(dotty.tools.dotc.core.Flags.Given)
              && !vd.mods.is(dotty.tools.dotc.core.Flags.Private) =>
          vd.name.toString
      }.toVector
      Right(Scan(refs.toSet, lastExpr, valNames))
    catch case e: Throwable => Left(s"parse failed: ${e.getMessage}")
