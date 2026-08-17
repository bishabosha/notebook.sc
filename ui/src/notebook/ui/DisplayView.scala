package notebook.ui

import com.raquo.laminar.api.L.*

import notebook.core.DisplayValue

/** Renders the display schema tree; the UI knows nothing about the original JVM values. */
object DisplayView:

  def apply(dv: DisplayValue): HtmlElement = dv match
    case DisplayValue.Atom(tpe, repr) =>
      if repr.contains('\n') then pre(repr)
      else div(code(repr), span(styleAttr := "opacity:.55;margin-left:.6em;font-size:.8em", tpe))

    case DisplayValue.Struct(tpe, names, values) =>
      div(
        div(styleAttr := "opacity:.55;font-size:.8em", tpe),
        table(
          tbody(
            names.zip(values).map((n, v) => tr(td(b(n)), td(apply(v))))
          )
        )
      )

    case DisplayValue.Sequence(tpe, items, truncated) =>
      div(
        div(styleAttr := "opacity:.55;font-size:.8em", s"$tpe (${items.length}${if truncated then "+" else ""})"),
        ul(styleAttr := "margin:.2em 0;padding-left:1.2em", items.map(i => li(apply(i))))
      )

    case DisplayValue.Table(columns, rows, totalRows) =>
      div(
        table(
          thead(tr(columns.map(c => th(c.name, title := c.tpe)))),
          tbody(rows.map(r => tr(r.map(td(_)))))
        ),
        if totalRows > rows.length then
          div(styleAttr := "opacity:.55;font-size:.8em", s"showing ${rows.length} of $totalRows rows")
        else emptyNode
      )

    case DisplayValue.Markup(text) => div(cls := "markup", text)

    case DisplayValue.Failure(message, stack) =>
      div(cls := "error", pre((message +: stack).mkString("\n")))
