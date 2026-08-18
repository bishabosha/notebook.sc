package notebook.kernel

import java.net.URLClassLoader
import java.nio.file.Path
import java.util.Optional

import scala.collection.mutable

import dotty.tools.dotc.interfaces as ifc

/** Runs a coursier-resolved Scala compiler (e.g. a nightly) in an isolated
  * classloader, so a workspace can pick its own Scala version via
  * `//> using scala <version>`. Only the stable `dotty.tools.dotc.interfaces`
  * Java API is shared with the kernel's classloader — the two compiler
  * versions never see each other's classes.
  */
final class CompilerBridge(jars: Seq[Path]):

  final case class BridgeDiag(message: String, severity: String, line: Int, col: Int)

  private val shared = classOf[CompilerBridge].getClassLoader
  private val parent = new ClassLoader(ClassLoader.getPlatformClassLoader):
    override def findClass(name: String): Class[?] =
      if name.startsWith("dotty.tools.dotc.interfaces.") then shared.loadClass(name)
      else throw ClassNotFoundException(name)

  private val loader = URLClassLoader(jars.map(_.toUri.toURL).toArray, parent)
  private val mainModule =
    Class.forName("dotty.tools.dotc.Main$", true, loader).getField("MODULE$").get(null)
  private val processMethod = mainModule.getClass.getMethod(
    "process",
    classOf[Array[String]],
    classOf[ifc.SimpleReporter],
    classOf[ifc.CompilerCallback]
  )

  /** e.g. "3.9.0-RC1-bin-20260815-abc123-NIGHTLY"; empty if undetectable */
  val versionString: String =
    try
      val props = Class.forName("dotty.tools.dotc.config.Properties$", true, loader)
      props.getMethod("simpleVersionString").invoke(props.getField("MODULE$").get(null)).toString
    catch case _: Throwable => ""

  /** The bridge compiler's own standard library jars, to prepend to the cell
    * compile classpath so cells compile against the matching stdlib TASTy.
    */
  val libraryJars: Seq[Path] = jars.filter { p =>
    val n = p.getFileName.toString
    n.startsWith("scala3-library_3") || n.startsWith("scala-library")
  }

  def compile(args: Array[String]): (Boolean, Vector[BridgeDiag]) =
    val diags = mutable.Buffer.empty[BridgeDiag]
    val reporter = new ifc.SimpleReporter:
      def report(d: ifc.Diagnostic): Unit =
        val severity = d.level match
          case ifc.Diagnostic.ERROR   => "error"
          case ifc.Diagnostic.WARNING => "warning"
          case _                      => "info"
        val (line, col) = optPos(d.position) match
          case Some(p) => (p.line, p.column)
          case None    => (-1, 0)
        diags += BridgeDiag(d.message, severity, line, col)
    val result = processMethod
      .invoke(mainModule, args, reporter, null)
      .asInstanceOf[ifc.ReporterResult]
    (result.hasErrors, diags.toVector)

  private def optPos(o: Optional[ifc.SourcePosition]): Option[ifc.SourcePosition] =
    if o.isPresent then Some(o.get) else None
