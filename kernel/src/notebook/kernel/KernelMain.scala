package notebook.kernel

import java.io.{BufferedReader, InputStreamReader, PrintStream}
import java.nio.file.{Path, Paths}

import scala.util.control.NonFatal

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}

import notebook.core.KernelProtocol.{*, given}

/** Kernel subprocess entrypoint. Speaks one JSON document per line over stdio;
  * the real stdout is reserved for the protocol (cell prints are captured per
  * evaluation by [[Evaluator]]).
  *
  * Usage: KernelMain [--deps <classpath>]
  */
object KernelMain:

  def main(args: Array[String]): Unit =
    val depsClasspath: Seq[Path] = args.toSeq match
      case Seq("--deps", cp, _*) if cp.nonEmpty =>
        cp.split(java.io.File.pathSeparatorChar).toSeq.filter(_.nonEmpty).map(Paths.get(_))
      case _ => Seq.empty

    val protocolOut = PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8")
    val stdin = BufferedReader(InputStreamReader(System.in, "UTF-8"))
    val evaluator = Evaluator(depsClasspath)

    def send(response: KernelResponse): Unit =
      protocolOut.println(writeToString(response))

    var running = true
    while running do
      val line = stdin.readLine()
      if line == null then running = false
      else if line.trim.nonEmpty then
        val response =
          try
            readFromString[KernelRequest](line) match
              case KernelRequest.Ping             => KernelResponse.Pong
              case KernelRequest.Eval(id, source) => evaluator.eval(id, source)
              case KernelRequest.Invalidate(id)   => evaluator.invalidate(id); KernelResponse.Ack
              case KernelRequest.Reset            => evaluator.reset(); KernelResponse.Ack
              case KernelRequest.FetchSlice(id, binding, offset, count) =>
                evaluator.fetchSlice(id, binding, offset, count)
          catch case NonFatal(e) => KernelResponse.Crashed(s"bad request: $e")
        send(response)
