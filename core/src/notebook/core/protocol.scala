package notebook.core

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

enum CellStatus derives CanEqual:
  case Idle, Running, Ok, Error, Stale, Cached

/** A binding's type, structured for display: `short` is a one-line summary
  * (refinement bodies collapsed, length-capped) for the variable pills;
  * `full` is the complete type, ANSI-free and indented, shown in the
  * inspector.
  */
final case class TypeInfo(short: String, full: String, tree: TypeTree = TypeTree.empty)

object TypeInfo:
  private val MaxShort = 60
  private val ansi = "\u001b\\[[0-9;]*m".r

  val empty: TypeInfo = TypeInfo("", "")

  def of(raw: String): TypeInfo =
    // the compiler's printer wraps long types itself; normalize to one line
    // before applying our own structure-aware formatting
    val cleaned = ansi.replaceAllIn(raw, "").replaceAll("\\s+", " ").trim
    TypeInfo(shorten(cleaned), indent(cleaned))

  /** Collapse `{ ... }` refinement bodies and cap the length. */
  private def shorten(t: String): String =
    val sb = StringBuilder()
    var depth = 0
    for c <- t do
      c match
        case '{' =>
          if depth == 0 then sb ++= "{…}"
          depth += 1
        case '}' => depth = math.max(0, depth - 1)
        case other => if depth == 0 then sb += other
    val collapsed = sb.result().trim
    if collapsed.length <= MaxShort then collapsed
    else collapsed.take(MaxShort - 1) + "…"

  /** Break and indent at braces and refinement separators. */
  private def indent(t: String): String =
    if !t.exists(c => c == '{' || c == ';') then t
    else
      val sb = StringBuilder()
      var depth = 0
      var i = 0
      def newline(): Unit =
        sb += '\n'
        sb ++= "  " * depth
      while i < t.length do
        t(i) match
          case '{' =>
            depth += 1
            sb += '{'
            newline()
            while i + 1 < t.length && t(i + 1) == ' ' do i += 1
          case '}' =>
            depth = math.max(0, depth - 1)
            newline()
            sb += '}'
          case ';' =>
            newline()
            while i + 1 < t.length && t(i + 1) == ' ' do i += 1
          case c => sb += c
        i += 1
      sb.result()

final case class BindingInfo(name: String, tpe: TypeInfo, display: DisplayValue)

/** The evaluation state of one cell, as shown in the UI and cached on disk. */
final case class CellState(
    id: CellId,
    status: CellStatus,
    hash: String,
    display: Option[DisplayValue],
    bindings: Vector[BindingInfo],
    stdout: String,
    error: Option[String],
    durationMs: Long,
    /** non-value definitions the cell exports (classes, defs, givens, ...) */
    defines: Vector[String] = Vector.empty,
    /** declared type of the trailing-expression result */
    resultType: Option[TypeInfo] = None,
    /** server-side timing breakdown of `durationMs` (RPC latency excluded):
      * compile phase and execution phase, in milliseconds
      */
    compileMs: Long = 0L,
    execMs: Long = 0L,
    /** non-fatal findings (e.g. cross-cell `var` writes the DAG cannot see) */
    warnings: Vector[String] = Vector.empty
)

object CellState:
  def idle(id: CellId, hash: String): CellState =
    CellState(id, CellStatus.Idle, hash, None, Vector.empty, "", None, 0L)

final case class WorkspaceView(workspace: Workspace, states: Vector[CellState])

final case class UpdateCellRequest(id: CellId, source: String)
final case class AddCellRequest(after: Option[CellId], kind: CellKind)
final case class RemoveCellRequest(id: CellId)
final case class MoveNodeRequest(id: CellId, x: Double, y: Double)

final case class CellSource(id: CellId, source: String)

/** Run a cell. `sources` carries the client's current (possibly unsaved)
  * editor contents; the server applies them atomically before evaluating, so
  * a run can never race ahead of the edits it is meant to include.
  */
final case class RunRequest(id: CellId, sources: Vector[CellSource] = Vector.empty)

/** Result of one run: every cell that was (re-)evaluated because of the DAG. */
final case class RunResponse(states: Vector[CellState], edges: Vector[DagEdge])

