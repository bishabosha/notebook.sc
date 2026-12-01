package notebook.server

import notebook.core.*

/** A top-level name may be defined by only ONE cell of a notebook (decided
  * 2026-12-01, both file formats — see TODO.md, "Duplicate names").
  *
  * Why: a notebook stored as a worksheet script must mean the same thing to
  * every tool that runs it, and they disagree on redefinition — a script
  * wrapper rejects a duplicate top-level definition, a REPL-style evaluator
  * lets the later one shadow. "No duplicates" is the only portable subset,
  * and one scoping rule for both formats beats a per-format one.
  *
  * The check is parse-level and by plain name: a `class A` and an `object A`
  * in different cells collide too (they would silently not be companions).
  */
object DuplicateNames:

  /** `name`, defined at `[from, to)` of a cell's source, is also defined by
    * cell `other`, which sits above (`otherIsAbove`) or below it.
    */
  final case class Clash(name: String, from: Int, to: Int, other: CellId, otherIsAbove: Boolean)

  /** Clashes of the cell `id` whose source is `source`, against every other
    * code cell in `ordered` (notebook order; `id`'s own entry is skipped, so
    * `source` may be an unsaved edit). One clash per name: against the
    * nearest definer above when there is one, else the nearest below.
    */
  def clashes(
      id: CellId,
      source: String,
      ordered: Vector[Cell],
      definitions: String => Vector[CellScan.Definition] = CellScan.definitions
  ): Vector[Clash] =
    val own = definitions(source).distinctBy(_.name)
    if own.isEmpty then Vector.empty
    else
      // a `notebook.api` widget (`val n = slider(…)`) and the managed cell
      // the notebook materializes for it both define `n` on purpose: the
      // managed cell shadows the declaration's default for the cells below.
      // That pair is the one sanctioned duplicate.
      val ownOwner = ordered.find(_.id == id).flatMap(_.managedBy)
      def paired(c: Cell): Boolean = c.managedBy.contains(id) || ownOwner.contains(c.id)
      val code = ordered.filter(c => c.kind == CellKind.Code && (c.id == id || !paired(c)))
      val at = code.indexWhere(_.id == id)
      // a cell absent from the layout counts as below everything
      val (above, below) =
        if at < 0 then (code, Vector.empty) else (code.take(at), code.drop(at + 1))
      def definer(cells: Iterable[Cell], name: String): Option[CellId] =
        cells.find(c => definitions(c.source).exists(_.name == name)).map(_.id)
      own.flatMap { d =>
        definer(above.reverse, d.name)
          .map(Clash(d.name, d.from, d.to, _, otherIsAbove = true))
          .orElse(definer(below, d.name).map(Clash(d.name, d.from, d.to, _, otherIsAbove = false)))
      }

  private val rule = "a name may be defined by only one cell of a notebook"

  def message(c: Clash): String =
    val where = if c.otherIsAbove then "already defined above" else "also defined below"
    s"`${c.name}` is $where in cell ${c.other} — $rule"

  /** Editor diagnostics: an error on each clashing name, in either cell. */
  def diagnostics(found: Vector[Clash]): Vector[Diag] =
    found.map(c => Diag(c.from, c.to, "error", message(c)))

  /** The run-time failure of a cell that redefines names from cells ABOVE it
    * (the lower definer is the one that fails; the upper one stays valid).
    */
  def runError(found: Vector[Clash]): Option[String] =
    val above = found.filter(_.otherIsAbove)
    if above.isEmpty then None
    else
      Some(
        ("duplicate definition" +: above.map(c => s"`${c.name}` is already defined above in cell ${c.other}"))
          .mkString("\n") + s"\n$rule"
      )
