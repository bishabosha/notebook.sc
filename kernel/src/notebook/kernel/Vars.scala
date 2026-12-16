package notebook.kernel

import scala.collection.mutable
import scala.util.control.NonFatal

import notebook.api.Control
import notebook.core.{FieldSpec, FormField, WidgetSpec}

/** The kernel's store of reactive vars — the host side of `notebook.api`
  * (TODO.md, "Everything is a reactive var").
  *
  * A var is declared by a cell (`val size = slider(1, 10, 4)`); its STATE
  * lives here, keyed by the val's name, and outlives re-runs of every cell
  * including the declaring one. Cells read it through the `notebook.api.Var`
  * the declaration returned:
  *
  *  - `get`     — recorded as a READ: the server re-runs the cell when the
  *                value changes;
  *  - `updated` — recorded as an OBSERVATION: the server re-runs the cell on
  *                every write, and the call answers `Some(value)` during the
  *                transaction of a write to this var;
  *  - `peek`    — neither.
  *
  * Every var's type has a SON `ReadWriter`: the serialized value is what the
  * server saves, hands back to a new session ([[seed]]), and folds into the
  * hashes of the cells that read the var.
  *
  * A var with a [[Control]] is edited in the browser. The browser speaks the
  * widgets' WIRE encoding (a select's choice, a slider's number, a form's
  * `name=value` lines), not SON; [[toWire]] / [[fromWire]] convert, using
  * the control to know the value's shape.
  */
