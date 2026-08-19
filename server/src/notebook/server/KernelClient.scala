package notebook.server

import java.io.{BufferedReader, InputStreamReader, PrintWriter}
import java.nio.file.Path

import scala.util.control.NonFatal

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}

import notebook.core.CellId
import notebook.core.KernelProtocol.{*, given}

/** Supervises the kernel subprocess and multiplexes requests over its stdio.
  * The kernel is a separate JVM so crashing cells or classpath changes never
  * take down the server; [[restart]] gives a fresh session.
  */
final class KernelClient(
    kernelClasspath: String,
    initialDeps: Seq[Path],
    initialCompiler: Seq[Path] = Nil,
    initialOptions: Seq[String] = Nil,
    workDir: Option[Path] = None
):

  private var depsClasspath: Seq[Path] = initialDeps
  private var compilerClasspath: Seq[Path] = initialCompiler
  private var scalacOptions: Seq[String] = initialOptions

  private val javaBin =
    Path.of(System.getProperty("java.home"), "bin", "java").toString

  private var process: Process = scala.compiletime.uninitialized
  private var writer: PrintWriter = scala.compiletime.uninitialized
  private var reader: BufferedReader = scala.compiletime.uninitialized

  start()

  private def start(): Unit =
    val args = Seq(javaBin, "-cp", kernelClasspath, "notebook.kernel.KernelMain") ++
      (if depsClasspath.nonEmpty then
         Seq("--deps", depsClasspath.mkString(java.io.File.pathSeparator))
       else Seq.empty) ++
      (if compilerClasspath.nonEmpty then
         Seq("--compiler", compilerClasspath.mkString(java.io.File.pathSeparator))
       else Seq.empty) ++
      scalacOptions.flatMap(o => Seq("--opt", o))
    val builder = ProcessBuilder(args*)
    // cells resolve relative paths against the workspace file's directory, so
    // project-adjacent workspaces read the project's data files naturally
    workDir.foreach(d => builder.directory(d.toFile))
    builder.redirectError(ProcessBuilder.Redirect.INHERIT) // kernel logs -> server stderr
    process = builder.start()
    writer = PrintWriter(process.getOutputStream, true)
    reader = BufferedReader(InputStreamReader(process.getInputStream, "UTF-8"))

  /** Streamed stdout listener: invoked (from the requesting thread) for every
    * StdoutChunk the kernel emits while an Eval is in flight.
    */
  @volatile var onStdout: (CellId, String) => Unit = (_, _) => ()

  // protocol writes go through their own lock so `cancel` can slip a line to
  // the kernel while `request` holds the main lock blocked on the reply
  private val writeLock = Object()
  private def sendLine(req: KernelRequest): Unit =
    writeLock.synchronized(writer.println(writeToString(req)))

  def request(req: KernelRequest): KernelResponse = synchronized {
    if !process.isAlive then restart()
    sendLine(req)
    var result: KernelResponse = null
    while result == null do
      reader.readLine() match
        case null => result = KernelResponse.Crashed("kernel process exited")
        case line =>
          // a line that isn't protocol JSON is stray output that escaped the
          // kernel's stdout hygiene — log it and keep waiting for the reply
          scala.util.Try(readFromString[KernelResponse](line)).toOption match
            case Some(KernelResponse.StdoutChunk(id, chunk)) =>
              try onStdout(id, chunk)
              catch case NonFatal(_) => ()
            case Some(other) => result = other
            case None =>
              System.err.println(s"[server] ignoring kernel protocol noise: ${line.take(200)}")
    result
  }

  /** Interrupt the in-flight evaluation of `id`. Deliberately NOT under the
    * request lock — that lock is held by the very run this is cancelling.
    */
  def cancel(id: CellId): Boolean =
    val alive = process != null && process.isAlive
    if alive then sendLine(KernelRequest.Cancel(id))
    alive

  def restart(): Unit = synchronized {
    close()
    start()
  }

  /** Kill the kernel even while a request is in flight (code that ignores
    * interrupts): destroying the process EOFs the blocked reader, which
    * returns Crashed and releases the request lock; the synchronized restart
    * then brings up a fresh kernel.
    */
  def forceRestart(): Unit =
    if process != null then process.destroy()
    restart()

  /** Swap the toolchain (deps, custom compiler, scalac flags) and restart the
    * kernel with it. The session's bindings are lost — callers must treat all
    * cells as stale.
    */
  def updateToolchain(deps: Seq[Path], compiler: Seq[Path], options: Seq[String]): Unit =
    synchronized {
      depsClasspath = deps
      compilerClasspath = compiler
      scalacOptions = options
      restart()
    }

  def isAlive: Boolean = synchronized(process != null && process.isAlive)

  def close(): Unit =
    if process != null && process.isAlive then process.destroy()
