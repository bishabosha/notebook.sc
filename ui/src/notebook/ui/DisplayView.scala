package notebook.ui

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.util.{Failure, Success}

import com.raquo.laminar.api.L.*
import com.raquo.laminar.codecs.StringAsIsCodec

import notebook.core.*

/** Renders the display schema tree; the UI knows nothing about the original
  * JVM values. `slice` — present only on a binding's top-level display —
  * identifies the live kernel value backing this node, enabling on-demand
  * "show all" expansion of truncated tables and sequences. `pluginSlot`
  * names the view position (live inspector vs a pinned watch) so a plugin
  * display survives re-renders of the same slot and receives `update`s.
  */
object DisplayView:

  def apply(
      dv: DisplayValue,
      slice: Option[(CellId, String)] = None,
      pluginSlot: Option[String] = None
  ): HtmlElement = dv match
    case DisplayValue.Atom(tpe, repr) =>
      if repr.contains('\n') then pre(repr)
      else
        div(
          cls := "atom",
          code(repr),
          span(styleAttr := "opacity:.55;margin-left:.6em;font-size:.8em", tpe)
        )

    case DisplayValue.Struct(tpe, names, values) =>
      div(
        div(cls := "meta", tpe),
        table(
          tbody(
            names.zip(values).map((n, v) => tr(td(b(n)), td(apply(v))))
          )
        )
      )

    case DisplayValue.Sequence(tpe, items, truncated, total) =>
      val itemsVar = Var(items)
      val note =
        if truncated && total > items.length then s"$tpe — showing first ${items.length} of $total"
        else if truncated then s"$tpe — showing first ${items.length}"
        else s"$tpe (${items.length})"
      val noteVar = Var(note)
      div(
        table(
          tbody(
            children <-- itemsVar.signal.map(
              _.zipWithIndex.map((item, i) => tr(td(cls := "idx", i.toString), td(seqItem(item))))
            )
          )
        ),
        // status line at the bottom, mirroring the table view
        div(
          cls := "meta",
          styleAttr := "padding-bottom:.35rem",
          span(child.text <-- noteVar.signal),
          expandControl(slice, truncated, total) { resp =>
            if resp.items.nonEmpty then
              itemsVar.set(resp.items)
              noteVar.set(s"$tpe — all ${resp.items.length}")
          }
        )
      )

    case DisplayValue.Table(columns, rows, totalRows) =>
      val rowsVar = Var(rows)
      val truncated = totalRows > rows.length
      val noteVar = Var(if truncated then s"showing ${rows.length} of $totalRows rows" else "")
      div(
        table(
          thead(tr(columns.map(c => th(c.name, title := c.tpe)))),
          tbody(children <-- rowsVar.signal.map(_.map(r => tr(r.map(td(_))))))
        ),
        if truncated then
          div(
            cls := "meta",
            styleAttr := "padding-bottom:.35rem",
            span(child.text <-- noteVar.signal),
            expandControl(slice, truncated, totalRows) { resp =>
              if resp.rows.nonEmpty then
                rowsVar.set(resp.rows)
                noteVar.set(s"all ${resp.rows.length} rows")
            }
          )
        else emptyNode
      )

    case DisplayValue.Markup(text) => div(cls := "markup", text)

    case DisplayValue.Chart(spec) => ChartView(spec)

    // foreign HTML is quarantined: no same-origin (scripts run against an
    // opaque origin, so they cannot touch the workspace UI or its API), and
    // visually marked so it never passes as native output
    case DisplayValue.Html(page) =>
      div(
        cls := "html-output",
        iframe(
          htmlAttr("sandbox", StringAsIsCodec) := "allow-scripts",
          htmlAttr("srcdoc", StringAsIsCodec) := page
        ),
        div(cls := "meta", "sandboxed html")
      )

    // a plugin renderer (TODO §8); unknown kinds and failures fall back
    case DisplayValue.Extension(kind, payload, fallback) =>
      PluginHost.display(kind, payload, () => apply(fallback, slice), pluginSlot)

    case DisplayValue.Failure(message, stack) =>
      div(cls := "error", pre((message +: stack).mkString("\n")))

  /** Sequence rows render atoms bare — the caption already names the type. */
  private def seqItem(dv: DisplayValue): HtmlElement = dv match
    case DisplayValue.Atom(_, repr) if !repr.contains('\n') => code(repr)
    case other                                              => apply(other)

  /** A "show all N" button fetching the full value from the live kernel. */
  private def expandControl(
      slice: Option[(CellId, String)],
      truncated: Boolean,
      total: Int
  )(onLoaded: SliceResponse => Unit): Node =
    slice match
      case Some((cellId, binding)) if truncated && total > 0 =>
        val busyVar = Var(false)
        val doneVar = Var(false)
        button(
          Main.keepFocus,
          display <-- doneVar.signal.map(d => if d then "none" else ""),
          child.text <-- busyVar.signal.map(b => if b then "loading…" else s"show all $total"),
          disabled <-- busyVar.signal,
          onClick --> { _ =>
            busyVar.set(true)
            ApiClient.slice(cellId, binding, 0, total).onComplete {
              case Success(resp) =>
                busyVar.set(false)
                doneVar.set(true)
                onLoaded(resp)
              case Failure(e) =>
                busyVar.set(false)
                Main.notify(s"could not load full data: ${e.getMessage}")
            }
          }
        )
      case _ => emptyNode
