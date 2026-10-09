package notebook.plugin

import scala.scalajs.js
import scala.scalajs.js.annotation.JSExportTopLevel

import org.scalajs.dom

/** What the notebook passes to `mount` (contract version [[apiVersion]]).
  * JS-shaped by necessity: the host UI and a plugin are separately linked
  * Scala.js programs, so they share no Scala types — only DOM nodes, JSON
  * strings and plain JS objects/functions.
  */
@js.native
trait PluginContext extends js.Object:
  /** Contract version; 1 today. */
  val apiVersion: Int = js.native

  /** The full kind, `"<pluginId>/<name>"`. */
  val kind: String = js.native
  val pluginId: String = js.native

  /** The renderer name — dispatch on it when one bundle serves several kinds. */
  val name: String = js.native

  /** `"display"` (a `Display.extension` value) or `"widget"` (`Widgets.custom`). */
  val mode: String = js.native
  val theme: PluginTheme = js.native

  /** Present (non-null) only in widget mode. */
  val widgets: WidgetBridge = js.native

@js.native
trait PluginTheme extends js.Object:
  val dark: Boolean = js.native

/** The widget's value channel. Values are JSON documents (strings) — the
  * notebook decodes them with the cell's codec for the widget's type.
  */
@js.native
trait WidgetBridge extends js.Object:
  /** The binding name downstream cells read. */
  val name: String = js.native

  /** The current value (JSON). */
  def value(): String = js.native

  /** Write a new value (well-formed JSON, else this throws). Rides the
    * notebook's widget channel: rapid writes coalesce latest-wins, so it is
    * fine to call on every drag tick.
    */
  def set(json: String): Unit = js.native

  /** Observe value changes made elsewhere (another client, a kernel-side
    * `handle.set`). Echoes of this plugin's own recent writes are filtered
    * out. Returns the unsubscribe function.
    */
  def onChange(callback: js.Function1[String, Unit]): js.Function0[Unit] = js.native

/** What `mount` returns: the host calls `update` with each new payload
  * (display: the extension payload; widget: the config) and `unmount` when
  * the view goes away.
  */
trait PluginHandle extends js.Object:
  def update(payload: String): Unit
  def unmount(): Unit

object PluginHandle:
  def apply(onUpdate: String => Unit, onUnmount: () => Unit): PluginHandle =
    new PluginHandle:
      def update(payload: String): Unit = onUpdate(payload)
      def unmount(): Unit = onUnmount()

extension (ctx: PluginContext)
  /** The widget bridge, when mounted as a widget. */
  def widgetOpt: Option[WidgetBridge] =
    val w = ctx.widgets.asInstanceOf[js.UndefOr[WidgetBridge | Null]]
    if js.isUndefined(w) || w == null then None else Some(ctx.widgets)

/** A plugin's entry point. Make your main object extend it:
  * {{{
  * object Main extends NotebookPlugin:
  *   def mount(container: dom.Element, payload: String, ctx: PluginContext): PluginHandle = ...
  * }}}
  * The inherited `main` registers the object when the module initializes;
  * this artifact exports the module's top-level `mount` function, which the
  * notebook calls. (Without a main class — e.g. a library-style link — call
  * `NotebookPlugin.install(...)` yourself, or export your own `mount` with
  * `@JSExportTopLevel("mount")`.)
  */
trait NotebookPlugin:
  def mount(container: dom.Element, payload: String, ctx: PluginContext): PluginHandle

  def main(args: Array[String]): Unit = NotebookPlugin.install(this)

object NotebookPlugin:
  private var installed: Option[NotebookPlugin] = None

  def install(plugin: NotebookPlugin): Unit = installed = Some(plugin)

  /** The module's `mount` export — the whole host-facing contract. */
  @JSExportTopLevel("mount")
  def mount(container: dom.Element, payload: String, ctx: PluginContext): PluginHandle =
    installed match
      case Some(p) => p.mount(container, payload, ctx)
      case None =>
        throw js.JavaScriptException(
          js.Error(
            "no NotebookPlugin installed: make your main object extend NotebookPlugin " +
              "(and keep it the main class), or call NotebookPlugin.install"
          )
        )
