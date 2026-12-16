package notebook.server

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.util.control.NonFatal

import com.github.plokhotnyuk.jsoniter_scala.core.readFromString

import ox.flow.Flow
import sttp.capabilities.WebSockets
import sttp.shared.Identity
import sttp.tapir.*
import sttp.tapir.files.*
import sttp.tapir.server.ServerEndpoint
import sttp.tapir.server.netty.sync.{NettySyncServer, OxStreams}

import notebook.core.*
import notebook.core.Protocol.wsCommandCodec

/** Local entrypoint: `./mill server.run [--port 8080] [--file workspace.notebook.sc]`
  * hosts the web UI and the typed API around one workspace file.
  */
object ServerMain:

  private val ScalaVersion = "3.9.0"

  /** Last toolchain-resolution failures, surfaced as in-cell diagnostics on
    * the offending directive instead of dying silently in the server log.
    */
  final class ToolchainStatus:
    @volatile var scalaError: Option[(String, String)] = None // (requested token, message)
    @volatile var depsError: Option[String] = None

  private def shortMessage(e: Throwable): String =
    Option(e.getMessage).getOrElse(e.toString).linesIterator.next().take(240)

  /** Resolution against an unreachable repository can hang through coursier's
    * retries; cap it so failures surface as diagnostics instead of stuck runs.
    */
  private def timed[A](what: String, seconds: Int)(body: => A): A =
    import scala.concurrent.{Await, ExecutionContext, Future, blocking}
    import scala.concurrent.duration.*
    given ExecutionContext = ExecutionContext.global
    try Await.result(Future(blocking(body)), seconds.seconds)
    catch
      case _: java.util.concurrent.TimeoutException =>
        throw RuntimeException(s"$what timed out after ${seconds}s (repository unreachable?)")

  def main(args: Array[String]): Unit =
    val serverStartMs = System.currentTimeMillis
    val opts = parseArgs(args)
    val port = opts.getOrElse("port", "8080").toInt
    val filePath = Paths.get(opts.getOrElse("file", "workspace" + WorkspaceFormat.Suffix)).toAbsolutePath
    val fileName = filePath.getFileName.toString
    if !fileName.endsWith(WorkspaceFormat.Suffix) && !WorksheetScript.isWorksheet(fileName) then
      sys.error(
        s"workspace file must end in ${WorkspaceFormat.Suffix} or ${WorksheetScript.Suffix}: $filePath"
      )

    // The kernel's working directory — what cells' relative paths and
    // `os.pwd` resolve against. `--cwd <dir>` sets it. Otherwise a SON
    // notebook uses its own directory (project-adjacent workspaces read the
    // project's data files naturally), while a worksheet script uses the
    // directory the server was started from: that is what the same file
    // sees under `scala-cli run`, so both read the same relative paths.
    val kernelWorkDir: Path = opts.get("cwd") match
      case Some(dir) =>
        val p = Paths.get(dir).toAbsolutePath.normalize
        if !Files.isDirectory(p) then sys.error(s"--cwd is not a directory: $p")
        p
      case None =>
        if WorksheetScript.isWorksheet(fileName) then Paths.get("").toAbsolutePath
        else Option(filePath.getParent).getOrElse(Paths.get("").toAbsolutePath)
    println(s"[server] kernel working directory: $kernelWorkDir")

    // --bsp <dir>: discover the build server, pick a module (via --module or an
    // interactive prompt), and add its classpath to the workspace
    val bspClasspath: Seq[Path] = opts.get("bsp") match
      case None => Seq.empty
      case Some(dirStr) =>
        val dir = Paths.get(dirStr).toAbsolutePath.normalize
        val conns = BspDiscovery.connections(dir)
        if conns.isEmpty then
          sys.error(s"no BSP connection files in $dir/.bsp — run your build tool's BSP setup first")
        val conn = opts.get("bsp-server") match
          case Some(name) =>
            conns
              .find(_.name == name)
              .getOrElse(sys.error(s"no BSP server '$name'; found: ${conns.map(_.name).mkString(", ")}"))
          case None =>
            if conns.length > 1 then
              println(s"[bsp] multiple servers found (${conns.map(_.name).mkString(", ")}); using '${conns.head.name}'")
            conns.head
        val session = BspDiscovery.connect(dir, conn)
        try
          val modules = session.modules()
          if modules.isEmpty then sys.error("build server reported no Scala targets")
          val selected = opts.get("module") match
            case Some(name) =>
              modules
                .find(m => m.displayName == name || m.id.getUri.endsWith(name))
                .getOrElse(
                  sys.error(s"no module '$name'; available: ${modules.map(_.displayName).mkString(", ")}")
                )
            case None =>
              println("[bsp] modules:")
              modules.zipWithIndex.foreach((m, i) => println(f"  ${i + 1}%3d  ${m.displayName}"))
              print(s"select module [1-${modules.length}]: ")
              Console.flush()
              val idx = Option(scala.io.StdIn.readLine()).flatMap(_.trim.toIntOption)
                .getOrElse(sys.error("invalid selection"))
              modules.lift(idx - 1).getOrElse(sys.error("selection out of range"))
          println(s"[bsp] module ${selected.displayName}")
          val cp = session.classpathOf(selected)
          println(s"[bsp] classpath: ${cp.length} entries")
          cp
        finally session.close()

    // a worksheet script is loaded from its text, which the service keeps as
    // the baseline for write-back and for telling outside edits apart
    val worksheetText: Option[String] =
      if !WorksheetScript.isWorksheet(fileName) then None
      else if Files.isRegularFile(filePath) then Some(Files.readString(filePath, StandardCharsets.UTF_8))
      else
        println(s"[server] $fileName does not exist yet — starting empty; saving creates it")
        Some("")
    val watchMode = opts.get("watch").map(WorksheetWatcher.parseMode) match
      case Some(Left(err))   => sys.error(err)
      case Some(Right(mode)) => mode
      case None              => WorksheetWatcher.Mode.Run
    val workspace = worksheetText match
      case Some(text) => WorksheetScript.load(fileName.stripSuffix(WorksheetScript.Suffix), text)
      case None       => loadWorkspace(filePath)

    println(s"[server] workspace '${workspace.name}' (${workspace.cells.length} cells) from $filePath")

    val depCoords = UsingDirectives.allDependencies(workspace.cells)
    val initialScala = UsingDirectives.scalaVersion(workspace.cells)
    val initialOpts = UsingDirectives.scalacOptions(workspace.cells)
    if depCoords.nonEmpty then println(s"[server] resolving deps: ${depCoords.mkString(", ")}")
    val status = ToolchainStatus()

    def resolveDeps(coords: Vector[String]): Option[Seq[Path]] =
      try
        val r = DepResolver.resolve(coords)
        status.depsError = None
        Some(r)
      catch
        case NonFatal(e) =>
          System.err.println(s"[server] dependency resolution failed: $e")
          status.depsError = Some(shortMessage(e))
          None

    // the BSP module classpath rides along with directive-resolved deps, and
    // survives toolchain reloads
    val depsClasspath = resolveDeps(depCoords).getOrElse(Seq.empty) ++ bspClasspath

    /** `using scala` toolchain artifacts: (compiler jars, pc jars). */
    def resolveScalaToolchain(requested: Option[String]): (Option[Seq[Path]], Option[Seq[Path]]) =
      status.scalaError = None
      requested match
        case None => (None, None)
        case Some(token) =>
          val version = token match
            case "nightly" =>
              val v =
                try timed("nightly version listing", 60)(DepResolver.latestNightly(ScalaVersion))
                catch case NonFatal(_) => None
              if v.isEmpty then
                System.err.println("[server] no NIGHTLY scala version found")
                status.scalaError =
                  Some((token, "cannot list NIGHTLY versions (is repo.scala-lang.org reachable?)"))
              v
            case v => Some(v)
          version match
            case None => (None, None)
            case Some(v) =>
              println(s"[server] resolving scala toolchain $v")
              val compiler =
                try Some(timed(s"resolving scala3-compiler $v", 120)(DepResolver.scalaCompiler(v)))
                catch
                  case NonFatal(e) =>
                    System.err.println(s"[server] cannot resolve scala3-compiler $v: $e")
                    status.scalaError = Some((token, shortMessage(e)))
                    None
              val pcJars =
                if compiler.isEmpty then None
                else
                  try
                    Some(
                      timed(s"resolving presentation compiler $v", 120)(
                        DepResolver.presentationCompiler(v)
                      )
                    )
                  catch
                    case NonFatal(e) =>
                      System.err.println(s"[server] cannot resolve presentation compiler $v: $e")
                      if status.scalaError.isEmpty then
                        status.scalaError = Some((token, s"presentation compiler: ${shortMessage(e)}"))
                      None
              (compiler, pcJars)

    def libraryJarsOf(compiler: Option[Seq[Path]]): Seq[Path] =
      compiler.getOrElse(Nil).filter { p =>
        val n = p.getFileName.toString
        n.startsWith("scala3-library_3") || n.startsWith("scala-library")
      }

    val (initialCompilerJars, initialPcJars) = resolveScalaToolchain(initialScala)

    val kernelClasspath = sys.env
      .get("NOTEBOOK_KERNEL_CLASSPATH") // dev override, set by ./mill server.run
      .orElse(ownClasspathWithKernel) // installed: the kernel is on our own classpath
      .getOrElse(
        sys.error(
          "cannot locate the kernel as a jar or class directory on this server's classpath: " +
            "set NOTEBOOK_KERNEL_CLASSPATH, or run ./mill server.run / an installed notebook"
        )
      )
    val kernel =
      KernelClient(
        kernelClasspath,
        depsClasspath,
        initialCompilerJars.getOrElse(Nil),
        initialOpts,
        workDir = Some(kernelWorkDir)
      )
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

    // custom-version stdlib replaces the default one so the pc reads a single,
    // matching stdlib TASTy
    def pcBaseCp(compiler: Option[Seq[Path]], deps: Seq[Path]): Seq[Path] =
      def isStdlibJar(p: Path): Boolean =
        val n = p.getFileName.toString
        n.startsWith("scala3-library") || n.startsWith("scala-library")
      val rest = scalaRuntimeCp ++ deps ++ kernelCpEntries
      if compiler.isDefined then libraryJarsOf(compiler) ++ rest.filterNot(isStdlibJar)
      else rest

    val pc = PcService(pcBaseCp(initialCompilerJars, depsClasspath), initialOpts)
    if initialScala.isDefined then
      pc.updateToolchain(
        pcBaseCp(initialCompilerJars, depsClasspath),
        initialPcJars, initialCompilerJars, initialOpts, initialScala
      )

    // hot toolchain reload: re-resolve and restart kernel + pc when the
    // workspace's `//> using` deps/scala/options change — no server restart
    val onToolchainChanged: (Vector[String], Option[String], Vector[String]) => Unit =
      (coords, scalaV, options) =>
        println(s"[server] toolchain changed: deps=${coords.mkString(",")} scala=${scalaV.getOrElse("(default)")} options=${options.mkString(" ")}")
        try
          val (compilerJars, pcJars) = resolveScalaToolchain(scalaV)
          resolveDeps(coords) match
            case None => // failure surfaced via directive diagnostics; keep previous toolchain
              System.err.println("[server] keeping previous toolchain (dependency resolution failed)")
            case Some(resolved0) =>
              val resolved = resolved0 ++ bspClasspath
              kernel.updateToolchain(resolved, compilerJars.getOrElse(Nil), options)
              pc.updateToolchain(pcBaseCp(compilerJars, resolved), pcJars, compilerJars, options, scalaV)
              println(s"[server] kernel restarted (scala ${scalaV.getOrElse("default")})")
        catch
          case NonFatal(e) =>
            System.err.println(s"[server] toolchain resolution failed (keeping previous): $e")

    val hub = EventHub()
    kernel.onStdout = (id, chunk) => hub.publish(WsEvent.CellStdout(id, chunk))
    val service =
      WorkspaceService(
        filePath, kernel, pc, workspace, onToolchainChanged, hub.publish, worksheetText,
        workDir = Some(kernelWorkDir)
      )
    // inputs from disk: `watch(path)` vars are written when their path changes
    locally {
      val t = Thread(
        () =>
          while true do
            try
              Thread.sleep(500)
              service.pollWatches()
            catch
              case _: InterruptedException => ()
              case NonFatal(e)             => System.err.println(s"[server] path watcher: $e"),
        "var-path-watcher"
      )
      t.setDaemon(true)
      t.start()
    }
    if worksheetText.isDefined then
      println(s"[server] worksheet script: saving writes cells back into $fileName; watching it for outside edits (--watch ${watchMode.toString.toLowerCase})")
      WorksheetWatcher(filePath, service, watchMode).start()
    // cross-cell context for completions/hover/diagnostics comes from sources
    // + the persisted DAG, so it works before anything has been evaluated
    pc.contextProvider = service.probeContext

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
        Right(
          compilerDiags.copy(items =
            compilerDiags.items
              ++ DuplicateNames.diagnostics(service.duplicateNames(r.id, r.source))
              ++ DepWarnings.check(r.source, ScalaVersion)
              ++ DirectiveDiagnostics.check(r.source, status.scalaError, status.depsError)
          )
        )
      },
      Api.completeDep.serverLogic[Identity](r =>
        val (from, completions) = DepResolver.completeDep(r.input, ScalaVersion)
        Right(DepCompleteResponse(from, completions))
      ),
      Api.ping.serverLogic[Identity](_ => Right(PingResponse(kernel.isAlive, serverStartMs))),
      Api.slice.serverLogic[Identity](r => service.slice(r)),
      Api.cancel.serverLogic[Identity](r => Right(CancelResponse(service.cancel(r.id)))),
      Api.restartKernel.serverLogic[Identity](_ =>
        try Right(service.restartKernel())
        catch case NonFatal(e) => Left(s"restart failed: $e")
      ),
      Api.save.serverLogic[Identity](_ =>
        try Right(service.save())
        catch case NonFatal(e) => Left(s"save failed: $e")
      ),
      Api.setWidget.serverLogic[Identity](r => service.setWidget(r.id, r.value))
    )

    // server-push channel: every event the hub publishes streams to each
    // connected client. Incoming frames are urgent commands (cancel, kernel
    // restart) — they ride the socket because a browser may queue such a POST
    // behind the very run it interrupts on a shared HTTP connection. A client
    // disconnect completes the incoming flow, which tears down the outgoing
    // side (propagateDoneLeft) and unsubscribes.
    val events: ServerEndpoint[OxStreams & WebSockets, Identity] =
      endpoint.get
        .in("api" / "events")
        .out(
          webSocketBody[String, CodecFormat.TextPlain, String, CodecFormat.TextPlain](OxStreams)
        )
        .serverLogicSuccess[Identity] { _ => (in: Flow[String]) =>
          val commands = in
            .map { text =>
              try
                readFromString[WsCommand](text) match
                  case WsCommand.CancelCell(id)     => service.cancel(id)
                  case WsCommand.RestartKernel      => service.restartKernel()
                  case WsCommand.SetWidget(id, v)   =>
                    // latest-wins coalescing off the lane: recording the value
                    // returns immediately, so rapid drag ticks (and a cancel
                    // behind them) never queue behind the cascade they trigger;
                    // result states stream back as ordinary CellUpdated events
                    service.setWidgetAsync(id, v)
              catch case NonFatal(_) => () // unknown command: ignore
              ()
            }
            .drain()
          val out = Flow.usingEmit[String] { emit =>
            val q = hub.subscribe()
            try
              while true do emit(q.take())
            finally hub.unsubscribe(q)
          }
          commands.merge(out, propagateDoneLeft = true)
        }

    val indexHtml = readResource("/index.html")
    val index = endpoint.get
      .in("")
      .out(htmlBodyUtf8)
      .serverLogic[Identity](_ => Right(indexHtml))

    val static: List[ServerEndpoint[Any, Identity]] =
      staticRoute("assets", "NOTEBOOK_UI_ASSETS", probe = "assets/main.js") ++
        staticRoute("vendor", "NOTEBOOK_UI_VENDOR", probe = "vendor/codemirror.js")

    println(s"[server] listening on http://localhost:$port")
    // runs can legitimately take minutes (dependency + toolchain downloads,
    // kernel restarts); the default netty request timeout would 503 them
    val nettyConfig =
      import scala.concurrent.duration.*
      sttp.tapir.server.netty.NettyConfig.default.requestTimeout(15.minutes)
    NettySyncServer(nettyConfig)
      .port(port)
      .addEndpoints((api ++ static :+ index :+ events): List[ServerEndpoint[OxStreams & WebSockets, Identity]])
      .startAndWait()

  private def loadWorkspace(filePath: Path): Workspace =
    if Files.isRegularFile(filePath) then
      WorkspaceFormat.parse(Files.readString(filePath, StandardCharsets.UTF_8)) match
        // notebooks saved while widgets were managed cells carry those cells;
        // a var's control is no longer a cell of the notebook
        case Right(ws) => ws.cells.filter(_.managedBy.isDefined).foldLeft(ws)((w, c) => w.removeCell(c.id))
        case Left(err) => sys.error(s"cannot parse $filePath: $err")
    else defaultWorkspace(filePath)

  private def defaultWorkspace(filePath: Path): Workspace =
    val name = filePath.getFileName.toString.stripSuffix(WorkspaceFormat.Suffix)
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

  /** The classpath this server runs on, if the kernel is on it — which it
    * is in every distributed form: the assembly jar (one entry), and the thin
    * `notebook-cli` jar started by a coursier launcher (that jar plus each
    * dependency jar from the coursier cache). A launcher may load the
    * application through its own class loader and leave `java.class.path`
    * naming only the launcher, so the loader chain is read first.
    */
  private def ownClasspathWithKernel: Option[String] =
    val kernelMain = "notebook/kernel/KernelMain.class"
    def chain(l: ClassLoader): List[ClassLoader] =
      if l == null then Nil else l :: chain(l.getParent)
    val fromLoaders = chain(getClass.getClassLoader).reverse.flatMap {
      case u: java.net.URLClassLoader => u.getURLs.toList
      case _                          => Nil
    }.filter(_.getProtocol == "file").map(u => Paths.get(u.toURI))
    val fromProperty = sys.props
      .get("java.class.path")
      .toList
      .flatMap(_.split(java.io.File.pathSeparator))
      .filter(_.nonEmpty)
      .map(p => Paths.get(p).toAbsolutePath)
    val entries = (fromLoaders ++ fromProperty).distinct.filter(Files.exists(_))
    // the kernel must be in one of them as a plain jar or class directory: a
    // jar nested inside a launcher cannot go on `java -cp`
    def holdsKernel(entry: Path): Boolean =
      if Files.isDirectory(entry) then Files.exists(entry.resolve(kernelMain))
      else
        try
          val jar = java.util.jar.JarFile(entry.toFile)
          try jar.getEntry(kernelMain) != null
          finally jar.close()
        catch case NonFatal(_) => false
    Option.when(entries.exists(holdsKernel))(entries.mkString(java.io.File.pathSeparator))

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
