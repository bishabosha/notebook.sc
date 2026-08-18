package notebook.server

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.TimeUnit

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import ch.epfl.scala.bsp4j.*
import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, JsonValueCodec}
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import org.eclipse.lsp4j.jsonrpc.Launcher

/** BSP-based startup: discover the build tool's connection files, list its
  * build targets, and extract a selected module's classpath so the workspace
  * starts with the project's own code importable in cells.
  */
object BspDiscovery:

  final case class Connection(name: String, argv: List[String], file: Path)

  private final case class ConnectionFile(
      name: String,
      argv: List[String],
      version: String = "",
      bspVersion: String = ""
  )
  private given JsonValueCodec[ConnectionFile] = JsonCodecMaker.make

  /** JSON connection files in the `.bsp` directory under `dir`. */
  def connections(dir: Path): Seq[Connection] =
    val bspDir = dir.resolve(".bsp")
    if !Files.isDirectory(bspDir) then Seq.empty
    else
      Files
        .list(bspDir)
        .iterator()
        .asScala
        .filter(_.getFileName.toString.endsWith(".json"))
        .toSeq
        .sortBy(_.getFileName.toString)
        .flatMap { f =>
          try
            val parsed = readFromString[ConnectionFile](Files.readString(f, StandardCharsets.UTF_8))
            Some(Connection(parsed.name, parsed.argv, f))
          catch
            case NonFatal(e) =>
              System.err.println(s"[bsp] cannot parse $f: $e")
              None
        }

  final case class Module(id: BuildTargetIdentifier, displayName: String)

  /** The remote side speaks both core BSP and the Scala extension. */
  trait ScalaBspServer extends BuildServer with ScalaBuildServer

  /** One connected session with a build server; use and [[close]]. */
  final class Session private[BspDiscovery] (
      process: Process,
      launcher: Launcher[ScalaBspServer],
      val server: ScalaBspServer
  ):
    def modules(): Seq[Module] =
      server
        .workspaceBuildTargets()
        .get(60, TimeUnit.SECONDS)
        .getTargets
        .asScala
        .toSeq
        .filter(_.getLanguageIds.asScala.contains("scala"))
        .map(t => Module(t.getId, Option(t.getDisplayName).getOrElse(t.getId.getUri)))

    /** Compile the module and return its full classpath (class directory first). */
    def classpathOf(module: Module): Seq[Path] =
      print(s"[bsp] compiling ${module.displayName} ... ")
      val compileResult = server
        .buildTargetCompile(CompileParams(List(module.id).asJava))
        .get(10, TimeUnit.MINUTES)
      println(compileResult.getStatusCode)
      if compileResult.getStatusCode != StatusCode.OK then
        throw RuntimeException(s"BSP compile failed for ${module.displayName}")
      val options = server
        .buildTargetScalacOptions(ScalacOptionsParams(List(module.id).asJava))
        .get(60, TimeUnit.SECONDS)
      options.getItems.asScala.toSeq.flatMap { item =>
        val classDir = Option(item.getClassDirectory).map(uriToPath).toSeq
        val cp = item.getClasspath.asScala.toSeq.map(uriToPath)
        classDir ++ cp
      }.distinct

    def close(): Unit =
      try
        server.buildShutdown().get(10, TimeUnit.SECONDS)
        server.onBuildExit()
      catch case NonFatal(_) => ()
      finally
        process.destroy()
        if !process.waitFor(5, TimeUnit.SECONDS) then process.destroyForcibly()

  private def uriToPath(uri: String): Path = Path.of(java.net.URI.create(uri))

  /** Launch the build server described by `conn` and initialize BSP. */
  def connect(workspaceDir: Path, conn: Connection): Session =
    println(s"[bsp] starting build server '${conn.name}': ${conn.argv.mkString(" ")}")
    val process = ProcessBuilder(conn.argv*)
      .directory(workspaceDir.toFile)
      .redirectError(ProcessBuilder.Redirect.INHERIT)
      .start()

    val client = new BuildClient:
      override def onBuildShowMessage(p: ShowMessageParams): Unit = println(s"[bsp] ${p.getMessage}")
      override def onBuildLogMessage(p: LogMessageParams): Unit = ()
      override def onBuildTaskStart(p: TaskStartParams): Unit = ()
      override def onBuildTaskProgress(p: TaskProgressParams): Unit = ()
      override def onBuildTaskFinish(p: TaskFinishParams): Unit = ()
      override def onBuildPublishDiagnostics(p: PublishDiagnosticsParams): Unit = ()
      override def onBuildTargetDidChange(p: DidChangeBuildTarget): Unit = ()

    val launcher = new Launcher.Builder[ScalaBspServer]()
      .setRemoteInterface(classOf[ScalaBspServer])
      .setInput(process.getInputStream)
      .setOutput(process.getOutputStream)
      .setLocalService(client)
      .create()
    launcher.startListening()
    val server = launcher.getRemoteProxy

    val init = InitializeBuildParams(
      "notebook",
      "0.1",
      "2.1.1",
      workspaceDir.toUri.toString,
      BuildClientCapabilities(List("scala").asJava)
    )
    server.buildInitialize(init).get(120, TimeUnit.SECONDS)
    server.onBuildInitialized()
    Session(process, launcher, server)
