package notebook.api

import scala.NamedTuple.AnyNamedTuple
import scala.quoted.*

import scalanotation.{ReadWriter, Readers, Writers}
import steps.result.Result

/** A reactive variable: the one kind of state a notebook has.
  *
  * {{{
  * val counter    = reactive(0)                 // just state
  * val bucketSize = slider(10, 500, 100)        // state the reader edits
  * val paste      = form((file = field.text("day01"), body = field.textArea()))
  * }}}
  *
  * It is always declared as a `val`, so the name other code uses is defined
  * right there in the source — and its type must have a SON `ReadWriter`,
  * which is how a notebook saves it, restores it, and knows when a result
  * computed from it is still current.
  *
  * Reading and writing:
  *
  *  - [[get]]     — the value. In a notebook the cell that reads it re-runs
  *                  when the value CHANGES.
  *  - [[updated]] — `Some(value)` when the cell is running because the var
  *                  was just written (by a control, by code, by the notebook
  *                  itself), else `None`. The cell re-runs on EVERY write.
  *  - [[peek]]    — the value, without re-running on anything.
  *  - [[set]] / [[update]] — write it.
  *
  * Outside a notebook a var is simply a holder of its initial value: `get`
  * and `peek` return it, `set` assigns it, and `updated` is always `None` —
  * nothing is ever submitted to a script.
  */
class Var[A] private[api] (val name: String, initial: Option[A]):
  private var local: A = initial.getOrElse(null.asInstanceOf[A])
  private def host: Option[Host] = if initial.isEmpty then NotebookHost.current else None

  def get: A = host.fold(local)(_.get(name).asInstanceOf[A])
  def peek: A = host.fold(local)(_.peek(name).asInstanceOf[A])
  def updated: Option[A] = host.flatMap(_.updated(name)).asInstanceOf[Option[A]]

  /** Write the var. In a notebook the write reaches the cells that read it
    * after the running cell and its dependents have finished, and counts as
    * an update like any other writer's — so a cell that reacts to
    * [[updated]] and then writes the var runs once more, and must not write
    * it again unconditionally.
    */
  def set(value: A): Unit = host match
    case Some(h) => h.set(name, value)
    case None    => local = value

  def update(f: A => A): Unit = set(f(peek))

  override def toString: String = s"$name = $peek"

/** A var holding a named tuple, read through its field names:
  * `paste.file`, `paste.body`. Each read is of the current state.
  */
final class FormVar[T <: AnyNamedTuple] private[api] (
    name: String,
    initial: Option[T],
    fieldNames: Vector[String]
) extends Var[T](name, initial), Selectable:
  type Fields = T
  def selectDynamic(field: String): Any =
    get.asInstanceOf[Product].productElement(fieldNames.indexOf(field))

/** One field of a [[form]]: how it is edited, and its default. (Not named
  * `Field`: on a case-insensitive file system its class file would collide
  * with the `field` object's.)
  */
final class FormInput[A](val control: Control, val default: A)

/** FormInput descriptions for [[form]] — the same editors as the standalone
  * vars, but describing a field instead of declaring a var.
  */
object field:
  def text(default: String = ""): FormInput[String] = FormInput(Control.Text, default)
  /** multi-line: for text whose line breaks matter */
  def textArea(default: String = ""): FormInput[String] = FormInput(Control.TextArea, default)
  def select(options: Seq[String], default: String = ""): FormInput[String] =
    FormInput(Control.Select(options.toVector), Var.choice(options, default))
  def slider(min: Int, max: Int, default: Int, step: Int = 1): FormInput[Int] =
    FormInput(Control.Slider(min, max, step.max(1)), default.max(min).min(max))

object Var:
  /** `default` if it is one of the options, else the first (or `""`). */
  def choice(options: Seq[String], default: String): String =
    if options.contains(default) then default else options.headOption.getOrElse("")

  /** Used by the expansions of `reactive`, `slider`, … — not for direct use. */
  def declare[A](name: String, control: Option[Control], init: => A)(using rw: ReadWriter[A]): Var[A] =
    register(name, control, () => init) match
      case Some(local) => new Var[A](name, Some(local))
      case None        => new Var[A](name, None)

  def declareForm[T <: AnyNamedTuple](name: String, fieldNames: List[String], fields: Product)(using
      rw: ReadWriter[T]
  ): FormVar[T] =
    val described = fields.productIterator.map(_.asInstanceOf[FormInput[?]]).toVector
    val control = Control.Form(fieldNames.toVector.zip(described.map(_.control)))
    def defaults: T = Tuple.fromArray(described.map(_.default.asInstanceOf[Object]).toArray).asInstanceOf[T]
    register[T](name, Some(control), () => defaults) match
      case Some(local) => new FormVar[T](name, Some(local), fieldNames.toVector)
      case None        => new FormVar[T](name, None, fieldNames.toVector)

  /** With a host: hand it the var (None — the host holds the state).
    * Without: the initial value, to be held locally.
    */
  private def register[A](name: String, control: Option[Control], init: () => A)(using
      rw: ReadWriter[A]
  ): Option[A] =
    NotebookHost.current match
      case Some(host) =>
        host.declare(
          name,
          control,
          init,
          value => Writers.write(value.asInstanceOf[A]),
          text =>
            try
              Readers.readAs[A](text) match
                case Result.Ok(v)  => Some(v)
                case Result.Err(_) => None
            catch case scala.util.control.NonFatal(_) => None
        )
        None
      case None => Some(init())

  /** A number that changes whenever the file or directory at `path` does:
    * for a file its modification time, for a directory a mix of its entries'
    * names and times. `0` when there is nothing there.
    */
  def stamp(path: String): Long =
    import java.nio.file.{Files, Paths}
    try
      val p = Paths.get(path)
      if Files.isDirectory(p) then
        val entries = Files.list(p)
        try
          var acc = 17L
          entries.forEach { e =>
            acc = acc * 31 + e.getFileName.toString.hashCode
            acc = acc * 31 + (try Files.getLastModifiedTime(e).toMillis catch case _: Exception => 0L)
          }
          acc
        finally entries.close()
      else if Files.exists(p) then Files.getLastModifiedTime(p).toMillis
      else 0L
    catch case scala.util.control.NonFatal(_) => 0L

  /** The name of the `val` a declaration is the right-hand side of. */
  def valName(using Quotes): Expr[String] =
    import quotes.reflect.*
    def enclosingVal(sym: Symbol): Option[Symbol] =
      if sym.isNoSymbol || sym.isClassDef || sym.isPackageDef then None
      else if sym.isValDef && !sym.flags.is(Flags.Synthetic) && !sym.name.startsWith("macro") then Some(sym)
      else if sym.isDefDef && !sym.flags.is(Flags.Synthetic) && !sym.name.startsWith("macro") then None
      else enclosingVal(sym.owner)
    // (`__`-prefixed vals are a host's own wrappers — the notebook captures a
    // cell's trailing expression as `val __result = …` — not the user's.)
    enclosingVal(Symbol.spliceOwner).filterNot(_.name.startsWith("__")) match
      case Some(v) => Expr(v.name)
      case None =>
        report.errorAndAbort(
          "a reactive var must be declared as a val, so that it has a name: `val size = slider(1, 10, 4)`"
        )
