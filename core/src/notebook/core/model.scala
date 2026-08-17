package notebook.core

import scalanotation.ReadWriter

/** Stable identifier of a cell within a workspace. */
type CellId = String

enum CellKind derives ReadWriter, CanEqual:
  case Code, Text

final case class Cell(id: CellId, kind: CellKind, source: String) derives ReadWriter

/** Position of a cell when rendered in the node-graph layout. */
final case class NodePos(id: CellId, x: Double, y: Double) derives ReadWriter

/** A recorded dependency: `from` reads bindings defined by `to`. */
final case class DagEdge(from: CellId, to: CellId) derives ReadWriter

/** Layout data is orthogonal to content: the same cells can be presented as a
  * linear notebook or as nodes on a canvas.
  */
final case class Layouts(notebook: Vector[CellId], graph: Vector[NodePos]) derives ReadWriter

/** The full persistent state of a workspace, including the recorded dependency
  * DAG so that cached outputs can be validated without re-evaluation.
  */
final case class Workspace(
    name: String,
    cells: Vector[Cell],
    edges: Vector[DagEdge],
    layouts: Layouts
) derives ReadWriter:

  def cell(id: CellId): Option[Cell] = cells.find(_.id == id)

  def updateCell(id: CellId, source: String): Workspace =
    copy(cells = cells.map(c => if c.id == id then c.copy(source = source) else c))

  /** Insert `cell` after the given cell, or at the top when `after` is None.
    * (An `after` id that no longer exists appends at the end.)
    */
  def addCell(cell: Cell, after: Option[CellId]): Workspace =
    val idx = after match
      case None    => 0
      case Some(a) => cells.indexWhere(_.id == a) match
        case -1 => cells.length
        case i  => i + 1
    val (before, rest) = cells.splitAt(idx)
    val notebook0 = layouts.notebook.filterNot(_ == cell.id)
    val nIdx = after match
      case None    => 0
      case Some(a) => notebook0.indexWhere(_ == a) match
        case -1 => notebook0.length
        case i  => i + 1
    val (nb, nr) = notebook0.splitAt(nIdx)
    copy(
      cells = (before :+ cell) ++ rest,
      layouts = layouts.copy(
        notebook = (nb :+ cell.id) ++ nr,
        graph = layouts.graph :+ NodePos(cell.id, 40.0 + 60.0 * cells.length, 40.0 + 80.0 * cells.length)
      )
    )

  def removeCell(id: CellId): Workspace =
    copy(
      cells = cells.filterNot(_.id == id),
      edges = edges.filterNot(e => e.from == id || e.to == id),
      layouts = Layouts(
        notebook = layouts.notebook.filterNot(_ == id),
        graph = layouts.graph.filterNot(_.id == id)
      )
    )

  def withEdges(newEdges: Vector[DagEdge]): Workspace = copy(edges = newEdges)

  def dag: Dag = Dag.fromEdges(edges)

  /** Next unused id of the form `c<n>`. */
  def freshId: CellId =
    val used = cells.map(_.id).toSet
    Iterator.from(cells.length + 1).map(n => s"c$n").dropWhile(used).next()

object Workspace:
  def empty(name: String): Workspace =
    Workspace(name, Vector.empty, Vector.empty, Layouts(Vector.empty, Vector.empty))
