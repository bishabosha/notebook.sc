package notebook.ui

import scala.concurrent.Future
import scala.scalajs.js
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonValueCodec, readFromString, writeToString}
import org.scalajs.dom

import notebook.core.*
import notebook.core.Protocol.given

object ApiClient:

  /** All state-mutating requests go through a FIFO chain: each is sent only
    * after the previous one's response arrived. Without this, concurrent
    * mutations (e.g. an editor blur-push racing a run) can be processed by
    * the server in a different order than they were issued — the server's
    * lock is unfair — letting a pre-run "stale" snapshot overwrite the run's
    * fresh result in the UI. Read-only calls (completions, hover,
    * diagnostics) stay parallel.
    */
  private var chain: Future[Any] = Future.successful(())
  private def enqueue[T](f: () => Future[T]): Future[T] =
    val next = chain.flatMap(_ => f())
    chain = next.recover { case _ => () }
    next

  def workspace(): Future[WorkspaceView] = get[WorkspaceView]("/api/workspace")
  def ping(): Future[PingResponse] = get[PingResponse]("/api/ping") // deliberately unqueued
  def completeDep(input: String): Future[DepCompleteResponse] =
    post[DepCompleteRequest, DepCompleteResponse]("/api/complete-dep", DepCompleteRequest(input))
  def slice(id: CellId, binding: String, offset: Int, count: Int): Future[SliceResponse] =
    post[SliceRequest, SliceResponse]("/api/slice", SliceRequest(id, binding, offset, count))
  /** Unqueued: a cancel must overtake the in-flight run it is cancelling. */
  def cancel(id: CellId): Future[CancelResponse] =
    post[CancelRequest, CancelResponse]("/api/cancel", CancelRequest(id))
  /** Unqueued: force-restart must work while a run is stuck. */
  def restartKernel(): Future[WorkspaceView] =
    postEmpty[WorkspaceView]("/api/kernel/restart")
  def updateCell(id: CellId, source: String): Future[WorkspaceView] =
    enqueue(() => post[UpdateCellRequest, WorkspaceView]("/api/cell/update", UpdateCellRequest(id, source)))
  def addCell(after: Option[CellId], kind: CellKind): Future[WorkspaceView] =
    enqueue(() => post[AddCellRequest, WorkspaceView]("/api/cell/add", AddCellRequest(after, kind)))
  def removeCell(id: CellId): Future[WorkspaceView] =
    enqueue(() => post[RemoveCellRequest, WorkspaceView]("/api/cell/remove", RemoveCellRequest(id)))
  def moveNode(id: CellId, x: Double, y: Double): Future[WorkspaceView] =
    enqueue(() => post[MoveNodeRequest, WorkspaceView]("/api/cell/move", MoveNodeRequest(id, x, y)))
  def run(id: CellId, sources: Vector[CellSource] = Vector.empty): Future[RunResponse] =
    enqueue(() => post[RunRequest, RunResponse]("/api/run", RunRequest(id, sources)))
  def complete(id: CellId, source: String, offset: Int): Future[CompletionResponse] =
    post[CompletionRequest, CompletionResponse]("/api/complete", CompletionRequest(id, source, offset))
  def hover(id: CellId, source: String, offset: Int): Future[HoverResponse] =
    post[HoverRequest, HoverResponse]("/api/hover", HoverRequest(id, source, offset))
  def diagnostics(id: CellId, source: String): Future[DiagnosticsResponse] =
    post[DiagnosticsRequest, DiagnosticsResponse]("/api/diagnostics", DiagnosticsRequest(id, source))
  def save(): Future[SaveResponse] =
    enqueue(() => postEmpty[SaveResponse]("/api/save"))
  /** HTTP fallback for widget changes when the events socket is down. */
  def setWidget(id: CellId, value: String): Future[RunResponse] =
    enqueue(() => post[SetWidgetRequest, RunResponse]("/api/widget/set", SetWidgetRequest(id, value)))

  private def get[O: JsonValueCodec](path: String): Future[O] =
    dom.fetch(path).toFuture.flatMap(decode[O])

  private def post[I: JsonValueCodec, O: JsonValueCodec](path: String, payload: I): Future[O] =
    val init = new dom.RequestInit {}
    init.method = dom.HttpMethod.POST
    init.body = writeToString(payload)
    init.headers = js.Dictionary("Content-Type" -> "application/json")
    dom.fetch(path, init).toFuture.flatMap(decode[O])

  private def postEmpty[O: JsonValueCodec](path: String): Future[O] =
    val init = new dom.RequestInit {}
    init.method = dom.HttpMethod.POST
    dom.fetch(path, init).toFuture.flatMap(decode[O])

  private def decode[O: JsonValueCodec](resp: dom.Response): Future[O] =
    resp.text().toFuture.map { text =>
      if resp.ok then readFromString[O](text)
      else throw js.JavaScriptException(s"${resp.status}: $text")
    }
