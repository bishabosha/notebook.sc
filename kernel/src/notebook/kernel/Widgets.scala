package notebook.kernel

import scala.quoted.*

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonValueCodec, readFromString, writeToString}

import notebook.core.{FieldSpec, FormField, Plugins, Widget, WidgetSpec}

/** Cell-facing widget declarations. Registering is a runtime side effect of
  * evaluating the cell; the system then materializes a managed cell that
  * *exports* the widget's value under `name`. The declaring cell never sees
  * the value — downstream cells reference `name` like any other binding, so a
  * widget change is an ordinary "that cell's output changed" cascade and the
  * declarer stays off the drag path.
  *
  * {{{
  * notebook.kernel.Widgets.select("category", List("food", "rent"))
  * // a later cell: category.toUpperCase
  * }}}
  */
object Widgets:

  /** A dropdown over `options`; the exported value is the chosen String.
    * The returned handle is the WRITE side (`set` — applied after the
    * writing cell's cascade); readers keep using the exported binding.
    */
  def select(name: String, options: Seq[String], default: String = ""): WidgetHandle[String] =
    val d =
      if default.nonEmpty && options.contains(default) then default
      else options.headOption.getOrElse("")
    WidgetRuntime.register(Widget(name, WidgetSpec.Select(options.toVector, d)))
    WidgetHandle[String](name, identity)

  /** A free-text input; the exported value is the entered String. */
  def text(name: String, default: String = ""): WidgetHandle[String] =
    WidgetRuntime.register(Widget(name, WidgetSpec.TextInput(default)))
    WidgetHandle[String](name, identity)

  /** An integer slider over `[min, max]`; the exported value is the Int. */
  def slider(name: String, min: Int, max: Int, default: Int, step: Int = 1): WidgetHandle[Int] =
    require(min <= max, s"slider '$name': min $min > max $max")
    val d = default.max(min).min(max)
    WidgetRuntime.register(Widget(name, WidgetSpec.IntSlider(min, max, step.max(1), d)))
    WidgetHandle[Int](name, _.toString)

  /** A push button; the exported value is the click count (an Int that
    * bumps on every press — the rare case). The COMMON case is the returned
    * [[ButtonHandle]]: its `pressed` is true exactly when the current
    * cascade was initiated by this button, and referencing the handle alone
    * is enough — a press also re-runs the declaring cell's dependents, so
    * `if saveH.pressed then commit()` works with no count reference.
    */
  def button(name: String, label: String = "apply"): ButtonHandle =
    WidgetRuntime.register(Widget(name, WidgetSpec.Button(label)))
    ButtonHandle(name, WidgetRuntime.managedIdFor(name))

  /** A group of fields submitted atomically as one named-tuple value:
    * {{{
    * Widgets.form("rule")(
    *   Widgets.field.text("pattern"),
    *   Widgets.field.select("category", cats)
    * )
    * // downstream: rule.pattern, rule.category
    * }}}
    * Field edits stay local to the control; only submit sends the change, so
    * dependents re-run exactly once per submission with a consistent
    * snapshot — submit gating without a separate button.
    */
  def form(name: String)(fields: FormField*): FormHandle =
    require(fields.nonEmpty, s"form '$name' needs at least one field")
    fields.foreach(f =>
      require(
        f.name.matches("[A-Za-z_][A-Za-z0-9_]*"),
        s"form field name must be a plain identifier: '${f.name}'"
      )
    )
    val names = fields.map(_.name)
    require(
      names.distinct == names,
      s"form '$name' has duplicate fields: ${names.diff(names.distinct).mkString(", ")}"
    )
    WidgetRuntime.register(Widget(name, WidgetSpec.Form(fields.toVector)))
    FormHandle(name, WidgetRuntime.managedIdFor(name))

  /** A plugin-rendered control (TODO §8): the frontend imports the bundle of
    * `kind`'s plugin id (`"<pluginId>/<name>"`) and mounts it with `config`
    * (JSON); the plugin writes JSON values back, which decode through `T`'s
    * codec into the exported binding:
    * {{{
    * case class Rgb(r: Int, g: Int, b: Int) derives ConfiguredJsonValueCodec
    * Widgets.custom[Rgb]("mix", "potions/mixer", "{}", Rgb(120, 40, 200))
    * // downstream: mix.r
    * }}}
    * Like the other widgets, the value lives in the managed cell's source
    * (`val mix: Rgb = Widgets.fromJson[Rgb]("…")`), so the codec must be
    * resolvable THERE — a `derives` clause, or a given in this cell or
    * above. `T`'s static type is captured and spliced into that source.
    */
  inline def custom[T](name: String, kind: String, config: String, initial: T)(using
      codec: JsonValueCodec[T]
  ): WidgetHandle[T] =
    ${ Widgets.customImpl[T]('name, 'kind, 'config, 'initial, 'codec) }

  private def customImpl[T: Type](
      name: Expr[String],
      kind: Expr[String],
      config: Expr[String],
      initial: Expr[T],
      codec: Expr[JsonValueCodec[T]]
  )(using Quotes): Expr[WidgetHandle[T]] =
    import quotes.reflect.*
    val shown = TypeRepr.of[T].show
    '{ Widgets.registerCustom[T]($name, $kind, $config, ${ Expr(shown) }, $initial)(using $codec) }

  def registerCustom[T](name: String, kind: String, config: String, tpe: String, initial: T)(using
      codec: JsonValueCodec[T]
  ): WidgetHandle[T] =
    Display.checkKind(kind)
    require(Plugins.isJson(config), s"custom widget '$name': config is not well-formed JSON")
    val default = writeToString(initial)
    WidgetRuntime.register(Widget(name, WidgetSpec.Custom(kind, config, tpe, default)))
    WidgetHandle[T](name, v => writeToString(v))

  /** Decode a custom widget's JSON value — what the managed cell's generated
    * source calls; user cells read the exported binding instead.
    */
  def fromJson[T](json: String)(using codec: JsonValueCodec[T]): T =
    readFromString[T](json)

  /** Field constructors for [[form]] — same controls as the standalone
    * widgets, minus button (a form's submit is intrinsic).
    */
  object field:
    def text(name: String, default: String = ""): FormField =
      FormField(name, FieldSpec.TextInput(default))

    def select(name: String, options: Seq[String], default: String = ""): FormField =
      val d =
        if default.nonEmpty && options.contains(default) then default
        else options.headOption.getOrElse("")
      FormField(name, FieldSpec.Select(options.toVector, d))

    def slider(name: String, min: Int, max: Int, default: Int, step: Int = 1): FormField =
      require(min <= max, s"slider field '$name': min $min > max $max")
      FormField(name, FieldSpec.IntSlider(min, max, step.max(1), default.max(min).min(max)))

/** Cascade provenance: which managed (widget) cell's change initiated the
  * evaluation currently running — set by the kernel loop from the Eval
  * request, consulted by [[Press.pressed]] / [[FormHandle.submitted]].
  */
object EvalContext:
  @volatile private var current: Option[String] = None
  def trigger: Option[String] = current
  private[kernel] def setTrigger(t: Option[String]): Unit = current = t

/** Write-side handle for a value widget: `set` is the durable twin of
  * `Vars.set` — recorded during evaluation, applied by the server AFTER the
  * writing cell's cascade through the ordinary SetWidget path (rewrite the
  * managed source + run). Readers use the exported binding, never the handle.
  */
final class WidgetHandle[A] private[kernel] (val name: String, enc: A => String):
  def set(value: A): Unit = WidgetRuntime.write(name, enc(value))

/** Handle for a button: `press()` bumps the count programmatically;
  * `pressed` is cascade provenance — true exactly when the current cascade
  * was initiated by this button. Observing the handle is enough on its own:
  * presses cascade the declaring cell's dependents, so handle-referencing
  * cells re-run without touching the count.
  */
final class ButtonHandle private[kernel] (val name: String, cellId: String):
  def press(): Unit = WidgetRuntime.write(name, "+1")
  def pressed: Boolean = EvalContext.trigger.contains(cellId)

/** Write-side handle for a form: `set` writes fields by name; `submitted` is
  * true exactly in a cascade this form's submit initiated — pair it with the
  * exported value: `if ruleH.submitted then Lookups.addRule(rule.kind, ...)`.
  */
final class FormHandle private[kernel] (val name: String, cellId: String):
  def set(fields: (String, String)*): Unit =
    WidgetRuntime.write(name, notebook.core.WidgetSpec.encodeFields(fields))
  def submitted: Boolean = EvalContext.trigger.contains(cellId)

/** Collects registrations while a cell's wrapper object initializes. The
  * kernel evaluates on one thread, so a plain buffer scoped by begin/end is
  * enough.
  */
private[kernel] object WidgetRuntime:
  private val buf = scala.collection.mutable.ArrayBuffer.empty[Widget]
  private val writes = scala.collection.mutable.LinkedHashMap.empty[String, String]
  private var active = false
  private var owner = ""

  def begin(ownerCell: String): Unit =
    buf.clear()
    writes.clear()
    active = true
    owner = ownerCell

  def end(): Vector[Widget] =
    active = false
    val regs = buf.toVector
    buf.clear()
    regs

  def endWrites(): Vector[(String, String)] =
    val ws = writes.toVector
    writes.clear()
    ws

  /** The managed cell id a widget of `name` declared by the CURRENT cell
    * materializes as (`<owner>--<name>`).
    */
  def managedIdFor(name: String): String = s"$owner--$name"

  /** Record a programmatic widget write (latest wins per widget). */
  def write(name: String, value: String): Unit =
    writes(name) = value

  def register(w: Widget): Unit =
    require(
      w.name.matches("[A-Za-z_][A-Za-z0-9_]*"),
      s"widget name must be a plain identifier: '${w.name}'"
    )
    require(!buf.exists(_.name == w.name), s"duplicate widget name: '${w.name}'")
    if active then buf += w
