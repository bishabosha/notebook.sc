package notebook.api

/** What a widget call declared: the control and its (already normalized)
  * default. Plain data, with no dependency on the notebook itself.
  */
enum WidgetDecl:
  case Select(options: Vector[String], default: String)
  case Text(default: String)
  case Slider(min: Int, max: Int, step: Int, default: Int)

/** The seam between this library and a host that makes widgets live.
  *
  * Outside a host — `scala-cli run`, a worksheet tool — nothing is installed
  * and a declaration is dropped: the widget is just its default. A host
  * (notebook.sc's kernel) installs a listener once at start-up and is told
  * about each declaration as the cell evaluates.
  */
object NotebookHost:
  @volatile private var listener: Option[WidgetDecl => Unit] = None

  /** Called by a host; replaces any previous listener. */
  def install(onDeclare: WidgetDecl => Unit): Unit = listener = Some(onDeclare)

  def uninstall(): Unit = listener = None

  def isHosted: Boolean = listener.isDefined

  private[api] def declare(decl: WidgetDecl): Unit = listener.foreach(_(decl))
