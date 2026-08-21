package notebook.kernel

import notebook.core.{FieldSpec, FormField, Widget, WidgetSpec}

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

  /** A dropdown over `options`; the exported value is the chosen String. */
  def select(name: String, options: Seq[String], default: String = ""): Unit =
    val d =
      if default.nonEmpty && options.contains(default) then default
      else options.headOption.getOrElse("")
    WidgetRuntime.register(Widget(name, WidgetSpec.Select(options.toVector, d)))

  /** A free-text input; the exported value is the entered String. */
  def text(name: String, default: String = ""): Unit =
    WidgetRuntime.register(Widget(name, WidgetSpec.TextInput(default)))

  /** An integer slider over `[min, max]`; the exported value is the Int. */
  def slider(name: String, min: Int, max: Int, default: Int, step: Int = 1): Unit =
    require(min <= max, s"slider '$name': min $min > max $max")
    val d = default.max(min).min(max)
    WidgetRuntime.register(Widget(name, WidgetSpec.IntSlider(min, max, step.max(1), d)))

  /** A push button; the exported value is the click count (an Int that bumps
    * on every press) — gate deliberate side effects on it changing.
    */
  def button(name: String, label: String = "apply"): Unit =
    WidgetRuntime.register(Widget(name, WidgetSpec.Button(label)))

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
  def form(name: String)(fields: FormField*): Unit =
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

/** Collects registrations while a cell's wrapper object initializes. The
  * kernel evaluates on one thread, so a plain buffer scoped by begin/end is
  * enough.
  */
private[kernel] object WidgetRuntime:
  private val buf = scala.collection.mutable.ArrayBuffer.empty[Widget]
  private var active = false

  def begin(): Unit =
    buf.clear()
    active = true

  def end(): Vector[Widget] =
    active = false
    val regs = buf.toVector
    buf.clear()
    regs

  def register(w: Widget): Unit =
    require(
      w.name.matches("[A-Za-z_][A-Za-z0-9_]*"),
      s"widget name must be a plain identifier: '${w.name}'"
    )
    require(!buf.exists(_.name == w.name), s"duplicate widget name: '${w.name}'")
    if active then buf += w
