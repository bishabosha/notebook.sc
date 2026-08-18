package notebook.server

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.util.control.NonFatal

import sttp.shared.Identity
import sttp.tapir.*
import sttp.tapir.files.*
import sttp.tapir.server.ServerEndpoint
import sttp.tapir.server.netty.sync.NettySyncServer

import notebook.core.*

/** Local entrypoint: `./mill server.run [--port 8080] [--file workspace.scala]`
  * hosts the web UI and the typed API around one workspace file.
  */
object ServerMain:

  private val ScalaVersion = "3.8.4"

  def main(args: Array[String]): Unit =
    val opts = parseArgs(args)
    val port = opts.getOrElse("port", "8080").toInt
    val filePath = Paths.get(opts.getOrElse("file", "workspace.scala")).toAbsolutePath

    val workspace = loadWorkspace(filePath)

    println(s"[server] workspace '${workspace.name}' (${workspace.cells.length} cells) from $filePath")

    val depCoords = UsingDirectives.allDependencies(workspace.cells)
    if depCoords.nonEmpty then println(s"[server] resolving deps: ${depCoords.mkString(", ")}")
    val depsClasspath =
      try DepResolver.resolve(depCoords)
      catch
        case NonFatal(e) =>
          System.err.println(s"[server] dependency resolution failed: $e")
          Seq.empty

    val kernelClasspath = sys.env
      .get("NOTEBOOK_KERNEL_CLASSPATH") // dev override, set by ./mill server.run
      .orElse(selfJarWithKernel) // standalone: the assembly jar contains the kernel
      .getOrElse(
        sys.error(
          "cannot locate the kernel: set NOTEBOOK_KERNEL_CLASSPATH (or run ./mill server.run / the dist assembly jar)"
        )
      )
    val kernel = KernelClient(kernelClasspath, depsClasspath)
    sys.addShutdownHook(kernel.close())

    // include the kernel's classpath: cell TASTy references kernel classes
    // (display-capture instrumentation), which the pc must be able to resolve
    val kernelCpEntries = kernelClasspath
      .split(java.io.File.pathSeparatorChar)
      .toSeq
      .filter(_.nonEmpty)
      .map(Paths.get(_))
    val scalaRuntimeCp =
      try DepResolver.scalaRuntime(ScalaVersion)
      catch case NonFatal(_) => Seq.empty[Path]
    val pc = PcService(scalaRuntimeCp ++ depsClasspath ++ kernelCpEntries)

    // hot dependency reload: re-resolve and restart kernel + pc when the
    // workspace's `//> using dep` set changes — no server restart needed
    val onDepsChanged: Vector[String] => Unit = coords =>
      println(s"[server] dependencies changed, resolving: ${if coords.isEmpty then "(none)" else coords.mkString(", ")}")
      try
        val resolved = DepResolver.resolve(coords)
        kernel.updateDeps(resolved)
        pc.updateBaseClasspath(scalaRuntimeCp ++ resolved ++ kernelCpEntries)
        println(s"[server] kernel restarted with ${resolved.length} dependency jars")
      catch
        case NonFatal(e) =>
          System.err.println(s"[server] dependency resolution failed (keeping previous classpath): $e")

    val service = WorkspaceService(filePath, kernel, pc, workspace, onDepsChanged)

    val api: List[ServerEndpoint[Any, Identity]] = List(
      Api.workspace.serverLogic[Identity](_ => Right(service.view)),
      Api.updateCell.serverLogic[Identity](r => Right(service.updateCell(r.id, r.source))),
      Api.addCell.serverLogic[Identity](r => Right(service.addCell(r.after, r.kind))),
      Api.removeCell.serverLogic[Identity](r => Right(service.removeCell(r.id))),
      Api.moveNode.serverLogic[Identity](r => Right(service.moveNode(r.id, r.x, r.y))),
      Api.run.serverLogic[Identity](r => service.run(r.id, r.sources)),
      Api.complete.serverLogic[Identity](r => Right(pc.complete(r))),
      Api.hover.serverLogic[Identity](r => Right(pc.hover(r))),
      Api.diagnostics.serverLogic[Identity] { r =>
        val compilerDiags = pc.diagnostics(r)
        Right(compilerDiags.copy(items = compilerDiags.items ++ DepWarnings.check(r.source, ScalaVersion)))
      },
      Api.completeDep.serverLogic[Identity](r =>
        val (from, completions) = DepResolver.completeDep(r.input, ScalaVersion)
        Right(DepCompleteResponse(from, completions))
      ),
      Api.ping.serverLogic[Identity](_ => Right(PingResponse(kernel.isAlive))),
      Api.slice.serverLogic[Identity](r => service.slice(r)),
      Api.save.serverLogic[Identity](_ =>
        try Right(service.save())
        catch case NonFatal(e) => Left(s"save failed: $e")
      )
    )

    val indexHtml = readResource("/index.html")
    val index = endpoint.get
      .in("")
      .out(htmlBodyUtf8)
      .serverLogic[Identity](_ => Right(indexHtml))

    val static: List[ServerEndpoint[Any, Identity]] =
      staticRoute("assets", "NOTEBOOK_UI_ASSETS", probe = "assets/main.js") ++
        staticRoute("vendor", "NOTEBOOK_UI_VENDOR", probe = "vendor/codemirror.js")

    println(s"[server] listening on http://localhost:$port")
    NettySyncServer()
      .port(port)
      .addEndpoints(api ++ static :+ index)
      .startAndWait()

  private def loadWorkspace(filePath: Path): Workspace =
    if Files.isRegularFile(filePath) then
      WorkspaceFormat.parse(Files.readString(filePath, StandardCharsets.UTF_8)) match
        case Right(ws) => ws
        case Left(err) => sys.error(s"cannot parse $filePath: $err")
    else defaultWorkspace(filePath)

  private def defaultWorkspace(filePath: Path): Workspace =
    val name = filePath.getFileName.toString.stripSuffix(".workspace.scala").stripSuffix(".scala")
    Workspace(
      name = name,
      cells = Vector(
        Cell(
          "c1",
          CellKind.Text,
          "# Welcome\nCells form a dependency DAG: run a cell and everything downstream re-evaluates."
        ),
        Cell("c2", CellKind.Code, "case class Point(label: String, x: Int, y: Int)\n\nval points = Vector(\n  Point(\"a\", 1, 4),\n  Point(\"b\", 2, 5),\n  Point(\"c\", 3, 6)\n)"),
        Cell("c3", CellKind.Code, "val total = points.map(_.x).sum\ntotal * 2")
      ),
      edges = Vector(DagEdge("c3", "c2")),
      layouts = Layouts(
        notebook = Vector("c1", "c2", "c3"),
        graph = Vector(NodePos("c1", 40, 40), NodePos("c2", 40, 160), NodePos("c3", 320, 160))
      )
    )

  /** The path of the jar we are running from, if it also contains the kernel. */
  private def selfJarWithKernel: Option[String] =
    for
      _ <- Option(getClass.getClassLoader.getResource("notebook/kernel/KernelMain.class"))
      source <- Option(getClass.getProtectionDomain.getCodeSource)
      uri = source.getLocation.toURI
      if uri.getScheme == "file"
    yield Paths.get(uri).toString

  /** Serve a static route from an env-configured directory (dev, set by Mill)
    * or from classpath resources (standalone assembly jar).
    */
  private def staticRoute(
      route: String,
      envVar: String,
      probe: String
  ): List[ServerEndpoint[Any, Identity]] =
    sys.env.get(envVar).filter(p => Files.isDirectory(Paths.get(p))) match
      case Some(dir) => List(staticFilesGetServerEndpoint[Identity](route)(dir))
      case None if getClass.getClassLoader.getResource(probe) != null =>
        List(staticResourcesGetServerEndpoint[Identity](route)(getClass.getClassLoader, route))
      case None =>
        println(s"[server] no $envVar and no classpath resources; /$route will 404")
        Nil

  private def readResource(path: String): String =
    val stream = getClass.getResourceAsStream(path)
    if stream == null then sys.error(s"missing resource $path")
    try String(stream.readAllBytes(), StandardCharsets.UTF_8)
    finally stream.close()

  private def parseArgs(args: Array[String]): Map[String, String] =
    args.toSeq
      .sliding(2, 2)
      .collect { case Seq(k, v) if k.startsWith("--") => k.stripPrefix("--") -> v }
      .toMap
