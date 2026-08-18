package notebook.kernel

import java.io.{BufferedReader, PrintStream}

import scala.util.control.NonFatal

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}

import notebook.core.CellId
import notebook.core.KernelProtocol.{*, given}

/** The kernel's request dispatch loop, factored out of [[KernelMain]] so it
  * can be exercised in-process over piped streams.
  *
  * Evaluations run on a worker thread so the loop keeps reading stdin while a
  * cell runs — that is what lets a `Cancel` arrive mid-evaluation (it
  * interrupts the worker) and lets stdout chunks stream out as the cell
  * prints. Every other request kind is handled inline; the server serializes
  * requests, so a non-cancel request only arrives once the previous Eval's
  * response was read (`awaitEval` is a safety net, not a queue).
  */
final class KernelLoop(input: BufferedReader, output: PrintStream, evaluator: Evaluator):

  private val writeLock = Object()
  private def send(response: KernelResponse): Unit =
    writeLock.synchronized(output.println(writeToString(response)))

  @volatile private var evalThread: Option[Thread] = None
  @volatile private var evalId: CellId = ""
  @volatile private var cancelRequested = false

  def run(): Unit =
    var running = true
    while running do
      val line = input.readLine()
      if line == null then running = false
      else if line.trim.nonEmpty then
        try handle(readFromString[KernelRequest](line))
        catch case NonFatal(e) => send(KernelResponse.Crashed(s"bad request: $e"))
    evalThread.foreach(_.join())

  private def handle(request: KernelRequest): Unit = request match
    case KernelRequest.Cancel(id) =>
      // a notification: no response — the in-flight Eval still gets its reply.
      // Only the matching cell is interrupted, so a cancel that races the next
      // evaluation of the cascade can never kill the wrong cell.
      evalThread match
        case Some(t) if evalId == id =>
          cancelRequested = true
          t.interrupt()
        case _ => ()

    case KernelRequest.Eval(id, source) =>
      awaitEval()
      cancelRequested = false
      evalId = id
      val worker = Thread(
        () =>
          val response =
            try evaluator.eval(id, source, chunk => send(KernelResponse.StdoutChunk(id, chunk)))
            catch case e: Throwable => KernelResponse.Crashed(s"kernel internal error: $e")
          Thread.interrupted() // clear a late interrupt: it must not leak into protocol writes
          send(if cancelRequested then asCancelled(id, response) else response)
          evalThread = None
        ,
        s"eval-$id"
      )
      evalThread = Some(worker)
      worker.start()

    case other =>
      awaitEval()
      val response =
        try
          other match
            case KernelRequest.Ping           => KernelResponse.Pong
            case KernelRequest.Invalidate(id) => evaluator.invalidate(id); KernelResponse.Ack
            case KernelRequest.Reset          => evaluator.reset(); KernelResponse.Ack
            case KernelRequest.FetchSlice(id, binding, offset, count) =>
              evaluator.fetchSlice(id, binding, offset, count)
            case _ => KernelResponse.Ack // Eval/Cancel handled above
        catch case NonFatal(e) => KernelResponse.Crashed(s"kernel internal error: $e")
      send(response)

  private def awaitEval(): Unit = evalThread.foreach(_.join())

  /** An interrupted evaluation reports as "cancelled" — unless it actually
    * completed before the interrupt landed, in which case the result stands.
    */
  private def asCancelled(id: CellId, response: KernelResponse): KernelResponse = response match
    case ev: KernelResponse.Evaluated => ev
    case KernelResponse.EvalFailed(_, _, _, stdout) =>
      KernelResponse.EvalFailed(id, "cancelled", Vector.empty, stdout)
    case _ => KernelResponse.EvalFailed(id, "cancelled", Vector.empty, "")
