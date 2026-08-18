package notebook.server

import java.net.URLClassLoader
import java.nio.file.Path
import java.util.Optional

import scala.collection.mutable

import dotty.tools.dotc.interfaces as ifc
import scala.meta.pc.PresentationCompiler

/** Classloader-isolated tooling for `//> using scala <version>`: the chosen
  * compiler (for diagnostics) and presentation compiler (for completions and
  * hovers) run from coursier-resolved jars, sharing only stable Java API
  * packages with the server — the Metals technique for supporting arbitrary
  * Scala versions.
  */
object Isolated:

  private def apiLoader(shared: ClassLoader, prefixes: List[String]): ClassLoader =
    new ClassLoader(ClassLoader.getPlatformClassLoader):
      override def findClass(name: String): Class[?] =
        if prefixes.exists(name.startsWith) then shared.loadClass(name)
        else throw ClassNotFoundException(name)

  /** Typer-only diagnostics via an isolated `dotty.tools.dotc.Main`. */
  final class Scalac(jars: Seq[Path]):
    final case class Diag(message: String, severity: String, start: Int, end: Int, hasPos: Boolean)

    private val loader = URLClassLoader(
      jars.map(_.toUri.toURL).toArray,
      apiLoader(getClass.getClassLoader, List("dotty.tools.dotc.interfaces."))
    )
    private val mainModule =
      Class.forName("dotty.tools.dotc.Main$", true, loader).getField("MODULE$").get(null)
    private val processMethod = mainModule.getClass.getMethod(
      "process",
      classOf[Array[String]],
      classOf[ifc.SimpleReporter],
      classOf[ifc.CompilerCallback]
    )

    def compile(args: Array[String]): Vector[Diag] =
      val diags = mutable.Buffer.empty[Diag]
      val reporter = new ifc.SimpleReporter:
        def report(d: ifc.Diagnostic): Unit =
          val severity = d.level match
            case ifc.Diagnostic.ERROR   => "error"
            case ifc.Diagnostic.WARNING => "warning"
            case _                      => "info"
          posOf(d.position) match
            case Some(p) => diags += Diag(d.message, severity, p.start, p.end, hasPos = true)
            case None    => diags += Diag(d.message, severity, 0, 0, hasPos = false)
      processMethod.invoke(mainModule, args, reporter, null)
      diags.toVector

    private def posOf(o: Optional[ifc.SourcePosition]): Option[ifc.SourcePosition] =
      if o.isPresent then Some(o.get) else None

  /** Load a `scala3-presentation-compiler` of any version behind the shared
    * `scala.meta.pc` / lsp4j interfaces.
    */
  def presentationCompiler(jars: Seq[Path]): PresentationCompiler =
    val loader = URLClassLoader(
      jars.map(_.toUri.toURL).toArray,
      apiLoader(
        classOf[PresentationCompiler].getClassLoader,
        List("scala.meta.pc.", "org.eclipse.lsp4j")
      )
    )
    Class
      .forName("dotty.tools.pc.ScalaPresentationCompiler", true, loader)
      .getDeclaredConstructor()
      .newInstance()
      .asInstanceOf[PresentationCompiler]
