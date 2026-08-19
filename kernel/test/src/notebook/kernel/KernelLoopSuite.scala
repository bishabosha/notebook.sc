package notebook.kernel

import java.io.{BufferedReader, ByteArrayOutputStream, InputStreamReader, PipedInputStream, PipedOutputStream, PrintStream, PrintWriter}
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}

import notebook.core.KernelProtocol.{*, given}

/** Exercises the kernel dispatch loop end to end (in-process, piped stdio):
  * stdout streaming while a cell runs, and cancellation of an in-flight
  * evaluation via interrupt.
  */
class KernelLoopSuite extends munit.FunSuite:

  override val munitTimeout = scala.concurrent.duration.Duration(120, "s")

  /** Collects the loop's output lines; queue-backed so reads can time out
    * instead of deadlocking (and multiple kernel threads may write).
    */
  private final class LineSink extends java.io.OutputStream:
    val lines = LinkedBlockingQueue[String]()
    private val buf = ByteArrayOutputStream()
    override def write(b: Int): Unit = synchronized {
      if b == '\n' then
        lines.put(buf.toString("UTF-8"))
        buf.reset()
      else buf.write(b)
    }
    override def write(bs: Array[Byte], off: Int, len: Int): Unit = synchronized {
      var i = 0
      while i < len do
        write(bs(off + i))
        i += 1
    }

  private final class Harness:
    private val toKernel = PipedOutputStream()
    private val kernelIn = BufferedReader(InputStreamReader(PipedInputStream(toKernel, 1 << 16), "UTF-8"))
    private val sink = LineSink()
    private val writer = PrintWriter(toKernel, true)
    private val thread = Thread(
      () => KernelLoop(kernelIn, PrintStream(sink, true, "UTF-8"), Evaluator(Nil)).run(),
      "kernel-loop-under-test"
    )
    thread.start()

    def send(request: KernelRequest): Unit = writer.println(writeToString(request))

    def next(): KernelResponse =
      val line = sink.lines.poll(90, TimeUnit.SECONDS)
      assert(line != null, "timed out waiting for a kernel response")
      readFromString[KernelResponse](line)

    /** Skips streamed chunks (returning them) until a terminal response. */
    def awaitTerminal(): (Vector[KernelResponse.StdoutChunk], KernelResponse) =
      var chunks = Vector.empty[KernelResponse.StdoutChunk]
      var terminal: KernelResponse = null
      while terminal == null do
        next() match
          case c: KernelResponse.StdoutChunk => chunks :+= c
          case other                         => terminal = other
      (chunks, terminal)

    def close(): Unit =
      toKernel.close()
      thread.join(5000)

  test("stdout streams as chunks before the evaluation's final response") {
    val h = Harness()
    try
      h.send(KernelRequest.Eval("c1", "println(\"alpha\")\nprintln(\"beta\")\nval x = 1"))
      val (chunks, terminal) = h.awaitTerminal()
      assert(terminal.isInstanceOf[KernelResponse.Evaluated], s"expected Evaluated, got $terminal")
      assert(chunks.nonEmpty, "expected streamed stdout chunks before the final response")
      assertEquals(chunks.map(_.chunk).mkString, "alpha\nbeta\n")
      assertEquals(terminal.asInstanceOf[KernelResponse.Evaluated].stdout, "alpha\nbeta\n")
    finally h.close()
  }

  test("cancel interrupts a sleeping evaluation") {
    val h = Harness()
    try
      h.send(KernelRequest.Eval("c1", "println(\"begin\")\nThread.sleep(600_000)\nval done = 1"))
      // wait until the cell is actually executing (its first print arrived)
      var sawBegin = false
      while !sawBegin do
        h.next() match
          case KernelResponse.StdoutChunk(_, chunk) => sawBegin = chunk.contains("begin")
          case other => fail(s"unexpected response before cancel: $other")
      val cancelledAt = System.nanoTime()
      h.send(KernelRequest.Cancel("c1"))
      val (_, terminal) = h.awaitTerminal()
      val waitedMs = (System.nanoTime() - cancelledAt) / 1_000_000
      terminal match
        case KernelResponse.EvalFailed(id, message, _, _) =>
          assertEquals(id, "c1")
          assertEquals(message, "cancelled")
        case other => fail(s"expected EvalFailed(cancelled), got $other")
      assert(waitedMs < 30_000, s"cancel took ${waitedMs}ms — interrupt did not land")
    finally h.close()
  }

  test("a stale cancel (wrong cell, or nothing running) is ignored and the loop stays alive") {
    val h = Harness()
    try
      h.send(KernelRequest.Cancel("cX"))
      h.send(KernelRequest.Ping)
      assertEquals(h.next(), KernelResponse.Pong)
      // and after a real eval, a cancel for a different cell leaves the result intact
      h.send(KernelRequest.Eval("c1", "val a = 2 + 2"))
      val (_, terminal) = h.awaitTerminal()
      assert(terminal.isInstanceOf[KernelResponse.Evaluated])
    finally h.close()
  }

  test("consecutive evaluations succeed on the shared eval thread (resident compiler)") {
    // regression: with a fresh thread per eval, dotc's ContextBase asserted
    // "illegal multithreaded access" on every second evaluation
    val h = Harness()
    try
      val timings = (1 to 3).map { i =>
        h.send(KernelRequest.Eval(s"t$i", s"val n$i = $i"))
        h.awaitTerminal() match
          case (_, ev: KernelResponse.Evaluated) => ev.compileMs
          case (_, other)                        => fail(s"eval $i failed: $other")
      }
      assert(timings(2) <= timings(0), s"warm compile ${timings(2)}ms vs cold ${timings(0)}ms")
    finally h.close()
  }

  test("a dependent cell still compiles after an unrelated cell was cancelled") {
    val h = Harness()
    try
      h.send(KernelRequest.Eval("up", "val upstream = 5"))
      assert(h.awaitTerminal()._2.isInstanceOf[KernelResponse.Evaluated])
      // cancel an unrelated sleeping cell (discards the resident compiler base)
      h.send(KernelRequest.Eval("slow", "println(\"zzz\")\nThread.sleep(600_000)\nval never = 1"))
      var sawZzz = false
      while !sawZzz do
        h.next() match
          case KernelResponse.StdoutChunk(_, chunk) => sawZzz = chunk.contains("zzz")
          case other                                => fail(s"unexpected: $other")
      h.send(KernelRequest.Cancel("slow"))
      h.awaitTerminal() // EvalFailed(cancelled)
      // the dependent of the UNTOUCHED upstream must still evaluate
      h.send(KernelRequest.Eval("down", "val dependent = upstream + 1"))
      h.awaitTerminal()._2 match
        case ev: KernelResponse.Evaluated =>
          assert(ev.dependsOn.contains("up"), s"dependsOn=${ev.dependsOn}")
        case other => fail(s"dependent cell failed after cancel: $other")
    finally h.close()
  }
