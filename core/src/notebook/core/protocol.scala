package notebook.core

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

enum CellStatus derives CanEqual:
  case Idle, Running, Ok, Error, Stale, Cached

final case class BindingInfo(name: String, tpe: String, display: DisplayValue)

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
    defines: Vector[String] = Vector.empty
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

final case class PingResponse(kernelAlive: Boolean)

/** Coursier-backed dependency coordinate completion for `//> using dep`.
  * `input` is the partial coordinate; `from` is the index within it that the
  * completions replace.
  */
final case class DepCompleteRequest(input: String)
final case class DepCompleteResponse(from: Int, completions: Vector[String])

/** On-demand slice of an evaluated binding's live value ("show all rows"). */
final case class SliceRequest(id: CellId, binding: String, offset: Int, count: Int)
final case class SliceResponse(rows: Vector[Vector[String]], items: Vector[DisplayValue], total: Int)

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
  given Schema[Cell] = Schema.derived
  given Schema[NodePos] = Schema.derived
  given Schema[DagEdge] = Schema.derived
  given Schema[Layouts] = Schema.derived
  given Schema[Workspace] = Schema.derived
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
