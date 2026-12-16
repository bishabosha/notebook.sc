package notebook.server

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.util.control.NonFatal

import scalanotation.{ReadWriter, Readers, Writers}
import steps.result.Result

import notebook.core.{CellId, DagEdge, WidgetSpec}

/** The companion file of a notebook: its VOLATILE state, as one SON
  * expression in `<file>.state`.
  *
  * Decided 2026-12-01 (TODO.md, "Where the current widget value lives" and
  * "Everything is a reactive var"): what interaction changes is never written
  * into the notebook's source. It lives here, and is flushed only on save:
  *
  *  - `widgets` — unused (it held widget values before widgets were vars);
  *  - `vars`    — each serializable reactive var's value, as SON text;
  *  - `reads`   — which vars each cell read the last time it ran. A cell's
  *    cached output is keyed by the values of the vars it read, so a new
  *    session must know its read set BEFORE running it to find that output;
  *  - `edges`   — a worksheet script's dependency edges as last evaluated
  *    (a SON notebook stores them in the workspace itself). Without them a
  *    reopened worksheet has only parse-level edges and its cached outputs
  *    would be looked up under different hashes.
  *
  * The name deliberately does not end in `.sc`/`.scala` — scala-cli would
  * compile it.
  */
object WorksheetState:
  val Suffix = ".state"

  final case class WidgetValue(name: String, value: String) derives ReadWriter
  final case class VarValue(name: String, son: String) derives ReadWriter
  final case class CellReads(cell: CellId, vars: Vector[String]) derives ReadWriter
  /** A declared var as last known: its cell, control and shown value — so a
    * reopened notebook draws its controls before anything has run.
    */
  final case class ControlEntry(
      name: String,
      cell: CellId,
      control: Option[WidgetSpec],
      watch: Option[String],
      wire: String
  ) derives ReadWriter

  final case class State(
      widgets: Vector[WidgetValue] = Vector.empty,
      vars: Vector[VarValue] = Vector.empty,
      reads: Vector[CellReads] = Vector.empty,
      edges: Vector[DagEdge] = Vector.empty,
      controls: Vector[ControlEntry] = Vector.empty
  ) derives ReadWriter:
    def isEmpty: Boolean =
      widgets.isEmpty && vars.isEmpty && reads.isEmpty && edges.isEmpty && controls.isEmpty
    def widgetValues: Map[String, String] = widgets.map(w => w.name -> w.value).toMap
    def varValues: Map[String, String] = vars.map(v => v.name -> v.son).toMap
    def readsByCell: Map[CellId, Set[String]] = reads.map(r => r.cell -> r.vars.toSet).toMap

  // earlier shapes of the file: scon requires every field
  private final case class WidgetsOnly(widgets: Vector[WidgetValue]) derives ReadWriter
  private final case class BeforeControls(
      widgets: Vector[WidgetValue],
      vars: Vector[VarValue],
      reads: Vector[CellReads],
      edges: Vector[DagEdge]
  ) derives ReadWriter

  def pathFor(notebook: Path): Path =
    notebook.resolveSibling(notebook.getFileName.toString + Suffix)

  def render(state: State): String = Writers.writePretty(state)

  def parse(text: String): Either[String, State] =
    Readers.readAs[State](text) match
      case Result.Ok(state) => Right(state)
      case Result.Err(err) =>
        Readers.readAs[BeforeControls](text) match
          case Result.Ok(old) => Right(State(old.widgets, old.vars, old.reads, old.edges))
          case Result.Err(_) =>
            Readers.readAs[WidgetsOnly](text) match
              case Result.Ok(old) => Right(State(widgets = old.widgets))
              case Result.Err(_)  => Left(err.format)

  /** Empty when there is no companion file or it cannot be read (the
    * notebook then simply opens on its defaults).
    */
  def read(notebook: Path): State =
    val file = pathFor(notebook)
    if !Files.isRegularFile(file) then State()
    else
      try
        parse(Files.readString(file, StandardCharsets.UTF_8)) match
          case Right(state) => state
          case Left(err) =>
            System.err.println(s"[server] ignoring unreadable $file: $err")
            State()
      catch
        case NonFatal(e) =>
          System.err.println(s"[server] ignoring unreadable $file: $e")
          State()

  def write(notebook: Path, state: State): Unit =
    Files.writeString(pathFor(notebook), render(state) + "\n", StandardCharsets.UTF_8)
