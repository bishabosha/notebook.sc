package notebook.ui

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js
import scala.scalajs.js.annotation.JSImport
import scala.util.Failure

import com.raquo.laminar.api.L.*
import org.scalajs.dom

/** The vendored vega-embed bundle (vega + vega-lite bundled, see
  * ui/vendor/README.md), served at /vendor/vega.js.
  */
@js.native
@JSImport("/vendor/vega.js", JSImport.Namespace)
private object VegaBundle extends js.Object

/** Renders `DisplayValue.Chart` (a Vega-Lite spec) with the vendored
  * renderer, themed to the workspace: chart chrome comes from the CSS
  * variables, categorical series colors from a fixed 8-slot palette with
  * light/dark steps validated against the panel surfaces. Colors follow the
  * spec's domain order and are never cycled — the `df.plot` bridge folds
  * surplus series into "Other" before a spec gets here.
  */
object ChartView:

  private lazy val vega = VegaBundle.asInstanceOf[js.Dynamic]

  // Categorical slots in fixed order (light steps / dark steps of the same
  // hues). Three light slots sit below 3:1 against the panel surface; the
  // relief is structural: a legend and tooltips are always on, and the
  // frame behind a chart is one click away as a table in the inspector.
  private val lightCategory =
    js.Array("#2a78d6", "#eb6834", "#1baf7a", "#eda100", "#e87ba4", "#008300", "#4a3aa7", "#e34948")
  private val darkCategory =
    js.Array("#3987e5", "#d95926", "#199e70", "#c98500", "#d55181", "#008300", "#9085e9", "#e66767")

  /** Per-embed cleanup: the vega view handle plus any animation timer and
    * resize observer started for it.
    */
  private final class EmbedState(val handle: scala.concurrent.Future[js.Dynamic]):
    var timer: Option[Int] = None
    var observer: Option[js.Dynamic] = None
    def dispose(): Unit =
      timer.foreach(dom.window.clearInterval(_))
      observer.foreach(o => try o.applyDynamic("disconnect")() catch case _: Throwable => ())
      handle.foreach(r => try r.applyDynamic("finalize")() catch case _: Throwable => ())

  def apply(spec: String): HtmlElement =
    div(
      cls := "chart-output",
      onMountUnmountCallbackWithState(
        mount = ctx => embed(ctx.thisNode.ref, spec),
        unmount = (_, state) => state.flatten.foreach(_.dispose())
      )
    )

  /** Kicks off the async embed; resolves to the handle used to release the
    * view's listeners on unmount. Failures render as text in the container.
    */
  private def embed(el: dom.Element, spec: String): Option[EmbedState] =
    try
      val parsed = js.JSON.parse(spec)
      val dark = dom.window.matchMedia("(prefers-color-scheme: dark)").matches
      val opts = js.Dynamic.literal(
        actions = false,
        renderer = "svg",
        tooltip = js.Dynamic.literal(theme = if dark then "dark" else "light"),
        config = themeConfig(dark)
      )
      val handle = vega
        .vegaEmbed(el, parsed, opts)
        .asInstanceOf[js.Promise[js.Dynamic]]
        .toFuture
      val state = EmbedState(handle)
      handle.onComplete {
        case Failure(e) => el.textContent = s"could not render chart: ${e.getMessage}"
        case _          => ()
      }
      handle.foreach { result =>
        startAnimation(parsed, result, state)
        fitToContainer(el, parsed, result, state)
      }
      Some(state)
    catch
      case e: Throwable =>
        el.textContent = s"invalid chart spec: ${e.getMessage}"
        None

  /** `usermeta.animate` marker (from `df.plot.animate`): step the named
    * param through the shipped values on a timer — the whole loop lives in
    * the browser, no kernel or server involvement.
    */
  private def startAnimation(parsed: js.Dynamic, result: js.Dynamic, state: EmbedState): Unit =
    val anim = parsed.selectDynamic("usermeta").asInstanceOf[js.UndefOr[js.Dynamic]].toOption
      .flatMap(u => u.selectDynamic("animate").asInstanceOf[js.UndefOr[js.Dynamic]].toOption)
    anim.foreach { a =>
      val values = a.selectDynamic("values").asInstanceOf[js.Array[js.Any]]
      val param = a.selectDynamic("param").asInstanceOf[String]
      val fps = a.selectDynamic("fps").asInstanceOf[Double].max(1).min(60)
      if values.length > 1 then
        var i = 0
        val id = dom.window.setInterval(
          () =>
            i = (i + 1) % values.length
            try
              result.view.signal(param, values(i))
              result.view.runAsync()
            catch case _: Throwable => (),
          1000.0 / fps
        )
        state.timer = Some(id)
    }

  /** Shrink-to-fit: when the container is narrower than the spec's inner
    * width (plus the axes/legend overhead measured after the first render),
    * drive the vega view's width down so charts fit a narrow sidebar; never
    * grows past the spec's own width.
    */
  private def fitToContainer(el: dom.Element, parsed: js.Dynamic, result: js.Dynamic, state: EmbedState): Unit =
    val specW = parsed.selectDynamic("width").asInstanceOf[js.UndefOr[Double]].toOption
    specW.filter(_ > 0).foreach { w0 =>
      // measure the PARENT: block-level, so its width is imposed by layout,
      // not by the chart — observing the chart's own (shrink-wrapping)
      // container feeds the resize back and converges in slow small steps
      val box = Option(el.asInstanceOf[dom.HTMLElement].parentElement).getOrElse(el).asInstanceOf[dom.HTMLElement]
      val overhead = (el.getBoundingClientRect().width - w0).max(0)
      var last = w0
      def fit(): Unit =
        val avail = box.clientWidth - overhead - 8
        val target = avail.min(w0).max(120)
        if (target - last).abs > 2 then
          last = target
          try
            result.view.width(target)
            result.view.runAsync()
          catch case _: Throwable => ()
      fit() // instantaneous first fit, no observer round-trip
      val ObserverCtor = js.Dynamic.global.selectDynamic("ResizeObserver")
      if !js.isUndefined(ObserverCtor) then
        val obs = js.Dynamic.newInstance(ObserverCtor)({ (_: js.Any) =>
          fit()
        }: js.Function1[js.Any, Unit])
        obs.applyDynamic("observe")(box)
        state.observer = Some(obs)
    }

  private def themeConfig(dark: Boolean): js.Dynamic =
    val styles = dom.window.getComputedStyle(dom.document.documentElement)
    def cssVar(name: String, fallback: String): String =
      val v = styles.getPropertyValue(name).trim
      if v.isEmpty then fallback else v
    val fg = cssVar("--fg", if dark then "#e6e8eb" else "#1a1d21")
    val muted = cssVar("--muted", if dark then "#9aa1a9" else "#6b7280")
    val line = cssVar("--line", if dark then "#2a2e34" else "#e5e7eb")
    val panel = cssVar("--panel", if dark then "#1b1e24" else "#f7f8fa")
    js.Dynamic.literal(
      background = "transparent",
      font = "-apple-system, BlinkMacSystemFont, \"Segoe UI\", sans-serif",
      axis = js.Dynamic.literal(
        labelColor = muted,
        titleColor = muted,
        gridColor = line,
        domainColor = line,
        tickColor = line,
        labelFontSize = 11,
        titleFontSize = 11,
        titlePadding = 8
      ),
      legend = js.Dynamic.literal(
        labelColor = fg,
        titleColor = muted,
        labelFontSize = 11,
        titleFontSize = 11
      ),
      title = js.Dynamic.literal(color = fg, fontSize = 13, fontWeight = 600, anchor = "start"),
      view = js.Dynamic.literal(stroke = null),
      range = js.Dynamic.literal(category = if dark then darkCategory else lightCategory),
      line = js.Dynamic.literal(strokeWidth = 2),
      // a hairline surface-colored stroke keeps stacked segments and
      // adjacent bars visually separated
      bar = js.Dynamic.literal(stroke = panel, strokeWidth = 1),
      point = js.Dynamic.literal(size = 64)
    )
end ChartView
