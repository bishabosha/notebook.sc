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

/** One field of a [[WidgetSpec.Form]]: a scalar control and the tuple label
  * it binds. Deliberately its own flat enum rather than a nested
  * [[WidgetSpec]] — scalar-only by construction.
  */
final case class FormField(name: String, spec: FieldSpec) derives ReadWriter

enum FieldSpec derives ReadWriter, CanEqual:
  case Select(options: Vector[String], default: String)
  case TextInput(default: String)
  case IntSlider(min: Int, max: Int, step: Int, default: Int)

object FieldSpec:
  /** The equivalent standalone widget spec — form logic reuses the scalar
    * default/validate/literal handling through this.
    */
  def widen(f: FieldSpec): WidgetSpec = f match
    case Select(options, default)          => WidgetSpec.Select(options, default)
    case TextInput(default)                => WidgetSpec.TextInput(default)
    case IntSlider(min, max, step, default) => WidgetSpec.IntSlider(min, max, step, default)

enum WidgetSpec derives ReadWriter, CanEqual:
  case Select(options: Vector[String], default: String)
  case TextInput(default: String)
  case IntSlider(min: Int, max: Int, step: Int, default: Int)
  /** Value is a click counter: each press bumps it, cascading dependents —
    * the "apply on click" gate for deliberate side effects.
    */
  case Button(label: String)
  /** A group of scalar fields submitted atomically as one named-tuple value:
    * edits are local to the control, only submit sends a change, so
    * dependents re-run exactly once per submission with a consistent
    * snapshot. Fields are [[FieldSpec]]s — scalar by construction, so forms
    * cannot nest (and codec derivation stays non-recursive, which jsoniter's
    * macro cannot handle on Scala 3.8).
    */
  case Form(fields: Vector[FormField])
  /** An in-memory reactive variable (`Vars.reactive`): the managed cell reads
    * the kernel store, so there is no value in the source and the cell (plus
    * its dependents) is never output-cached. `tpe` is the declared Scala
    * type, spliced into the generated source.
    */
  case ReactiveVar(tpe: String)
  /** A plugin-rendered control (TODO §8, tier 0+2): `kind` is
    * `"<pluginId>/<name>"` (see [[Plugins]]), `config` the JSON the plugin
    * mounts with, `tpe` the macro-captured Scala type of the value, and
    * `default` its initial JSON. The value is JSON carried IN the managed
    * cell's source (decoded by the codec in scope there), so the managed-cell
    * machinery — SetWidget, coalescing, hashing, caching — applies unchanged.
    */
  case Custom(kind: String, config: String, tpe: String, default: String)

