package notebook.server

import java.io.{BufferedReader, InputStreamReader, PrintWriter}
import java.nio.file.Path

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}

import notebook.core.KernelProtocol.{*, given}

/** Supervises the kernel subprocess and multiplexes requests over its stdio.
  * The kernel is a separate JVM so crashing cells or classpath changes never
  * take down the server; [[restart]] gives a fresh session.
  */
final class KernelClient(
    kernelClasspath: String,
    initialDeps: Seq[Path],
    initialCompiler: Seq[Path] = Nil,
    initialOptions: Seq[String] = Nil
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
    builder.redirectError(ProcessBuilder.Redirect.INHERIT) // kernel logs -> server stderr
    process = builder.start()
    writer = PrintWriter(process.getOutputStream, true)
    reader = BufferedReader(InputStreamReader(process.getInputStream, "UTF-8"))

  def request(req: KernelRequest): KernelResponse = synchronized {
    if !process.isAlive then restart()
    writer.println(writeToString(req))
    reader.readLine() match
      case null => KernelResponse.Crashed("kernel process exited")
      case line => readFromString[KernelResponse](line)
  }

  def restart(): Unit = synchronized {
    close()
    start()
  }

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
