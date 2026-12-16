package notebook.api

/** How a var is edited in a notebook. The value itself — including the
  * default — is the var's; a control only says what kind of editor to draw.
  */
enum Control:
  case Select(options: Vector[String])
  case Text
  case TextArea
  case Slider(min: Int, max: Int, step: Int)
  /** the var counts presses; a press is a write */
  case Button(label: String)
  case Form(fields: Vector[(String, Control)])
  /** not drawn: the host writes the var whenever `path` changes on disk */
  case Watch(path: String)

/** What a host does for the library: it owns the state of every var. */
trait Host:
  /** `val <name> = …` declared a var. `init` is evaluated only if the host
    * needs a starting value; `write`/`read` are its SON codec.
    */
  def declare(
      name: String,
      control: Option[Control],
      init: () => Any,
      write: Any => String,
      read: String => Option[Any]
  ): Unit
  /** the value, subscribing the running cell to CHANGES of it */
  def get(name: String): Any
  /** the value, with no subscription */
  def peek(name: String): Any
  /** `Some(value)` when the running cell is part of a write to the var;
    * subscribes the running cell to every WRITE of it
    */
  def updated(name: String): Option[Any]
  /** write the var (applied to readers after the running cell's cascade) */
  def set(name: String, value: Any): Unit

/** The seam between this library and a host that makes it live.
  *
  * Outside a host — `scala-cli run`, a worksheet tool — nothing is installed
  * and a var is an ordinary holder of its initial value, so a file using this
  * library is a complete program. A host (notebook.sc's kernel) installs
  * itself once at start-up and from then on owns every var's state.
  */
object NotebookHost:
  @volatile private var host: Option[Host] = None

  def install(h: Host): Unit = host = Some(h)
  def uninstall(): Unit = host = None
  def isHosted: Boolean = host.isDefined
  private[api] def current: Option[Host] = host