object WidgetSpec:

  def defaultValue(spec: WidgetSpec): String = spec match
    case Select(_, default)          => default
    case TextInput(default)          => default
    case IntSlider(_, _, _, default) => default.toString
    case Button(_)                   => "0"
    case Form(fields)                =>
      encodeFields(fields.map(f => f.name -> defaultValue(FieldSpec.widen(f.spec))))
    case ReactiveVar(_) => ""
    case Custom(_, _, _, default) => default

  def validate(spec: WidgetSpec, value: String): Boolean = spec match
    case Select(options, _) => options.contains(value)
    case TextInput(_)       => true
    case IntSlider(min, max, _, _) =>
      value.toIntOption.exists(v => v >= min && v <= max)
    case Button(_)    => value.toIntOption.isDefined
    case Form(fields) =>
      val got = decodeFields(value)
      fields.forall(f => got.get(f.name).exists(validate(FieldSpec.widen(f.spec), _)))
        && got.keySet == fields.map(_.name).toSet
    case ReactiveVar(_) => false // set from kernel code (Vars.set), never the UI
    // shape is the plugin's (and the codec's) business; the host only
    // guarantees well-formed JSON reaches the source
    case Custom(_, _, _, _) => value.length <= MaxCustomValue && Plugins.isJson(value)

  /** The managed cell's whole source: one literal binding. The value lives in
    * the source itself, so hashing, staleness, caching, serialization, and the
    * inspector treat a widget change exactly like an ordinary edit. (The one
    * exception is ReactiveVar, whose value deliberately lives in kernel
    * memory: its source is a store read and it opts out of output caching.)
    */
  def sourceFor(name: String, spec: WidgetSpec, value: String, cellId: String = ""): String =
    spec match
      case Select(_, _) | TextInput(_) => s"val $name: String = ${literal(spec, value)}"
      case IntSlider(_, _, _, _) | Button(_) =>
        s"val $name: Int = ${literal(spec, value)}"
      case Form(fields) =>
        val got = decodeFields(value)
        val specs = fields.map(f => f.name -> FieldSpec.widen(f.spec))
        val tpe = specs.map((n, sp) => s"$n: ${scalarType(sp)}").mkString("(", ", ", ")")
        val rhs = specs
          .map((n, sp) => s"$n = ${literal(sp, got.getOrElse(n, defaultValue(sp)))}")
          .mkString("(", ", ", ")")
        s"val $name: $tpe = $rhs"
      case ReactiveVar(tpe) =>
        s"val $name: $tpe = notebook.kernel.Vars.get[$tpe](\"$name\")"
      case Custom(_, _, tpe, _) =>
        s"val $name: $tpe = $CustomDecoder[$tpe](\"${escape(value)}\")"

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
    case Form(fields) =>
      // our own deterministic shape: `val n: (a: T, ...) = (a = lit, ...)` —
      // the type section contains no strings, so the first ` = (` after it
      // starts the value tuple
      val trimmed = source.trim
      val marker = ") = ("
      val at = trimmed.indexOf(marker)
      if !trimmed.startsWith(s"val $name: (") || at < 0 || !trimmed.endsWith(")") then None
      else
        val body = trimmed.substring(at + marker.length, trimmed.length - 1)
        parseFieldLiterals(body).map { got =>
          encodeFields(
            fields.map(f => f.name -> got.getOrElse(f.name, defaultValue(FieldSpec.widen(f.spec))))
          )
        }
    case ReactiveVar(_) => None
    case Custom(_, _, tpe, _) =>
      // our own shape: `val n: T = <decoder>[T]("<escaped json>")`
      val prefix = s"val $name: $tpe = $CustomDecoder[$tpe](\""
      val trimmed = source.trim
      if trimmed.startsWith(prefix) && trimmed.endsWith("\")") then
        Some(unescape(trimmed.substring(prefix.length, trimmed.length - 2)))
      else None

  /** Size cap on a custom widget's JSON value: it lives in a cell source. */
  val MaxCustomValue = 64 * 1024

  /** The kernel function a custom widget's managed source decodes through. */
  private val CustomDecoder = "notebook.kernel.Widgets.fromJson"

  private def scalarType(spec: WidgetSpec): String = spec match
    case Select(_, _) | TextInput(_)       => "String"
    case IntSlider(_, _, _, _) | Button(_) => "Int"
    case Form(_) | ReactiveVar(_) | Custom(_, _, _, _) => "Nothing" // rejected at declaration

  private def literal(spec: WidgetSpec, value: String): String = spec match
    case Select(_, _) | TextInput(_)       => s"\"${escape(value)}\""
    case IntSlider(_, _, _, _) | Button(_) => value.toIntOption.getOrElse(0).toString
    case Form(_) | ReactiveVar(_) | Custom(_, _, _, _) => "???"

  /** Wire/composite encoding of a form's fields: one `name=value` line per
    * field, values escaping backslash and newline. Deterministic (field
    * declaration order) so equal values encode equally.
    */
  def encodeFields(fields: Seq[(String, String)]): String =
    fields
      .map((n, v) => s"$n=${v.replace("\\", "\\\\").replace("\n", "\\n")}")
      .mkString("\n")

  def decodeFields(encoded: String): Map[String, String] =
    if encoded.isEmpty then Map.empty
    else
      encoded
        .split("\n", -1)
        .toSeq
        .flatMap { line =>
          line.indexOf('=') match
            case -1 => None
            case i  =>
              val raw = line.substring(i + 1)
              val sb = StringBuilder()
              var j = 0
              while j < raw.length do
                if raw(j) == '\\' && j + 1 < raw.length then
                  raw(j + 1) match
                    case 'n'   => sb += '\n'; j += 2
                    case '\\'  => sb += '\\'; j += 2
                    case other => sb += other; j += 2
                else
                  sb += raw(j)
                  j += 1
              Some(line.substring(0, i) -> sb.result())
        }
        .toMap

  /** Parse `a = "x", b = 3` (the tuple-literal body [[sourceFor]] emits) into
    * field values; None if anything is out of shape.
    */
  private def parseFieldLiterals(body: String): Option[Map[String, String]] =
    val out = Map.newBuilder[String, String]
    var i = 0
    def skipSpace(): Unit = while i < body.length && body(i) == ' ' do i += 1
    var ok = true
    while ok && i < body.length do
      skipSpace()
      val eq = body.indexOf(" = ", i)
      if eq < 0 then ok = false
      else
        val fname = body.substring(i, eq).trim
        i = eq + 3
        if i < body.length && body(i) == '"' then
          // string literal: scan to the closing unescaped quote
          i += 1
          val sb = StringBuilder()
          var closed = false
          while !closed && i < body.length do
            body(i) match
              case '\\' if i + 1 < body.length =>
                sb += body(i); sb += body(i + 1); i += 2
              case '"' => closed = true; i += 1
              case c   => sb += c; i += 1
          if !closed then ok = false
          else out += fname -> unescape(sb.result())
        else
          val end = body.indexOf(',', i) match
            case -1 => body.length
            case c  => c
          body.substring(i, end).trim.toIntOption match
            case Some(n) => out += fname -> n.toString
            case None    => ok = false
          i = end
        skipSpace()
        if i < body.length then
          if body(i) == ',' then i += 1 else ok = false
    if ok then Some(out.result()) else None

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
