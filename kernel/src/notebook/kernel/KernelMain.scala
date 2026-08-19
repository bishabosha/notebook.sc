package notebook.kernel

import java.io.{BufferedReader, InputStreamReader, PrintStream}
import java.nio.file.{Path, Paths}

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
    // stdout IS the protocol channel: anything else printing to it (compiler
    // internals, libraries) would corrupt framing. Route strays to stderr —
    // cell output is captured separately per evaluation by Evaluator.
    System.setOut(System.err)
    val stdin = BufferedReader(InputStreamReader(System.in, "UTF-8"))
    val evaluator = Evaluator(deps, compiler, opts.result())
    KernelLoop(stdin, protocolOut, evaluator).run()