object Vars:

  private final class Entry(
      var value: Any,
      var default: Any,
      var control: Option[Control],
      var write: Any => String,
      var read: String => Option[Any]
  )

  private val store = mutable.LinkedHashMap.empty[String, Entry]
  // saved values handed over by the server for this session, by var name
  private val seeds = mutable.Map.empty[String, String]

  // --- what the current evaluation did ---
  private val writeLog = mutable.LinkedHashSet.empty[String] // changed the value
  private val touchLog = mutable.LinkedHashSet.empty[String] // wrote, changed or not
  private val readLog = mutable.LinkedHashSet.empty[String]
  private val observeLog = mutable.LinkedHashSet.empty[String]
  private val declLog = mutable.LinkedHashSet.empty[String]
  private val valueLog = mutable.LinkedHashSet.empty[String] // declared or changed

  /** What the server threads into every evaluation of a var's write
    * transaction, as the cascade's trigger.
    */
  def triggerOf(name: String): String = s"var:$name"

  // the kernel hosts `notebook.api`: from here on every var's state is ours
  notebook.api.NotebookHost.install(new notebook.api.Host:
    def declare(name: String, control: Option[Control], init: () => Any, write: Any => String, read: String => Option[Any]): Unit =
      Vars.declare(name, control, init, write, read)
    def get(name: String): Any = { readLog += name; entry(name).value }
    def peek(name: String): Any = entry(name).value
    def updated(name: String): Option[Any] =
      observeLog += name
      if EvalContext.trigger.contains(triggerOf(name)) then Some(entry(name).value) else None
    def set(name: String, value: Any): Unit = Vars.set(name, value)
  )

  /** Touching the object installs the host; the evaluator does so before any
    * cell runs.
    */
  def ensureHosting(): Unit = ()

  private def entry(name: String): Entry =
    store.getOrElse(
      name,
      throw IllegalStateException(s"reactive var '$name' is not declared in this session — run its declaring cell first")
    )

  private def declare(name: String, control: Option[Control], init: () => Any, write: Any => String, read: String => Option[Any]): Unit =
    require(name.matches("[A-Za-z_][A-Za-z0-9_]*"), s"a reactive var's name must be a plain identifier: '$name'")
    require(!declLog(name), s"reactive var '$name' is declared twice in one cell")
    store.get(name) match
      case None =>
        // a saved value wins over the initializer, once per session
        val default = init()
        val restored = seeds.remove(name).flatMap(text => read(text)).filter(valid(control, _))
        store(name) = Entry(restored.getOrElse(default), default, control, write, read)
      case Some(e) =>
        // Re-declared (its cell re-ran). The state survives, unless it no
        // longer fits: the type changed (the new codec cannot write the old
        // value), the editor no longer allows it (an option went away), or
        // the declared default itself changed — which is how a declaration
        // deliberately moves a control (`select(files, default = justWritten)`).
        val fits = (try { write(e.value); true } catch case NonFatal(_) => false) && valid(control, e.value)
        val default = if control.isDefined || !fits then init() else e.default
        if !fits || default != e.default then e.value = default
        e.default = default
        e.control = control
        e.write = write
        e.read = read
    declLog += name
    valueLog += name

  private def set(name: String, value: Any): Unit =
    val e = entry(name)
    val changed =
      try e.value != value
      catch case NonFatal(_) => true // unequatable values always propagate
    e.value = value
    touchLog += name
    if changed then
      writeLog += name
      valueLog += name

  /** Is `value` something this editor could hold? */
  private def valid(control: Option[Control], value: Any): Boolean = control match
    case Some(Control.Select(options))    => options.contains(value)
    case Some(Control.Slider(min, max, _)) => value match
        case n: Int => n >= min && n <= max
        case _      => false
    case _ => true

  // --- the browser's wire encoding ---

  private def scalarToWire(value: Any): String = String.valueOf(value)

  private def scalarFromWire(control: Control, wire: String): Option[Any] = control match
    case Control.Slider(_, _, _) | Control.Button(_) => wire.toIntOption
    case Control.Watch(_)                            => wire.toLongOption
    case _                                           => Some(wire)

  private def toWire(e: Entry): String = e.control match
    case Some(Control.Form(fields)) =>
      WidgetSpec.encodeFields(
        fields.map(_._1).zip(e.value.asInstanceOf[Product].productIterator.map(scalarToWire))
      )
    case _ => scalarToWire(e.value)

  private def fromWire(e: Entry, wire: String): Option[Any] = e.control match
    case Some(Control.Form(fields)) =>
      val got = WidgetSpec.decodeFields(wire)
      val current = e.value.asInstanceOf[Product].productIterator.toVector
      val values = fields.zip(current).map { case ((name, control), now) =>
        got.get(name).flatMap(scalarFromWire(control, _)).getOrElse(now)
      }
      Some(Tuple.fromArray(values.map(_.asInstanceOf[Object]).toArray))
    case Some(control) => scalarFromWire(control, wire)
    case None          => None

  /** The control as the UI's widget spec (defaults are the declared ones). */
  private def specOf(e: Entry): Option[WidgetSpec] =
    def field(control: Control, default: Any): Option[FieldSpec] = control match
      case Control.Select(options)      => Some(FieldSpec.Select(options, scalarToWire(default)))
      case Control.Text                 => Some(FieldSpec.TextInput(scalarToWire(default)))
      case Control.TextArea             => Some(FieldSpec.TextArea(scalarToWire(default)))
      case Control.Slider(min, max, st) => Some(FieldSpec.IntSlider(min, max, st, default.asInstanceOf[Int]))
      case _                            => None
    e.control.flatMap {
      case Control.Button(label) => Some(WidgetSpec.Button(label))
      case Control.Watch(_)      => None
      case Control.Form(fields) =>
        val defaults = e.default.asInstanceOf[Product].productIterator.toVector
        val specs = fields.zip(defaults).flatMap { case ((name, control), d) => field(control, d).map(FormField(name, _)) }
        Some(WidgetSpec.Form(specs))
      case scalar => field(scalar, e.default).map(FieldSpec.widen)
    }

  // --- the server's side of the conversation ---

  final case class Declared(name: String, control: Option[WidgetSpec], watch: Option[String])
  final case class Value(name: String, son: String, wire: String)

  private[kernel] def seed(values: Iterable[(String, String)]): Unit = seeds ++= values

  /** A write from outside the kernel — the browser's control, or the server
    * for a watched path. None when the var is unknown or the text does not
    * fit; else whether the value changed, and the new value.
    */
  private[kernel] def setFromWire(name: String, wire: String): Option[(Boolean, Value)] =
    for
      e <- store.get(name)
      value <- fromWire(e, wire)
    yield
      val changed = try e.value != value catch case NonFatal(_) => true
      e.value = value
      (changed, valueOf(name, e))

  private def valueOf(name: String, e: Entry): Value =
    Value(name, try e.write(e.value) catch case NonFatal(_) => "", toWire(e))

  private[kernel] def begin(): Unit =
    Seq(writeLog, touchLog, readLog, observeLog, declLog, valueLog).foreach(_.clear())

  private def drain(log: mutable.LinkedHashSet[String]): Vector[String] =
    val names = log.toVector
    log.clear()
    names

  private[kernel] def endWrites(): Vector[String] = drain(writeLog)
  private[kernel] def endTouches(): Vector[String] = drain(touchLog)
  private[kernel] def endReads(): Vector[String] = drain(readLog)
  private[kernel] def endObserves(): Vector[String] = drain(observeLog)
  private[kernel] def endDeclared(): Vector[Declared] =
    drain(declLog).flatMap { name =>
      store.get(name).map { e =>
        Declared(name, specOf(e), e.control.collect { case Control.Watch(path) => path })
      }
    }
  private[kernel] def endValues(): Vector[Value] =
    drain(valueLog).flatMap(name => store.get(name).map(valueOf(name, _)))

  /** Kernel reset: all session state is gone, including var values. */
  private[kernel] def clear(): Unit =
    store.clear()
    seeds.clear()
    begin()