final case class CompletionRequest(id: CellId, source: String, offset: Int)
/** `insert` is the text to insert; `label` may carry the full signature. */
final case class CompletionItem(label: String, insert: String, detail: String, kind: String)
final case class CompletionResponse(items: Vector[CompletionItem])

final case class HoverRequest(id: CellId, source: String, offset: Int)
final case class HoverResponse(content: Option[String])

final case class DiagnosticsRequest(id: CellId, source: String)
/** Character offsets into the cell source. */
final case class Diag(from: Int, to: Int, severity: String, message: String)
final case class DiagnosticsResponse(items: Vector[Diag])

final case class SaveResponse(path: String, cachedOutputs: Int)

/** `serverStartMs` identifies the server instance: when it changes mid-session
  * the server was restarted, and an open tab may be running a stale UI bundle
  * — the UI prompts a reload instead of silently reconnecting.
  */
final case class PingResponse(kernelAlive: Boolean, serverStartMs: Long = 0L)

/** Coursier-backed dependency coordinate completion for `//> using dep`.
  * `input` is the partial coordinate; `from` is the index within it that the
  * completions replace.
  */
final case class DepCompleteRequest(input: String)
final case class DepCompleteResponse(from: Int, completions: Vector[String])

/** On-demand slice of an evaluated binding's live value ("show all rows"). */
final case class SliceRequest(id: CellId, binding: String, offset: Int, count: Int)
final case class SliceResponse(rows: Vector[Vector[String]], items: Vector[DisplayValue], total: Int)

/** Interrupt the running evaluation of a cell. `delivered` reports whether a
  * live kernel received the interrupt — code that ignores interruption keeps
  * running, in which case restarting the kernel is the remaining escalation.
  */
final case class CancelRequest(id: CellId)
final case class CancelResponse(delivered: Boolean)

/** Server-push events, streamed to every client over the `/api/events`
  * WebSocket. The request/response API stays authoritative — these exist so
  * progress (running markers, stdout, per-cell results during a cascade) is
  * visible while a run is still in flight.
  */
enum WsEvent:
  case CellStarted(id: CellId)
  /** A piece of a running cell's stdout, forwarded as soon as it is printed. */
  case CellStdout(id: CellId, chunk: String)
  /** A cell reached a new evaluation state (finished, failed, went stale). */
  case CellUpdated(state: CellState)
  /** A cell's source was rewritten server-side (widget value set, spec-change
    * reset). Clients fold it into their workspace copy — without this, controls
    * that render the value parsed from the source freeze on the stale text.
    */
  case CellSourceChanged(id: CellId, source: String)
  /** The kernel was restarted: all session bindings are gone. */
  case KernelRestarted
  /** The set of cells changed server-side — cells added, removed, reordered
    * or rewritten because the workspace file was edited outside the notebook
    * (or re-read after a save). Clients re-fetch the workspace; `message` is
    * shown to the user when non-empty.
    */
  case WorkspaceChanged(message: String)

/** Client→server commands over the events WebSocket. This lane exists because
  * urgent requests must never wait behind the work they interrupt: a browser
  * may queue a cancel POST on the same HTTP connection as the in-flight run,
  * where it is only processed once the run completes — the socket cannot be
  * blocked that way.
  */
enum WsCommand:
  case CancelCell(id: CellId)
  case RestartKernel
  /** Set a widget's value: `id` is the managed cell, `value` the encoded new
    * value. Rides the socket so drags never queue behind the cascades they
    * trigger; the resulting re-runs stream back as ordinary cell events.
    */
  case SetWidget(id: CellId, value: String)

/** HTTP twin of [[WsCommand.SetWidget]] — for API scripting and as the UI's
  * fallback when the socket is down.
  */
final case class SetWidgetRequest(id: CellId, value: String)

