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
    def splitCp(cp: String): Seq[Path] =
      cp.split(java.io.File.pathSeparatorChar).toSeq.filter(_.nonEmpty).map(Paths.get(_))
    var deps = Seq.empty[Path]
    var compiler = Seq.empty[Path]
    val opts = Seq.newBuilder[String]
    var rest = args.toList
    while rest.nonEmpty do
      rest = rest match
        case "--deps" :: cp :: tail     => deps = splitCp(cp); tail
        case "--compiler" :: cp :: tail => compiler = splitCp(cp); tail
        case "--opt" :: o :: tail       => opts += o; tail
        case _ :: tail                  => tail
        case Nil                        => Nil

    val protocolOut = PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8")
    val stdin = BufferedReader(InputStreamReader(System.in, "UTF-8"))
    val evaluator = Evaluator(deps, compiler, opts.result())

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
