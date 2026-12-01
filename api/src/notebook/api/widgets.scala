package notebook.api

/** Widgets as ordinary values.
  *
  * {{{
  * //> using dep io.github.bishabosha::notebook-api:0.1.0
  * import notebook.api.*
  *
  * val suffix = select(Seq("", "_example"))
  * }}}
  *
  * Run as a script or in any worksheet tool, each call simply returns its
  * default, so the file means the same thing everywhere. Opened in
  * notebook.sc, the same statement becomes a live control: the notebook shows
  * the widget below the cell and cells further down read the value chosen
  * there.
  *
  * For the notebook to make a widget live it must be the whole right-hand
  * side of its own top-level `val` — `val n = slider(1, 10, 4)`, not
  * `val n = slider(1, 10, 4) * 2`.
  */

/** A dropdown over `options`. The default is `default` when it is one of the
  * options, otherwise the first option (or `""` when there are none).
  */
def select(options: Seq[String], default: String = ""): String =
  val d =
    if options.contains(default) then default
    else options.headOption.getOrElse("")
  NotebookHost.declare(WidgetDecl.Select(options.toVector, d))
  d

/** A free-text input. */
def text(default: String = ""): String =
  NotebookHost.declare(WidgetDecl.Text(default))
  default

/** An integer slider over `[min, max]`; `default` is clamped into range. */
def slider(min: Int, max: Int, default: Int, step: Int = 1): Int =
  require(min <= max, s"slider: min $min > max $max")
  val d = default.max(min).min(max)
  NotebookHost.declare(WidgetDecl.Slider(min, max, step.max(1), d))
  d