object Protocol:
  private inline def config = CodecMakerConfig.withAllowRecursiveTypes(true)

  given workspaceViewCodec: JsonValueCodec[WorkspaceView] = JsonCodecMaker.make(config)
  given cellStateCodec: JsonValueCodec[CellState] = JsonCodecMaker.make(config)
  given updateCellCodec: JsonValueCodec[UpdateCellRequest] = JsonCodecMaker.make(config)
  given addCellCodec: JsonValueCodec[AddCellRequest] = JsonCodecMaker.make(config)
  given removeCellCodec: JsonValueCodec[RemoveCellRequest] = JsonCodecMaker.make(config)
  given moveNodeCodec: JsonValueCodec[MoveNodeRequest] = JsonCodecMaker.make(config)
  given runRequestCodec: JsonValueCodec[RunRequest] = JsonCodecMaker.make(config)
  given runResponseCodec: JsonValueCodec[RunResponse] = JsonCodecMaker.make(config)
  given completionRequestCodec: JsonValueCodec[CompletionRequest] = JsonCodecMaker.make(config)
  given completionResponseCodec: JsonValueCodec[CompletionResponse] = JsonCodecMaker.make(config)
  given hoverRequestCodec: JsonValueCodec[HoverRequest] = JsonCodecMaker.make(config)
  given hoverResponseCodec: JsonValueCodec[HoverResponse] = JsonCodecMaker.make(config)
  given diagnosticsRequestCodec: JsonValueCodec[DiagnosticsRequest] = JsonCodecMaker.make(config)
  given diagnosticsResponseCodec: JsonValueCodec[DiagnosticsResponse] = JsonCodecMaker.make(config)
  given saveResponseCodec: JsonValueCodec[SaveResponse] = JsonCodecMaker.make(config)
  given pingResponseCodec: JsonValueCodec[PingResponse] = JsonCodecMaker.make(config)
  given depCompleteRequestCodec: JsonValueCodec[DepCompleteRequest] = JsonCodecMaker.make(config)
  given depCompleteResponseCodec: JsonValueCodec[DepCompleteResponse] = JsonCodecMaker.make(config)
  given sliceRequestCodec: JsonValueCodec[SliceRequest] = JsonCodecMaker.make(config)
  given sliceResponseCodec: JsonValueCodec[SliceResponse] = JsonCodecMaker.make(config)
  given cancelRequestCodec: JsonValueCodec[CancelRequest] = JsonCodecMaker.make(config)
  given cancelResponseCodec: JsonValueCodec[CancelResponse] = JsonCodecMaker.make(config)
  given wsEventCodec: JsonValueCodec[WsEvent] = JsonCodecMaker.make(config)
  given wsCommandCodec: JsonValueCodec[WsCommand] = JsonCodecMaker.make(config)
  given setWidgetRequestCodec: JsonValueCodec[SetWidgetRequest] = JsonCodecMaker.make(config)

