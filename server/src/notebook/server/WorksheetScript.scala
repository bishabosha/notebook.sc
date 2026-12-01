package notebook.server

import scala.collection.mutable
import scala.util.control.NonFatal

import dotty.tools.dotc.ast.untpd
import dotty.tools.dotc.core.Contexts.{Context, ContextBase}
import dotty.tools.dotc.parsing.Parsers.Parser
import dotty.tools.dotc.reporting.Reporter
import dotty.tools.dotc.util.SourceFile

import notebook.core.*

/** A notebook stored as a plain `.worksheet.sc` script (design: TODO.md,
  * "Worksheet-script notebook format"). The file stays an ordinary worksheet
  * — runnable by scala-cli and standard worksheet tools — and is split into
  * cells here when opened in the notebook.
  *
  * A cell is a blank-line-separated group of top-level statements. "Top
  * level" is decided by the parser, so a blank line inside a definition's
  * body does not split a cell, and neither does one inside a block comment.
  *
  * This is the READ-ONLY first slice: [[load]] only. Nothing here writes the
  * file back.
  */
object WorksheetScript:
  val Suffix = ".worksheet.sc"

  def isWorksheet(fileName: String): Boolean = fileName.endsWith(Suffix)

  /** The worksheet as a workspace: one code cell per statement group, in file
    * order, with a parse-level dependency DAG (see [[seedEdges]]).
    */
  def load(name: String, text: String): Workspace =
    val cells = assignIds(split(text)).map((id, source) => Cell(id, CellKind.Code, source))
    Workspace(
      name = name,
      cells = cells,
      edges = seedEdges(cells),
      layouts = Layouts(
        notebook = cells.map(_.id),
        graph = cells.zipWithIndex.map((c, i) => NodePos(c.id, 40.0, 40.0 + 120.0 * i))
      )
    )

  /** Cell sources in file order. Every non-blank character of `text` lands in
    * exactly one cell (comments attach to the statements they sit beside), so
    * nothing is dropped; only the blank lines BETWEEN cells are not part of
    * any cell.
    */
  def split(text: String): Vector[String] =
    val stmts = statements(text)
    val spans = stmts.map(st => (st.start, st.end))
    if spans.isEmpty then
      // nothing parsed as a statement (empty, comment-only, or unparseable):
      // keep the text as one cell so its diagnostics show up in the notebook
      if text.isBlank then Vector.empty else Vector(text.trim)
    else
      // cut points: the text is partitioned into pieces, each owning >= 1 statement
      val pieces = Vector.newBuilder[String]
      var pieceStart = 0
      // a leading comment/directive block, separated from the first
      // statement by a blank line, is a cell of its own (the `//> using`
      // header)
      val lead = text.substring(0, spans.head._1)
      lastBlankRun(lead).foreach { (from, until) =>
        if !lead.substring(0, from).isBlank then
          pieces += lead.substring(0, from)
          pieceStart = until
      }
      for i <- 0 until spans.length - 1 do
        val gapStart = spans(i)._2
        val gap = text.substring(gapStart, spans(i + 1)._1)
        // a widget statement is always a cell of its own, blank line or not
        val forced = stmts(i).isWidget || stmts(i + 1).isWidget
        firstBlankRun(gap).orElse(if forced then Some(lineBreak(gap)) else None).foreach { (from, until) =>
          // before the blank line: trailing comments of the group above;
          // after it: leading comments of the group below
          pieces += text.substring(pieceStart, gapStart + from)
          pieceStart = gapStart + until
        }
      pieces += text.substring(pieceStart)
      pieces.result().map(trimBlankEdges).filter(_.nonEmpty)

  /** Initial edges, from sources alone: a cell depends on the NEAREST cell
    * above it that defines a name it mentions (notebook-order scoping).
    *
    * A SON workspace carries the edges its last evaluation recorded; a
    * worksheet script has never been evaluated by us, and without edges
    * running a cell would not first run the cells it reads from. Mentions
    * are parse-level and noisy (a local can share a top-level name), so this
    * over-approximates — each cell's real dependencies replace its seeded
    * ones the first time it evaluates.
    */
  def seedEdges(cells: Vector[Cell]): Vector[DagEdge] =
    val definedBy = mutable.Map.empty[String, CellId] // name -> nearest definer so far
    val edges = Vector.newBuilder[DagEdge]
    for cell <- cells do
      val deps = CellScan.refs(cell.source).flatMap(definedBy.get) - cell.id
      edges ++= deps.toVector.sorted.map(DagEdge(cell.id, _))
      CellScan.defs(cell.source).foreach(definedBy(_) = cell.id)
    edges.result()

  /** `(id, source)` per cell: the first plain top-level name the cell
    * defines, else its 1-based position (`c<n>`); made unique by suffixing.
    */
  def assignIds(sources: Vector[String]): Vector[(CellId, String)] =
    val used = mutable.Set.empty[String]
    sources.zipWithIndex.map { (source, i) =>
      val base = firstDefinedName(source).filter(isPlainIdent).getOrElse(s"c${i + 1}")
      val id = Iterator.single(base).concat(Iterator.from(2).map(n => s"${base}_$n")).dropWhile(used).next()
      used += id
      id -> source
    }

  // --- parsing ---

  private def silentCtx: Context =
    ContextBase().initialCtx.fresh.setReporter(Reporter.NoReporter)

  private def parse(text: String): List[untpd.Tree] =
    try
      given Context = silentCtx
      val sourceFile = SourceFile.virtual("<worksheet>", text)
      // the same entry point the kernel and CellScan use for cell sources
      Parser(sourceFile)(using summon[Context].withSource(sourceFile)).blockStatSeq()
    catch case NonFatal(_) => Nil

  /** A top-level statement at `[start, end)`. `isWidget`: it has the shape
    * of a `notebook.api` widget declaration — see [[looksLikeWidget]].
    */
  private final case class Stmt(start: Int, end: Int, isWidget: Boolean)

  /** Top-level statements, ordered and non-overlapping. */
  private def statements(text: String): Vector[Stmt] =
    val raw = parse(text).iterator
      .filter(_.span.exists)
      .map(t => Stmt(t.span.start.max(0), t.span.end.min(text.length), looksLikeWidget(t)))
      .filter(st => st.end > st.start)
      .toVector
      .sortBy(_.start)
    // drop anything overlapping its predecessor (error recovery can produce
    // odd spans); the dropped text still lands in a cell as "gap" text
    raw.foldLeft(Vector.empty[Stmt]) { (acc, st) =>
      if acc.lastOption.forall(_.end <= st.start) then acc :+ st else acc
    }

  private val widgetCalls = Set("select", "text", "slider")

  /** `val x = select(…)` / `text(…)` / `slider(…)`, bare or qualified by
    * `api` (`notebook.api.slider(…)`). A widget is live only alone in its
    * cell (the kernel names it after the cell's one val), so such a
    * statement is lifted into a cell of its own.
    *
    * This is a guess from the syntax — whether the call really is the
    * library's is only known once it evaluates. A wrong guess is harmless:
    * an unrelated `select(…)` merely gets a cell to itself.
    */
  private def looksLikeWidget(tree: untpd.Tree): Boolean =
    def callee(t: untpd.Tree): Option[untpd.Tree] = t match
      case untpd.Apply(fun: untpd.Apply, _) => callee(fun)
      case untpd.Apply(fun, _)              => Some(fun)
      case _                                => None
    tree match
      case vd: untpd.ValDef =>
        // straight from the parser the right-hand side is a plain tree
        val rhs = vd.unforcedRhs match
          case t: untpd.Tree @unchecked => Some(t)
          case _                        => None
        rhs.flatMap(callee).exists {
          case untpd.Ident(name)                       => widgetCalls(name.toString)
          case untpd.Select(untpd.Ident(q), name)      => q.toString == "api" && widgetCalls(name.toString)
          case untpd.Select(untpd.Select(_, q), name)  => q.toString == "api" && widgetCalls(name.toString)
          case _                                       => false
        }
      case _ => false

  private def firstDefinedName(source: String): Option[String] =
    parse(source).collectFirst {
      case vd: untpd.ValDef                                      => vd.name.toString
      case dd: untpd.DefDef if !dd.name.toString.startsWith("<") => dd.name.toString
      case md: untpd.ModuleDef                                   => md.name.toString
      case td: untpd.TypeDef                                     => td.name.toString
    }

  private def isPlainIdent(name: String): Boolean =
    name.nonEmpty && name.head.isLetter && name.forall(c => c.isLetterOrDigit || c == '_')

  // --- blank-line detection in the text between statements ---

  /** Runs of blank lines in `gap`, as `[from, until)` offsets: `from` is just
    * after the newline ending the last non-blank line, `until` the start of
    * the next non-blank line. Newlines inside comments do not count, so a
    * block comment containing an empty line never splits a cell.
    */
  private def blankRuns(gap: String): Vector[(Int, Int)] =
    val runs = Vector.newBuilder[(Int, Int)]
    var i = 0
    var lineStart = 0 // start of the current line
    var lineBlank = true // only whitespace seen on the current line so far
    var runStart = -1 // start of the current run of blank lines, if in one
    def endLine(next: Int): Unit =
      if lineBlank && lineStart > 0 then
        // a whole line with nothing on it (the first line of the gap is the
        // tail of a statement's line, never a blank line by itself)
        if runStart < 0 then runStart = lineStart
      else if runStart >= 0 then
        runs += ((runStart, lineStart))
        runStart = -1
      lineStart = next
      lineBlank = true
    while i < gap.length do
      val c = gap(i)
      if c == '\n' then
        endLine(i + 1)
        i += 1
      else if c == '/' && i + 1 < gap.length && gap(i + 1) == '/' then
        lineBlank = false
        while i < gap.length && gap(i) != '\n' do i += 1
      else if c == '/' && i + 1 < gap.length && gap(i + 1) == '*' then
        lineBlank = false
        var depth = 1
        i += 2
        while i < gap.length && depth > 0 do
          if gap.startsWith("/*", i) then
            depth += 1; i += 2
          else if gap.startsWith("*/", i) then
            depth -= 1; i += 2
          else i += 1
        // the rest of the line the comment ends on is not blank either
      else
        if !c.isWhitespace then lineBlank = false
        i += 1
    // the gap's last line is the head of the next statement's line: it closes
    // a pending run but is never blank itself
    if runStart >= 0 then runs += ((runStart, lineStart))
    runs.result()

  /** Where to cut a gap that has no blank line: after its first line break
    * (a trailing comment stays with the statement above), or at its end when
    * both statements share a line.
    */
  private def lineBreak(gap: String): (Int, Int) =
    gap.indexOf('\n') match
      case -1 => (gap.length, gap.length)
      case i  => (i + 1, i + 1)

  private def firstBlankRun(gap: String): Option[(Int, Int)] = blankRuns(gap).headOption
  private def lastBlankRun(gap: String): Option[(Int, Int)] = blankRuns(gap).lastOption

  /** Drop leading blank lines and all trailing whitespace, keeping the first
    * content line's indentation.
    */
  private def trimBlankEdges(piece: String): String =
    val lines = piece.linesIterator.toVector.dropWhile(_.isBlank)
    lines.mkString("\n").stripTrailing
