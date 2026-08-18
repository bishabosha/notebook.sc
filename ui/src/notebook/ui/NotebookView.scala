package notebook.ui

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

import com.raquo.laminar.api.L.*

import notebook.core.*

/** Linear notebook layout: cells in `layouts.notebook` order. Code cells get a
  * CodeMirror editor with compiler-backed lint/complete/hover ([[Editor]]);
  * text cells stay a plain textarea.
  */
object NotebookView:

  /** Live editors by cell id, so a run can collect every cell's current
    * (possibly unsaved) source and send it with the request — the server
    * applies them atomically before evaluating.
    */
  private var liveEditors: Map[CellId, () => String] = Map.empty

  /** Current buffer contents of every live editor. */
  private[ui] def liveDocs(): Map[CellId, String] =
    liveEditors.view.mapValues(_.apply()).toMap

  private def dirtySources(): Vector[CellSource] =
    Main.viewVar.now() match
      case None => Vector.empty
      case Some(v) =>
        v.workspace.cells.flatMap { c =>
          liveEditors.get(c.id).map(_.apply()).filter(_ != c.source).map(CellSource(c.id, _))
        }

  def apply(view: WorkspaceView, states: Map[CellId, CellState]): HtmlElement =
    val order = view.workspace.layouts.notebook
    val ordered =
      order.flatMap(view.workspace.cell) ++
        view.workspace.cells.filterNot(c => order.contains(c.id))
    div(
      insertBar(after = None),
      ordered.map(cell =>
        Seq(cellEl(cell, states.get(cell.id)), insertBar(after = Some(cell.id)))
      )
    )

  /** Slim divider offering to insert a cell at this position (visible on hover). */
  private def insertBar(after: Option[CellId]): HtmlElement =
    div(
      cls := "insert-bar",
      button("+ code", onClick --> (_ => Main.refresh(ApiClient.addCell(after, CellKind.Code)))),
      button("+ text", onClick --> (_ => Main.refresh(ApiClient.addCell(after, CellKind.Text))))
    )

  private def cellEl(cell: Cell, state: Option[CellState]): HtmlElement =
    val sourceVar = Var(cell.source)

    def runCell(): Unit =
      // one atomic request: every dirty editor's source travels with the run,
      // so evaluation can never race ahead of (or miss) pending edits
      val sources = dirtySources()
      Main.beginRun(cell.id, sources)
      Main.applyRun(ApiClient.run(cell.id, sources), sources, focus = Some(cell.id))

    def pushSource(source: String): Unit =
      // silent persistence: fold locally, ignore the response — a truthful
      // but mid-flight "stale" snapshot must never repaint over a run
      if source != cell.source then
        Main.foldSource(cell.id, source)
        ApiClient.updateCell(cell.id, source) // enqueued; response discarded

    val status = state.map(_.status).getOrElse(CellStatus.Idle)
    div(
      cls := "cell",
      div(
        cls := "cell-head",
        span(cell.id),
        span(cls := s"status-$status", status.toString),
        state.map(s => span(s"${s.durationMs}ms")).getOrElse(emptyNode),
        span(styleAttr := "margin-left:auto"),
        button("run", onClick --> (_ => runCell())),
        button("✕", onClick --> (_ => Main.refresh(ApiClient.removeCell(cell.id))))
      ),
      div(
        cls := "cell-body",
        cell.kind match
          case CellKind.Code => codeEditor(cell, sourceVar, runCell, pushSource)
          case CellKind.Text => textEditor(cell, sourceVar, pushSource)
        ,
        state.map(outputEl).getOrElse(emptyNode)
      )
    )

  private def codeEditor(
      cell: Cell,
      sourceVar: Var[String],
      runCell: () => Unit,
      pushSource: String => Unit
  ): HtmlElement =
    var handle: Option[Editor.Handle] = None
    div(
      cls := "cell-editor",
      onMountUnmountCallback(
        mount = ctx =>
          val h = Editor.create(ctx.thisNode.ref, cell.id, sourceVar.now(), sourceVar, runCell, pushSource)
          handle = Some(h)
          liveEditors = liveEditors.updated(cell.id, () => h.source)
        ,
        unmount = _ =>
          liveEditors -= cell.id
          handle.foreach(_.destroy())
          handle = None
      )
    )

  private def textEditor(cell: Cell, sourceVar: Var[String], pushSource: String => Unit): HtmlElement =
    textArea(
      rows := math.max(3, cell.source.linesIterator.length + 1),
      defaultValue := cell.source,
      onInput.mapToValue --> sourceVar,
      onBlur.mapToValue --> (v => pushSource(v)),
      onMountUnmountCallback(
        mount = _ => liveEditors = liveEditors.updated(cell.id, () => sourceVar.now()),
        unmount = _ => liveEditors -= cell.id
      )
    )

  private def outputEl(state: CellState): HtmlElement =
    val entries: Vector[(String, String, String)] = // key, name, short type
      state.display.map(_ =>
        ("__result", "(result)", state.resultType.map(_.short).getOrElse(""))
      ).toVector ++
        state.bindings.map(b => (b.name, b.name, b.tpe.short))
    div(
      if state.stdout.nonEmpty then div(cls := "output stdout", pre(state.stdout)) else emptyNode,
      state.error.map(e => div(cls := "output error", e)).getOrElse(emptyNode),
      if entries.nonEmpty then
        div(
          cls := "cell-vars",
          entries.map { (key, name, tpe) =>
            div(
              cls := "var-chip",
              cls("selected") <-- Main.inspectVar.signal.map(_.contains((state.id, key))),
              onClick --> (_ => Main.inspectVar.set(Some((state.id, key)))),
              code(name),
              if tpe.nonEmpty then span(cls := "tpe", tpe) else emptyNode
            )
          }
        )
      else emptyNode,
      if state.defines.nonEmpty then
        div(cls := "bindings", state.defines.mkString("also defines  ", ", ", ""))
      else emptyNode
    )
