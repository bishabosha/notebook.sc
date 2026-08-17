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
  * Cross-cell awareness: after each kernel evaluation the service learns which
  * wrapper object owns each binding and where its classfiles live. Requests
  * wrap the cell source in the same imports the kernel would generate, so
  * `points.` completes from another cell's `val points`, and positions are
  * shifted back into cell coordinates on the way out.
  */
final class PcService(initialClasspath: Seq[Path]):

  private var baseClasspath: Seq[Path] = initialClasspath
  private var owners: Map[String, (CellId, String)] = Map.empty // name -> (cell, object)
  private var outputDirs: Vector[Path] = Vector.empty
  private var pc: PresentationCompiler = create()

  /** Swap the base classpath (e.g. after dependency changes) and rebuild. */
  def updateBaseClasspath(cp: Seq[Path]): Unit = synchronized {
    baseClasspath = cp
    pc.shutdown()
    pc = create()
  }

  private def create(): PresentationCompiler =
    ScalaPresentationCompiler()
      .newInstance(
        "notebook-workspace",
        (baseClasspath ++ outputDirs).asJava,
        List("-experimental").asJava // match the kernel's cell compilation
      )

  /** Called after each successful kernel evaluation. */
  def updateContext(id: CellId, objectName: String, outputDir: String, bindings: Seq[String]): Unit =
    synchronized {
      owners = owners.filterNot((_, v) => v._1 == id) ++ bindings.map(_ -> (id, objectName))
      val dir = Paths.get(outputDir)
      if !outputDirs.contains(dir) && Files.isDirectory(dir) then
        outputDirs :+= dir
        pc.shutdown()
        pc = create()
    }

  def removeCell(id: CellId): Unit = synchronized {
    owners = owners.filterNot((_, v) => v._1 == id)
  }

  def complete(req: CompletionRequest): CompletionResponse =
    val (text, delta) = wrap(req.id, req.source)
    try
      val list = synchronized(pc)
        .complete(offsetParams(req.id, text, req.offset + delta))
        .get(10, TimeUnit.SECONDS)
      CompletionResponse(
        list.getItems.asScala.iterator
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
    val (text, delta) = wrap(req.id, req.source)
    try
      val result = synchronized(pc)
        .hover(offsetParams(req.id, text, req.offset + delta))
        .get(10, TimeUnit.SECONDS)
      HoverResponse(result.toScala.flatMap(_.signature().toScala))
    catch case NonFatal(_) => HoverResponse(None)

  /** Error/warning squiggles via a typer-only compile of the wrapped source.
    * (The presentation compiler's `didChange` does not report diagnostics for
    * Scala 3, so we run the real frontend — exact spans, same classpath.)
    */
  def diagnostics(req: DiagnosticsRequest): DiagnosticsResponse =
    val (text, delta) = wrap(req.id, req.source)
    try
      val dir = Files.createTempDirectory("notebook-pc-diag")
      try
        val src = dir.resolve("probe.scala")
        Files.writeString(src, text)
        val classpath = synchronized((baseClasspath ++ outputDirs)).mkString(java.io.File.pathSeparator)
        val reporter = new DiagReporter
        dotty.tools.dotc.Driver().process(
          Array(
            "-d", dir.toString,
            "-classpath", classpath,
            "-Ystop-after:typer",
            "-experimental",
            "-color:never",
            src.toString
          ),
          reporter
        )
        val items = reporter.collected.iterator
          .filter(_.pos.exists)
          .map { d =>
            val from = (d.pos.span.start - delta).max(0).min(req.source.length)
            val to = (d.pos.span.end - delta).max(from).min(req.source.length)
            val severity = d.level match
              case dotty.tools.dotc.interfaces.Diagnostic.ERROR   => "error"
              case dotty.tools.dotc.interfaces.Diagnostic.WARNING => "warning"
              case _                                              => "info"
            Diag(from, to, severity, d.msg.message)
          }
          .filter(d => d.to > 0 || d.from == 0) // drop diags entirely in the synthetic header
          .toVector
        DiagnosticsResponse(items)
      finally
        try
          Files.walk(dir).sorted(java.util.Comparator.reverseOrder).forEach(p => Files.deleteIfExists(p))
        catch case NonFatal(_) => ()
    catch case NonFatal(_) => DiagnosticsResponse(Vector.empty)

  def shutdown(): Unit = synchronized(pc).shutdown()

  // --- internals ---

  /** Wrap a cell source with imports of every binding owned by other cells,
    * mirroring the kernel's wrapper. Returns the wrapped text and the offset
    * delta of the cell source within it.
    */
  private def wrap(id: CellId, source: String): (String, Int) =
    val importLines = synchronized {
      owners.toVector
        .filter((_, v) => v._1 != id)
        .groupBy((_, v) => v._2)
        .toVector
        .sortBy(_._1)
        .map((obj, names) => s"import $obj.{${names.map(_._1).sorted.mkString(", ")}}")
    }
    val sanitized = id.map(c => if c.isLetterOrDigit then c else '_')
    val header = s"object PcProbe_$sanitized {\n" +
      (if importLines.isEmpty then "" else importLines.mkString("", "\n", "\n"))
    (header + source + "\n}\n", header.length)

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
