package notebook.server

import java.net.URI
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.{CompletableFuture, CompletionStage, TimeUnit}

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import dotty.tools.pc.ScalaPresentationCompiler
import scala.meta.pc.{CancelToken, OffsetParams, PresentationCompiler}

import notebook.core.*

/** Interactive compiler features (completions, hover, diagnostics) using
  * scala3-presentation-compiler directly — the same engine Metals embeds, but
  * in-process and pointed at the workspace's resolved classpath.
  *
  * Cross-cell awareness is purely source-based: requests wrap the cell in the
  * sources of its transitive DAG dependencies (via [[contextProvider]]), so
  * `points.` completes from another cell's `val points` even when nothing has
  * been evaluated yet (e.g. a freshly loaded cached workspace), and upstream
  * edits are visible to dependents immediately. Positions are shifted back
  * into cell coordinates on the way out, and diagnostics inside the inlined
  * context are dropped — they belong to their own cells.
  */
final class PcService(
    initialClasspath: Seq[Path],
    initialOptions: Seq[String] = Nil
):

  private var baseClasspath: Seq[Path] = initialClasspath
  private var scalacOpts: Seq[String] = initialOptions
  private var pcJars: Option[Seq[Path]] = None // custom `using scala` version
  private var diagCompilerJars: Option[Seq[Path]] = None
  private var customVersion: Option[String] = None
  private var isolatedScalac: Option[Isolated.Scalac] = None
  private var pc: PresentationCompiler = create()

  /** Context sources for a cell's probe (recorded DAG dependencies plus
    * name-resolved definers of what the live source references); wired to the
    * workspace service after construction.
    */
  @volatile var contextProvider: (CellId, String) => Vector[String] = (_, _) => Vector.empty

  /** Swap classpath / Scala version / flags (deps or directives changed). */
  def updateToolchain(
      cp: Seq[Path],
      customPcJars: Option[Seq[Path]],
      customCompilerJars: Option[Seq[Path]],
      options: Seq[String],
      scalaVersion: Option[String]
  ): Unit = synchronized {
    baseClasspath = cp
    pcJars = customPcJars
    diagCompilerJars = customCompilerJars
    scalacOpts = options
    customVersion = scalaVersion
    isolatedScalac = None
    pc.shutdown()
    pc = create()
  }

  // old compilers reject the -experimental flag entirely
  private def experimentalOk: Boolean =
    customVersion.forall(v => VersionOrder.compare(v, "3.4.0") >= 0)

  private def effectiveOptions: Seq[String] =
    (if experimentalOk then Seq("-experimental") else Seq.empty) ++ scalacOpts

  private def create(): PresentationCompiler =
    val impl = pcJars match
      case Some(jars) =>
        try Isolated.presentationCompiler(jars)
        catch
          case NonFatal(e) =>
            System.err.println(s"[server] failed to load custom presentation compiler: $e")
            ScalaPresentationCompiler()
      case None => ScalaPresentationCompiler()
    impl.newInstance(
      "notebook-workspace",
      baseClasspath.asJava,
      effectiveOptions.asJava
    )

  def complete(req: CompletionRequest): CompletionResponse =
    val probe = probeOf(req.id, req.source)
    try
      val list = synchronized(pc)
        .complete(offsetParams(req.id, probe.text, probe.toProbe(req.offset)))
        .get(10, TimeUnit.SECONDS)
      CompletionResponse(
        list.getItems.asScala.iterator
          .filterNot(i => Option(i.getLabel).exists(_.startsWith("__result")))
          .take(50)
          .map { item =>
            CompletionItem(
              label = item.getLabel,
              insert = insertTextOf(item),
              detail = Option(item.getDetail).getOrElse(""),
              kind = Option(item.getKind).map(_.toString).getOrElse("")
            )
          }
          .toVector
      )
    catch case NonFatal(_) => CompletionResponse(Vector.empty)

  def hover(req: HoverRequest): HoverResponse =
    val probe = probeOf(req.id, req.source)
    try
      val result = synchronized(pc)
        .hover(offsetParams(req.id, probe.text, probe.toProbe(req.offset)))
        .get(10, TimeUnit.SECONDS)
      HoverResponse(result.toScala.flatMap(_.signature().toScala))
    catch case NonFatal(_) => HoverResponse(None)

  /** Error/warning squiggles via a typer-only compile of the wrapped source.
    * (The presentation compiler's `didChange` does not report diagnostics for
    * Scala 3, so we run the real frontend — exact spans, same classpath.)
    */
  def diagnostics(req: DiagnosticsRequest): DiagnosticsResponse =
    val probe = probeOf(req.id, req.source)
    try
      val dir = Files.createTempDirectory("notebook-pc-diag")
      try
        val src = dir.resolve("probe.scala")
        Files.writeString(src, probe.text)
        val classpath = synchronized(baseClasspath).mkString(java.io.File.pathSeparator)
        val args =
          Vector("-d", dir.toString, "-classpath", classpath, "-Ystop-after:typer")
            ++ effectiveOptions ++ Vector("-color:never", src.toString)

        // raw (message, severity, startOffset, endOffset) from whichever
        // compiler matches the workspace's Scala version
        val raw: Vector[(String, String, Int, Int)] = synchronized(diagCompilerJars) match
          case Some(jars) =>
            val scalac = synchronized {
              isolatedScalac.getOrElse {
                val s = Isolated.Scalac(jars)
                isolatedScalac = Some(s)
                s
              }
            }
            scalac.compile(args.toArray).filter(_.hasPos).map(d => (d.message, d.severity, d.start, d.end))
          case None =>
            val reporter = new DiagReporter
            dotty.tools.dotc.Driver().process(args.toArray, reporter)
            reporter.collected.toVector.filter(_.pos.exists).map { d =>
              val severity = d.level match
                case dotty.tools.dotc.interfaces.Diagnostic.ERROR   => "error"
                case dotty.tools.dotc.interfaces.Diagnostic.WARNING => "warning"
                case _                                              => "info"
              (d.msg.message, severity, d.pos.span.start, d.pos.span.end)
            }

        val items = raw
          // inlined-context diags belong to their own cells
          .filter((_, _, _, end) => end >= probe.cellRegionStart)
          .map { (message, severity, start, end) =>
            val from = probe.toCell(start)
            val to = probe.toCell(end).max(from)
            Diag(from, to, severity, message)
          }
          .toVector
        DiagnosticsResponse(items)
      finally
        try
          Files.walk(dir).sorted(java.util.Comparator.reverseOrder).forEach(p => Files.deleteIfExists(p))
        catch case NonFatal(_) => ()
    catch case NonFatal(_) => DiagnosticsResponse(Vector.empty)

  def shutdown(): Unit = synchronized(pc).shutdown()

  // --- internals ---

  /** The probe text plus bidirectional position mapping between cell and
    * probe coordinates. The mapping is non-trivial because the trailing
    * expression is rewritten to `val __result = (...)` exactly as the kernel
    * compiles it — otherwise the probe would warn "a pure expression does
    * nothing in statement position" for perfectly captured results.
    */
  private final class Probe(
      val text: String,
      headerLen: Int,
      rewrite: Option[(Int, Int)], // trailing-expression span in cell coords
      cellLen: Int
  ):
    private val prefixLen = Probe.ResultPrefix.length
    private val suffixLen = Probe.ResultSuffix.length

    def toProbe(cellPos: Int): Int =
      val p = cellPos.max(0).min(cellLen)
      headerLen + (rewrite match
        case None => p
        case Some((start, end)) =>
          if p < start then p
          else if p <= end then p + prefixLen
          else p + prefixLen + suffixLen
      )

    def toCell(probePos: Int): Int =
      val q = probePos - headerLen
      val mapped = rewrite match
        case None => q
        case Some((start, end)) =>
          if q < start then q
          else if q < start + prefixLen then start
          else if q <= end + prefixLen then q - prefixLen
          else if q <= end + prefixLen + suffixLen then end
          else q - prefixLen - suffixLen
      mapped.max(0).min(cellLen)

    /** probe offset of the first cell character, for region filtering */
    def cellRegionStart: Int = headerLen

  private object Probe:
    val ResultPrefix = "val __result = (\n"
    val ResultSuffix = "\n)"

  private def probeOf(id: CellId, source: String): Probe =
    val upstream = contextProvider(id, source)
    val sanitized = id.map(c => if c.isLetterOrDigit then c else '_')
    val header = s"object PcProbe_$sanitized {\n" +
      (if upstream.isEmpty then "" else upstream.mkString("", "\n", "\n"))
    val rewrite = LastExpr.span(source)
    val body = rewrite match
      case Some((start, end)) =>
        source.substring(0, start) + Probe.ResultPrefix + source.substring(start, end) +
          Probe.ResultSuffix + source.substring(end)
      case None => source
    Probe(header + body + "\n}\n", header.length, rewrite, source.length)

  private def insertTextOf(item: org.eclipse.lsp4j.CompletionItem): String =
    val fromEdit = Option(item.getTextEdit).flatMap { e =>
      if e.isLeft then Option(e.getLeft.getNewText) else Option(e.getRight.getNewText)
    }
    val raw = fromEdit
      .orElse(Option(item.getInsertText))
      .orElse(Option(item.getFilterText))
      .getOrElse(item.getLabel.takeWhile(c => c.isLetterOrDigit || c == '_'))
    raw.replace("$0", "") // strip snippet placeholder if present

  private def offsetParams(id: CellId, text: String, offset: Int): OffsetParams =
    CellOffsetParams(cellUri(id), text, offset.max(0).min(text.length))

  private def cellUri(id: CellId): URI = URI.create(s"file:///cells/$id.scala")

  extension [A](o: java.util.Optional[A])
    private def toScala: Option[A] = if o.isPresent then Some(o.get) else None

private final class CellOffsetParams(cellUri: URI, cellText: String, cellOffset: Int)
    extends OffsetParams:
  override def uri(): URI = cellUri
  override def text(): String = cellText
  override def offset(): Int = cellOffset
  override def token(): CancelToken = NeverCancelToken

private object NeverCancelToken extends CancelToken:
  override def checkCanceled(): Unit = ()
  override def onCancel(): CompletionStage[java.lang.Boolean] =
    CompletableFuture.completedFuture(java.lang.Boolean.FALSE)

private final class DiagReporter extends dotty.tools.dotc.reporting.Reporter:
  private val buf = scala.collection.mutable.Buffer.empty[dotty.tools.dotc.reporting.Diagnostic]
  def collected: Seq[dotty.tools.dotc.reporting.Diagnostic] = buf.toSeq
  override def doReport(dia: dotty.tools.dotc.reporting.Diagnostic)(using
      dotty.tools.dotc.core.Contexts.Context
  ): Unit = buf += dia
