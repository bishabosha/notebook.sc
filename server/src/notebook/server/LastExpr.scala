package notebook.server

import scala.util.control.NonFatal

import dotty.tools.dotc.ast.untpd
import dotty.tools.dotc.core.Contexts.{Context, ContextBase}
import dotty.tools.dotc.parsing.Parsers.Parser
import dotty.tools.dotc.util.SourceFile

/** Finds the span of a cell's trailing expression — the presentation-compiler
  * probe must rewrite it to `val __result = (...)` exactly like the kernel
  * does, or the probe reports a spurious "pure expression does nothing in
  * statement position" warning for code that is, in reality, captured.
  */
object LastExpr:

  def span(source: String): Option[(Int, Int)] =
    try
      given Context = ContextBase().initialCtx.fresh
      val sourceFile = SourceFile.virtual("<probe>", source)
      val parser = Parser(sourceFile)(using summon[Context].withSource(sourceFile))
      val stats = parser.blockStatSeq()
      stats.lastOption.collect {
        // must mirror DepScan: an Assign wrapped in the capture parens would
        // read as a one-field named tuple `(x = 47)`
        case t if t.isTerm && !t.isInstanceOf[untpd.Assign] && t.span.exists =>
          (t.span.start, t.span.end)
      }
    catch case NonFatal(_) => None
