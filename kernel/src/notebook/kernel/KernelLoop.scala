package notebook.kernel

import java.io.{BufferedReader, PrintStream}

import scala.util.control.NonFatal

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}

import notebook.core.CellId
import notebook.core.KernelProtocol.{*, given}

/** The kernel's request dispatch loop, factored out of [[KernelMain]] so it
  * can be exercised in-process over piped streams.
  *
  * Evaluations run on ONE long-lived worker thread — like a REPL session,
  * where a single thread owns the compiler for its whole life. That is a hard
  * requirement of the resident compiler (dotc's ContextBase asserts against
  * multithreaded access), and it still keeps the loop reading stdin while a
  * cell runs — which is what lets a `Cancel` arrive mid-evaluation (it
  * interrupts the worker via the task's future) and lets stdout chunks
  * stream out as the cell prints. Every other request kind is handled inline;
  * the server serializes requests, so a non-cancel request only arrives once
  * the previous Eval's response was read (`awaitEval` is a safety net, not a
  * queue).
  */
final class KernelLoop(input: BufferedReader, output: PrintStream, evaluator: Evaluator):

  private val writeLock = Object()
  private def send(response: KernelResponse): Unit =
    writeLock.synchronized(output.println(writeToString(response)))

  private val evalPool = java.util.concurrent.Executors.newSingleThreadExecutor { r =>
    val t = Thread(r, "kernel-eval")
    t.setDaemon(true)
    t
  }
  @volatile private var current: Option[(CellId, java.util.concurrent.Future[?])] = None
  @volatile private var cancelRequested = false

  def run(): Unit =
    var running = true
    while running do
      val line = input.readLine()
      if line == null then running = false
      else if line.trim.nonEmpty then
        try handle(readFromString[KernelRequest](line))
        catch case NonFatal(e) => send(KernelResponse.Crashed(s"bad request: $e"))
    awaitEval()
    evalPool.shutdown()

  private def handle(request: KernelRequest): Unit = request match
    case KernelRequest.Cancel(id) =>
      // a notification: no response — the in-flight Eval still gets its reply.
      // Only the matching cell is interrupted, so a cancel that races the next
      // evaluation of the cascade can never kill the wrong cell. cancel(true)
      // interrupts the worker only while the task actually runs — the
      // executor clears the flag between tasks.
      current match
        case Some((cid, future)) if cid == id && !future.isDone =>
          cancelRequested = true
          future.cancel(true)
        case _ => ()

    case KernelRequest.Eval(id, source, visible, trigger) =>
      awaitEval()
      cancelRequested = false
      val task: Runnable = () =>
        EvalContext.setTrigger(trigger)
        val response =
          try evaluator.eval(id, source, chunk => send(KernelResponse.StdoutChunk(id, chunk)), visible)
          catch case e: Throwable => KernelResponse.Crashed(s"kernel internal error: $e")
          finally EvalContext.setTrigger(None)
        Thread.interrupted() // clear a late interrupt: it must not leak into protocol writes
        if cancelRequested then
          // the interrupt may have landed mid-compile: the resident
          // compiler's retained state cannot be trusted afterwards
          evaluator.discardCompilerState()
          send(asCancelled(id, response))
        else send(response)
      current = Some((id, evalPool.submit(task)))

    case other =>
      awaitEval()
      val response =
        try
          other match
            case KernelRequest.Ping           => KernelResponse.Pong
            case KernelRequest.Invalidate(id) => evaluator.invalidate(id); KernelResponse.Ack
            case KernelRequest.SeedImports(id, imports) =>
              evaluator.seedImports(id, imports); KernelResponse.Ack
            case KernelRequest.SeedVars(values) =>
              Vars.seed(values.map(v => v.name -> v.son)); KernelResponse.Ack
            case KernelRequest.SetVar(name, wire) =>
              Vars.setFromWire(name, wire) match
                case Some((changed, v)) =>
                  KernelResponse.VarSet(changed, Some(VarValue(v.name, v.son, v.wire)))
                case None => KernelResponse.VarSet(false, None)
            case KernelRequest.Reset          => evaluator.reset(); KernelResponse.Ack
            case KernelRequest.FetchSlice(id, binding, offset, count) =>
              evaluator.fetchSlice(id, binding, offset, count)
            case _ => KernelResponse.Ack // Eval/Cancel handled above
        catch case NonFatal(e) => KernelResponse.Crashed(s"kernel internal error: $e")
      send(response)

  private def awaitEval(): Unit =
    current.foreach { (_, future) =>
      try future.get()
      catch case NonFatal(_) => () // cancellation/failure already reported by the task itself
    }

  /** An interrupted evaluation reports as "cancelled" — unless it actually
    * completed before the interrupt landed, in which case the result stands.
    */
  private def asCancelled(id: CellId, response: KernelResponse): KernelResponse = response match
    case ev: KernelResponse.Evaluated => ev
    case KernelResponse.EvalFailed(_, _, _, stdout) =>
      KernelResponse.EvalFailed(id, "cancelled", Vector.empty, stdout)
    case _ => KernelResponse.EvalFailed(id, "cancelled", Vector.empty, "")
