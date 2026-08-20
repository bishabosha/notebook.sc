package notebook.core

import scalanotation.ReadWriter

/** Stable identifier of a cell within a workspace. */
type CellId = String

enum CellKind derives ReadWriter, CanEqual:
  case Code, Text

/** A widget declared by a cell: `name` is the binding the managed cell
  * exports, `spec` the control that edits it. The declaring cell never sees
  * the value — it materializes downstream in the managed cell, which is what
  * keeps the graph acyclic and the declarer off the drag path.
  */
final case class Widget(name: String, spec: WidgetSpec) derives ReadWriter

enum WidgetSpec derives ReadWriter, CanEqual:
  case Select(options: Vector[String], default: String)
  case TextInput(default: String)
  case IntSlider(min: Int, max: Int, step: Int, default: Int)
  /** Value is a click counter: each press bumps it, cascading dependents —
    * the "apply on click" gate for deliberate side effects.
    */
  case Button(label: String)

object WidgetSpec:

  def defaultValue(spec: WidgetSpec): String = spec match
    case Select(_, default)          => default
    case TextInput(default)          => default
    case IntSlider(_, _, _, default) => default.toString
    case Button(_)                   => "0"

  def validate(spec: WidgetSpec, value: String): Boolean = spec match
    case Select(options, _) => options.contains(value)
    case TextInput(_)       => true
    case IntSlider(min, max, _, _) =>
      value.toIntOption.exists(v => v >= min && v <= max)
    case Button(_) => value.toIntOption.isDefined

  /** The managed cell's whole source: one literal binding. The value lives in
    * the source itself, so hashing, staleness, caching, serialization, and the
    * inspector treat a widget change exactly like an ordinary edit.
    */
  def sourceFor(name: String, spec: WidgetSpec, value: String): String = spec match
    case Select(_, _) | TextInput(_) => s"val $name: String = \"${escape(value)}\""
    case IntSlider(_, _, _, _) | Button(_) =>
      s"val $name: Int = ${value.toIntOption.getOrElse(0)}"

  /** Read the current value back out of a managed cell's source (the inverse
    * of [[sourceFor]]; None when the source was edited out of shape).
    */
  def parseValue(name: String, spec: WidgetSpec, source: String): Option[String] = spec match
    case Select(_, _) | TextInput(_) =>
      val prefix = s"val $name: String = \""
      val trimmed = source.trim
      if trimmed.startsWith(prefix) && trimmed.endsWith("\"") then
        Some(unescape(trimmed.drop(prefix.length).dropRight(1)))
      else None
    case IntSlider(_, _, _, _) | Button(_) =>
      val prefix = s"val $name: Int = "
      val trimmed = source.trim
      if trimmed.startsWith(prefix) then trimmed.drop(prefix.length).toIntOption.map(_.toString)
      else None

  private def escape(s: String): String =
    val sb = StringBuilder()
    s.foreach {
      case '\\'          => sb ++= "\\\\"
      case '"'           => sb ++= "\\\""
      case '\n'          => sb ++= "\\n"
      case '\r'          => sb ++= "\\r"
      case '\t'          => sb ++= "\\t"
      case c if c < ' '  => sb ++= f"\\u${c.toInt}%04x"
      case c             => sb += c
    }
    sb.result()

  private def unescape(s: String): String =
    val sb = StringBuilder()
    var i = 0
    while i < s.length do
      if s(i) == '\\' && i + 1 < s.length then
        s(i + 1) match
          case '\\' => sb += '\\'; i += 2
          case '"'  => sb += '"'; i += 2
          case 'n'  => sb += '\n'; i += 2
          case 'r'  => sb += '\r'; i += 2
          case 't'  => sb += '\t'; i += 2
          case 'u' if i + 5 < s.length + 1 && i + 6 <= s.length =>
            sb += Integer.parseInt(s.substring(i + 2, i + 6), 16).toChar
            i += 6
          case other => sb += other; i += 2
      else
        sb += s(i)
        i += 1
    sb.result()

final case class Cell(
    id: CellId,
    kind: CellKind,
    source: String,
    /** set on system-managed cells: the cell whose evaluation materialized
      * this one (lifecycle-bound; not user-editable in the UI)
      */
    managedBy: Option[CellId] = None,
    /** the widget this managed cell renders; it exports `widget.name` */
    widget: Option[Widget] = None,
    /** owner's content hash when this widget was last registered — answers
      * "is this registration still trustworthy?" at load time
      */
    registeredUnder: Option[String] = None
) derives ReadWriter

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

  /** Replace a cell wholesale (source and metadata) — used by widget
    * reconciliation, which owns managed cells' specs and hashes.
    */
  def replaceCell(updated: Cell): Workspace =
    copy(cells = cells.map(c => if c.id == updated.id then updated else c))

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