/** Typed HTTP API shared by the server (interpreter) and any client. */
object Api:
  import sttp.tapir.*
  import sttp.tapir.json.jsoniter.*
  import Protocol.given

  // Schemas are for documentation only at this stage; the recursive display
  // tree gets an opaque schema to keep derivation simple.
  given Schema[DisplayValue] = Schema.any
  given Schema[CellKind] = Schema.derivedEnumeration.defaultStringBased
  given Schema[CellStatus] = Schema.derivedEnumeration.defaultStringBased
  given Schema[WidgetSpec] = Schema.any
  given Schema[Widget] = Schema.derived
  given Schema[Cell] = Schema.derived
  given Schema[NodePos] = Schema.derived
  given Schema[DagEdge] = Schema.derived
  given Schema[Layouts] = Schema.derived
  given Schema[Workspace] = Schema.derived
  given Schema[TypeTree] = Schema.any
  given Schema[TypeInfo] = Schema.derived
  given Schema[BindingInfo] = Schema.derived
  given Schema[CellState] = Schema.derived
  given Schema[WorkspaceView] = Schema.derived
  given Schema[UpdateCellRequest] = Schema.derived
  given Schema[AddCellRequest] = Schema.derived
  given Schema[RemoveCellRequest] = Schema.derived
  given Schema[MoveNodeRequest] = Schema.derived
  given Schema[CellSource] = Schema.derived
  given Schema[RunRequest] = Schema.derived
  given Schema[RunResponse] = Schema.derived
  given Schema[CompletionRequest] = Schema.derived
  given Schema[CompletionItem] = Schema.derived
  given Schema[CompletionResponse] = Schema.derived
  given Schema[HoverRequest] = Schema.derived
  given Schema[HoverResponse] = Schema.derived
  given Schema[DiagnosticsRequest] = Schema.derived
  given Schema[Diag] = Schema.derived
  given Schema[DiagnosticsResponse] = Schema.derived
  given Schema[SaveResponse] = Schema.derived
  given Schema[PingResponse] = Schema.derived
  given Schema[DepCompleteRequest] = Schema.derived
  given Schema[DepCompleteResponse] = Schema.derived
  given Schema[SliceRequest] = Schema.derived
  given Schema[SliceResponse] = Schema.derived
  given Schema[CancelRequest] = Schema.derived
  given Schema[CancelResponse] = Schema.derived

  private val base = endpoint.errorOut(stringBody).in("api")

  val workspace: PublicEndpoint[Unit, String, WorkspaceView, Any] =
    base.get.in("workspace").out(jsonBody[WorkspaceView])

  val updateCell: PublicEndpoint[UpdateCellRequest, String, WorkspaceView, Any] =
    base.post.in("cell" / "update").in(jsonBody[UpdateCellRequest]).out(jsonBody[WorkspaceView])

  val addCell: PublicEndpoint[AddCellRequest, String, WorkspaceView, Any] =
    base.post.in("cell" / "add").in(jsonBody[AddCellRequest]).out(jsonBody[WorkspaceView])

  val removeCell: PublicEndpoint[RemoveCellRequest, String, WorkspaceView, Any] =
    base.post.in("cell" / "remove").in(jsonBody[RemoveCellRequest]).out(jsonBody[WorkspaceView])

  val moveNode: PublicEndpoint[MoveNodeRequest, String, WorkspaceView, Any] =
    base.post.in("cell" / "move").in(jsonBody[MoveNodeRequest]).out(jsonBody[WorkspaceView])

  val run: PublicEndpoint[RunRequest, String, RunResponse, Any] =
    base.post.in("run").in(jsonBody[RunRequest]).out(jsonBody[RunResponse])

  val complete: PublicEndpoint[CompletionRequest, String, CompletionResponse, Any] =
    base.post.in("complete").in(jsonBody[CompletionRequest]).out(jsonBody[CompletionResponse])

  val hover: PublicEndpoint[HoverRequest, String, HoverResponse, Any] =
    base.post.in("hover").in(jsonBody[HoverRequest]).out(jsonBody[HoverResponse])

  val diagnostics: PublicEndpoint[DiagnosticsRequest, String, DiagnosticsResponse, Any] =
    base.post.in("diagnostics").in(jsonBody[DiagnosticsRequest]).out(jsonBody[DiagnosticsResponse])

  val save: PublicEndpoint[Unit, String, SaveResponse, Any] =
    base.post.in("save").out(jsonBody[SaveResponse])

  val ping: PublicEndpoint[Unit, String, PingResponse, Any] =
    base.get.in("ping").out(jsonBody[PingResponse])

  val completeDep: PublicEndpoint[DepCompleteRequest, String, DepCompleteResponse, Any] =
    base.post.in("complete-dep").in(jsonBody[DepCompleteRequest]).out(jsonBody[DepCompleteResponse])

  val slice: PublicEndpoint[SliceRequest, String, SliceResponse, Any] =
    base.post.in("slice").in(jsonBody[SliceRequest]).out(jsonBody[SliceResponse])

  val cancel: PublicEndpoint[CancelRequest, String, CancelResponse, Any] =
    base.post.in("cancel").in(jsonBody[CancelRequest]).out(jsonBody[CancelResponse])

  val restartKernel: PublicEndpoint[Unit, String, WorkspaceView, Any] =
    base.post.in("kernel" / "restart").out(jsonBody[WorkspaceView])

  given Schema[SetWidgetRequest] = Schema.derived

  val setWidget: PublicEndpoint[SetWidgetRequest, String, RunResponse, Any] =
    base.post.in("widget" / "set").in(jsonBody[SetWidgetRequest]).out(jsonBody[RunResponse])
