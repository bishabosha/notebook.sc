package notebook.plugin

import scala.scalajs.js

import com.raquo.laminar.api.L
import com.raquo.laminar.api.L.*
import org.scalajs.dom

/** [[NotebookPlugin]] for Laminar: describe the view as a function of the
  * payload signal; mount/update/unmount are handled for you. Laminar stays
  * inside the plugin (its own copy, its own Vars) — the host never sees a
  * Signal.
  * {{{
  * object Main extends LaminarPlugin:
  *   def view(payload: Signal[String], ctx: PluginContext): HtmlElement =
  *     div(child.text <-- payload)
  * }}}
  */
trait LaminarPlugin extends NotebookPlugin:
  def view(payload: Signal[String], ctx: PluginContext): HtmlElement

  final def mount(container: dom.Element, payload: String, ctx: PluginContext): PluginHandle =
    val current = Var(payload)
    val root = L.render(container, view(current.signal, ctx))
    PluginHandle(current.set, () => root.unmount())

extension (w: WidgetBridge)
  /** The widget value as a signal: starts at `value()`, then follows
    * `onChange` (subscribed only while the signal is observed).
    */
  def signal: Signal[String] =
    var unsubscribe: js.Function0[Unit] = () => ()
    EventStream
      .fromCustomSource[String](
        shouldStart = _ => true,
        start = (fire, _, _, _) =>
          unsubscribe = w.onChange((v: String) => fire(v)),
        stop = _ => unsubscribe()
      )
      .startWith(w.value())
