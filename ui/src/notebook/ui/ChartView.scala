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

  def apply(spec: String): HtmlElement =
    div(
      cls := "chart-output",
      onMountUnmountCallbackWithState(
        mount = ctx => embed(ctx.thisNode.ref, spec),
        unmount = (_, state) => state.flatten.foreach(_.foreach(_.applyDynamic("finalize")()))
      )
    )

  /** Kicks off the async embed; resolves to the handle used to release the
    * view's listeners on unmount. Failures render as text in the container.
    */
  private def embed(el: dom.Element, spec: String): Option[scala.concurrent.Future[js.Dynamic]] =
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
      handle.onComplete {
        case Failure(e) => el.textContent = s"could not render chart: ${e.getMessage}"
        case _          => ()
      }
      Some(handle)
    catch
      case e: Throwable =>
        el.textContent = s"invalid chart spec: ${e.getMessage}"
        None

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
