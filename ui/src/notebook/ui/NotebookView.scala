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

  /** Push every dirty editor buffer to the server (enqueued, so anything
    * enqueued right after — e.g. a save — sees them applied). Needed because
    * action buttons no longer blur the editor.
    */
  private[ui] def syncDirty(): Unit =
    dirtySources().foreach { s =>
      Main.foldSource(s.id, s.source)
      ApiClient.updateCell(s.id, s.source) // enqueued; response discarded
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
      button("+ code", Main.keepFocus, onClick --> (_ => Main.refresh(ApiClient.addCell(after, CellKind.Code)))),
      button("+ text", Main.keepFocus, onClick --> (_ => Main.refresh(ApiClient.addCell(after, CellKind.Text))))
    )

  private def cellEl(cell: Cell, state: Option[CellState]): HtmlElement =
    val sourceVar = Var(cell.source)

    def runCell(): Unit =
      // ignore run requests while this cell already evaluates: the FIFO chain
      // would queue a duplicate run that re-runs the cell the moment a cancel
      // kills the current one — making cancellation look broken
      val alreadyRunning = Main.viewVar
        .now()
        .exists(_.states.exists(s => s.id == cell.id && s.status == CellStatus.Running))
      if !alreadyRunning then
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

    def cancelCell(): Unit =
      // the interrupt itself travels over the WebSocket (immune to HTTP
      // connection queuing); the POST below is belt-and-braces plus the
      // response that drives the escalation toast
      Events.send(WsCommand.CancelCell(cell.id))
      ApiClient.cancel(cell.id).onComplete {
        case scala.util.Success(r) if !r.delivered =>
          Main.notify("nothing to cancel — the kernel is not evaluating")
        case scala.util.Failure(e) => Main.notify(s"cancel failed: ${e.getMessage}")
        case _ =>
          // interrupt delivered; if the code ignores it, point at the escalation
          scala.scalajs.js.timers.setTimeout(5000) {
            if Main.runningVar.now().contains(cell.id) then
              Main.notify(s"${cell.id} is still running — it ignores interrupts; use ⟳ kernel to force-stop")
          }
      }

    val status = state.map(_.status).getOrElse(CellStatus.Idle)
    // elapsed ticker: only rendered while this cell is in runningVar
    val elapsedSig = Main.runningVar.signal.combineWith(Main.nowVar.signal).map { (running, now) =>
      running.get(cell.id).map(start => f"${((now - start) / 1000).max(0)}%.1fs").getOrElse("")
    }
    div(
      cls := "cell",
      div(
        cls := "cell-head",
        span(cell.id),
        span(cls := s"status-$status", status.toString),
        if status == CellStatus.Running then
          span(cls := "elapsed", child.text <-- elapsedSig)
        else state.filter(_.durationMs > 0).map(durationEl).getOrElse(emptyNode),
        span(styleAttr := "margin-left:auto"),
        if status == CellStatus.Running then button("cancel", Main.keepFocus, onClick --> (_ => cancelCell()))
        else button("run", Main.keepFocus, onClick --> (_ => runCell())),
        button("✕", Main.keepFocus, onClick --> (_ => Main.refresh(ApiClient.removeCell(cell.id))))
      ),
      div(
        cls := "cell-body",
        cell.kind match
          case CellKind.Code => codeEditor(cell, sourceVar, runCell, pushSource)
          case CellKind.Text => textEditor(cell, sourceVar, pushSource)
        ,
        liveStdoutEl(cell.id),
        state.map(outputEl).getOrElse(emptyNode)
      )
    )

  private def fmtMs(ms: Long): String =
    if ms < 1000 then s"${ms}ms" else f"${ms / 1000.0}%.1fs"

  /** Kernel-side eval duration with its compile/run breakdown — measured on
    * the server, so RPC and queue latency are excluded. Older cached states
    * carry no breakdown; they show the total only.
    */
  private def durationEl(state: CellState): HtmlElement =
    val total = span(fmtMs(state.durationMs))
    if state.compileMs > 0 || state.execMs > 0 then
      span(
        total,
        span(
          cls := "duration-split",
          s" (compile ${fmtMs(state.compileMs)} · run ${fmtMs(state.execMs)})"
        )
      )
    else total

  /** Streamed stdout of a running cell, updating chunk by chunk and pinned to
    * the latest output. Hidden once the final state (with full stdout)
    * arrives.
    */
  private def liveStdoutEl(id: CellId): HtmlElement =
    val textSig = Main.liveOutVar.signal.map(_.getOrElse(id, ""))
    div(
      cls := "output stdout stdout-live",
      display <-- textSig.map(t => if t.isEmpty then "none" else "block"),
      pre(child.text <-- textSig),
      inContext { el =>
        // follow the tail as chunks arrive
        textSig --> (_ => el.ref.scrollTop = el.ref.scrollHeight.toDouble)
      }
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
              Main.keepFocus,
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
