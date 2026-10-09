package notebook.ui

import scala.collection.mutable
import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js
import scala.scalajs.js.timers
import scala.util.{Failure, Success}
import scala.util.control.NonFatal

import com.raquo.laminar.api.L.*
import org.scalajs.dom

import notebook.core.Plugins

/** Hosts frontend plugins (TODO §8, tier 2): pre-linked ES modules imported
  * from `/plugins/<id>/main.js`. The boundary is deliberately JS-shaped —
  * two Scala.js bundles cannot share Scala types — so a plugin sees only a
  * DOM container, JSON strings, and plain-object callbacks:
  *
  * {{{
  * export function mount(container, payload, ctx) -> { update(payload), unmount() }
  * ctx = { apiVersion: 1, kind, pluginId, name, mode: "display" | "widget",
  *         theme: { dark },
  *         widgets: null | { name, value(), set(json), onChange(cb) -> unsubscribe } }
  * }}}
  *
  * Failure never breaks the notebook: an unknown kind, a failed import, or
  * a throwing mount/update renders a visible error plus the fallback.
  */
object PluginHost:

  val ApiVersion = 1

  /** One import per plugin id per page load (the browser's module map caches
    * it anyway); a browser refresh re-fetches — the server sends no-store.
    */
  private val modules = mutable.Map.empty[String, Future[js.Dynamic]]

  private def load(pluginId: String): Future[js.Dynamic] =
    modules.getOrElseUpdate(
      pluginId,
      js.`import`[js.Dynamic](Plugins.moduleUrl(pluginId)).toFuture
    )

  /** Live instances keyed by a stable slot (e.g. the inspector's selected
    * binding), so the frequent re-renders of the surrounding view re-attach
    * the SAME mounted plugin and deliver new payloads via `update` instead
    * of remounting.
    */
  private val slots = mutable.Map.empty[String, Live]

  /** Widget wiring for a `WidgetSpec.Custom` control. */
  final class WidgetBridge(
      val name: String,
      val current: () => String,
      val send: String => Unit
  )

  /** A display of `DisplayValue.Extension`. */
  def display(
      kind: String,
      payload: String,
      fallback: () => HtmlElement,
      slot: Option[String]
  ): HtmlElement =
    host(kind, payload, fallback, slot.map(s => s"display:$s:$kind"), None, EventStream.empty)

  /** A `WidgetSpec.Custom` control: mounted with the config JSON; the value
    * flows through `bridge` and `values`.
    */
  def widget(
      kind: String,
      config: String,
      fallback: () => HtmlElement,
      slot: String,
      bridge: WidgetBridge,
      values: Signal[String]
  ): HtmlElement =
    host(kind, config, fallback, Some(s"widget:$slot:$kind"), Some(bridge), values)

  private def host(
      kind: String,
      payload: String,
      fallback: () => HtmlElement,
      slot: Option[String],
      bridge: Option[WidgetBridge],
      values: Source[String]
  ): HtmlElement =
    Plugins.parseKind(kind) match
      case None =>
        div(
          cls := "plugin-output",
          div(cls := "plugin-status error", s"unknown plugin kind '$kind' — showing the fallback"),
          fallback()
        )
      case Some((pluginId, name)) =>
        var attached: Option[Live] = None
        div(
          cls := "plugin-output",
          onMountUnmountCallback(
            mount = ctx =>
              val live = slot.flatMap(slots.get).filterNot(_.disposed).getOrElse {
                val l = Live(pluginId, name, kind, bridge, slot)
                slot.foreach(slots(_) = l)
                l
              }
              live.refs += 1
              attached = Some(live)
              // moves the live root here if another (outgoing) wrapper held it
              ctx.thisNode.ref.appendChild(live.root)
              live.offer(payload, fallback, bridge)
            ,
            unmount = _ =>
              attached.foreach { live =>
                live.refs -= 1
                // defer: a re-render mounts the replacement wrapper right
                // after this one goes, and it should inherit the instance
                timers.setTimeout(0) { if live.refs <= 0 then live.dispose() }
              }
              attached = None
          ),
          values --> (v => attached.foreach(_.widgetValueChanged(v)))
        )

  private final class Live(
      pluginId: String,
      name: String,
      kind: String,
      initialBridge: Option[WidgetBridge],
      slot: Option[String]
  ):
    var refs = 0
    var disposed = false
    private var bridge = initialBridge
    private var payload: Option[String] = None
    private var handle: Option[js.Dynamic] = None
    private var module: Option[js.Dynamic] = None
    private var loading = false
    private var fallbackFactory: () => HtmlElement = () => div()
    private var fallbackRoot: Option[RootNode] = None

    // widget value subscribers + echo suppression for the plugin's own writes
    private val listeners = js.Array[js.Function1[String, Unit]]()
    private var lastValue: Option[String] = None
    private val recentOwn = mutable.LinkedHashSet.empty[String]
    private var ownTimer: Option[timers.SetTimeoutHandle] = None

    val root: dom.html.Div = dom.document.createElement("div").asInstanceOf[dom.html.Div]
    root.className = "plugin-root"
    private val status = child("plugin-status")
    private val container = child("plugin-mount")
    container.setAttribute("data-plugin", kind)
    private val fallbackBox = child("plugin-fallback")

    private def child(cls: String): dom.html.Div =
      val d = dom.document.createElement("div").asInstanceOf[dom.html.Div]
      d.className = cls
      root.appendChild(d)
      d

    def offer(next: String, fallback: () => HtmlElement, b: Option[WidgetBridge]): Unit =
      fallbackFactory = fallback
      if b.isDefined then bridge = b
      if fallbackRoot.isDefined then showFallback() // refresh a visible fallback
      val changed = !payload.contains(next)
      payload = Some(next)
      (handle, module) match
        case (Some(h), _) if changed =>
          try
            h.applyDynamic("update")(next)
            clearError()
          catch case NonFatal(e) => showError(s"plugin $kind: update failed: ${describe(e)}")
        case (Some(_), _)                 => ()
        case (None, Some(m)) if changed   => mountWith(m) // retry after a failed mount
        case (None, None) if !loading     => start()
        case _                            => ()

    private def start(): Unit =
      loading = true
      setStatus(s"loading plugin $pluginId…", error = false)
      load(pluginId).onComplete { result =>
        loading = false
        if !disposed then
          result match
            case Failure(e) =>
              showError(
                s"plugin '$pluginId' failed to load from ${Plugins.moduleUrl(pluginId)}: ${describe(e)}"
              )
            case Success(m) =>
              module = Some(m)
              mountWith(m)
      }

    private def mountWith(m: js.Dynamic): Unit =
      val p = payload.getOrElse("null")
      if js.typeOf(m.selectDynamic("mount")) != "function" then
        showError(s"plugin '$pluginId' does not export a mount(container, payload, ctx) function")
      else
        try
          container.innerHTML = ""
          val h = m.applyDynamic("mount")(container, p, context())
          if js.isUndefined(h) || h == null then
            showError(s"plugin $kind: mount returned no handle ({ update, unmount })")
          else
            handle = Some(h)
            clearError()
        catch case NonFatal(e) => showError(s"plugin $kind: mount failed: ${describe(e)}")

    private def context(): js.Object =
      val widgets: js.Any = bridge match
        case None => null
        case Some(b) =>
          js.Dynamic.literal(
            name = b.name,
            value = (() => b.current()): js.Function0[String],
            set = ((json: String) => ownWrite(b, json)): js.Function1[String, Unit],
            onChange = ((cb: js.Function1[String, Unit]) => {
              listeners.push(cb)
              (() => { listeners.indexOf(cb) match
                case -1 => ()
                case i  => listeners.splice(i, 1)
              }): js.Function0[Unit]
            }): js.Function1[js.Function1[String, Unit], js.Function0[Unit]]
          )
      js.Dynamic.literal(
        apiVersion = ApiVersion,
        kind = kind,
        pluginId = pluginId,
        name = name,
        mode = if bridge.isDefined then "widget" else "display",
        theme = js.Dynamic.literal(
          dark = dom.window.matchMedia("(prefers-color-scheme: dark)").matches
        ),
        widgets = widgets
      )

    private def ownWrite(b: WidgetBridge, json: String): Unit =
      if disposed then ()
      else if !Plugins.isJson(json) then
        throw js.JavaScriptException(
          js.Error(s"ctx.widgets.set: not well-formed JSON: ${json.take(80)}")
        )
      else
        // values this plugin wrote come back as echoes (optimistic fold, then
        // the server's CellSourceChanged — possibly after newer local writes);
        // none of them is news to the plugin, so they are not re-notified
        recentOwn += json
        if recentOwn.size > 64 then recentOwn -= recentOwn.head
        ownTimer.foreach(timers.clearTimeout)
        ownTimer = Some(timers.setTimeout(1500) { recentOwn.clear() })
        b.send(json)

    def widgetValueChanged(v: String): Unit =
      if !lastValue.contains(v) then
        lastValue = Some(v)
        if !recentOwn.contains(v) then
          listeners.toSeq.foreach { cb =>
            try cb(v)
            catch case NonFatal(e) => showError(s"plugin $kind: onChange callback failed: ${describe(e)}")
          }

    private def setStatus(msg: String, error: Boolean): Unit =
      status.textContent = msg
      status.className = if error then "plugin-status error" else "plugin-status"
      status.style.display = ""

    private def showError(msg: String): Unit =
      dom.console.error(msg)
      setStatus(msg, error = true)
      showFallback()

    private def clearError(): Unit =
      status.style.display = "none"
      fallbackRoot.foreach(_.unmount())
      fallbackRoot = None

    private def showFallback(): Unit =
      fallbackRoot.foreach(_.unmount())
      fallbackRoot = Some(render(fallbackBox, fallbackFactory()))

    def dispose(): Unit =
      if !disposed then
        disposed = true
        slot.foreach(s => if slots.get(s).contains(this) then slots.remove(s))
        handle.foreach { h =>
          try h.applyDynamic("unmount")()
          catch case NonFatal(e) => dom.console.error(s"plugin $kind: unmount failed: ${describe(e)}")
        }
        handle = None
        ownTimer.foreach(timers.clearTimeout)
        listeners.length = 0
        fallbackRoot.foreach(_.unmount())
        fallbackRoot = None
        root.remove()

  private def describe(e: Throwable): String = e match
    case js.JavaScriptException(err) =>
      val msg = err.asInstanceOf[js.Dynamic].selectDynamic("message")
      if js.isUndefined(msg) then String.valueOf(err) else String.valueOf(msg)
    case other => Option(other.getMessage).getOrElse(other.toString)
