package notebook.server

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.util.control.NonFatal

import scalanotation.{ReadWriter, Readers, Writers}
import steps.result.Result

/** The companion file of a worksheet-script notebook: its VOLATILE state.
  *
  * Decided 2026-12-01 (TODO.md, "Where the current widget value lives"): a
  * worksheet's source declares each widget's default and is never rewritten
  * by interaction; what the user last chose lives here, beside the file, as
  * one SON expression. Authored, rarely-changing metadata belongs in marker
  * comments in the worksheet instead.
  *
  * The name deliberately does not end in `.sc`/`.scala` — scala-cli would
  * compile it.
  */
object WorksheetState:
  val Suffix = ".state"

  final case class WidgetValue(name: String, value: String) derives ReadWriter
  final case class State(widgets: Vector[WidgetValue]) derives ReadWriter

  def pathFor(worksheet: Path): Path =
    worksheet.resolveSibling(worksheet.getFileName.toString + Suffix)

  def render(values: Vector[(String, String)]): String =
    Writers.writePretty(State(values.map(WidgetValue(_, _))))

  def parse(text: String): Either[String, Map[String, String]] =
    Readers.readAs[State](text) match
      case Result.Ok(state) => Right(state.widgets.map(w => w.name -> w.value).toMap)
      case Result.Err(err)  => Left(err.format)

  /** Widget values by widget name; empty when there is no companion file or
    * it cannot be read (the worksheet then simply opens on its defaults).
    */
  def read(worksheet: Path): Map[String, String] =
    val file = pathFor(worksheet)
    if !Files.isRegularFile(file) then Map.empty
    else
      try
        parse(Files.readString(file, StandardCharsets.UTF_8)) match
          case Right(values) => values
          case Left(err) =>
            System.err.println(s"[server] ignoring unreadable $file: $err")
            Map.empty
      catch
        case NonFatal(e) =>
          System.err.println(s"[server] ignoring unreadable $file: $e")
          Map.empty

  def write(worksheet: Path, values: Vector[(String, String)]): Unit =
    Files.writeString(pathFor(worksheet), render(values) + "\n", StandardCharsets.UTF_8)
