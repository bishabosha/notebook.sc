package notebook.ui

import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js.timers
import scala.util.{Failure, Success}

import com.raquo.laminar.api.L.*
import org.scalajs.dom

import notebook.core.*

enum LayoutMode derives CanEqual:
  case Notebook, Graph

object Main:

  val viewVar: Var[Option[WorkspaceView]] = Var(None)
  val layoutVar: Var[LayoutMode] = Var(LayoutMode.Notebook)
  val statusVar: Var[String] = Var("")
  /** globally selected variable shown in the sidebar inspector: (cell, binding key) */
  val inspectVar: Var[Option[(CellId, String)]] = Var(None)
  /** heartbeat: "ok" | "kernel-dead" | "down" | "unknown" */
  val healthVar: Var[String] = Var("unknown")

  /** Bumped on UI behavior fixes; check the browser console to confirm which
    * bundle is actually loaded.
    */
  val BuildTag = "notebook-ui 2026-08-18 result-type"

  def main(args: Array[String]): Unit =
    dom.console.log(BuildTag)
    renderOnDomContentLoaded(dom.document.getElementById("app"), app)
    refresh(ApiClient.workspace())
    startHeartbeat()

  def refresh(f: Future[WorkspaceView]): Unit =
    f.onComplete {
      case Success(v) => viewVar.set(Some(v))
      case Failure(e) => notify(s"error: ${e.getMessage}")
    }

  /** Show a message in the toast area; auto-dismisses unless replaced. */
  private var notifySeq = 0
  def notify(message: String): Unit =
    statusVar.set(message)
    notifySeq += 1
    val seq = notifySeq
    timers.setTimeout(8000) { if notifySeq == seq then statusVar.set("") }

  def dismissNotification(): Unit =
    notifySeq += 1
    statusVar.set("")

  /** Poll backend health — but only while the window is visible; a hidden tab
    * sends no pulses and re-checks the moment it becomes visible again.
    */
  private def startHeartbeat(): Unit =
    def pulse(): Unit =
      if !dom.document.hidden then
        ApiClient.ping().onComplete {
          case Success(p) => healthVar.set(if p.kernelAlive then "ok" else "kernel-dead")
          case Failure(_) => healthVar.set("down")
        }
    pulse()
    timers.setInterval(5000)(pulse())
    dom.document.addEventListener("visibilitychange", _ => if !dom.document.hidden then pulse())

  /** Locally record an edited source without touching the server snapshot:
    * the workspace text updates, and the edited cell plus its transitive
    * dependents flip to Stale (mirroring what the server will conclude).
    * Used by silent blur-pushes so their responses never repaint the UI.
    */
  def foldSource(id: CellId, source: String): Unit =
    viewVar.update(_.map(foldSourceInto(_, id, source)))

  private def foldSourceInto(v: WorkspaceView, id: CellId, source: String): WorkspaceView =
    val changed = v.workspace.cell(id).exists(_.source != source)
    val ws = v.workspace.updateCell(id, source)
    if !changed then v.copy(workspace = ws)
    else
      val downstream = ws.dag.transitiveDependents(id) + id
      val states = v.states.map { s =>
        if downstream(s.id) && (s.status == CellStatus.Ok || s.status == CellStatus.Cached)
        then s.copy(status = CellStatus.Stale)
        else s
      }
      v.copy(workspace = ws, states = states)

  /** One atomic view update when a run starts: fold every dirty editor's
    * source into the local workspace (so the rebuild shows the text being
    * evaluated, not the stale server copy) and flip the run cell to Running.
    */
  def beginRun(runId: CellId, sources: Vector[CellSource]): Unit =
    viewVar.update(_.map { v0 =>
      val v1 = sources.foldLeft(v0)((v, s) => foldSourceInto(v, s.id, s.source))
      v1.copy(states =
        v1.states.map(s => if s.id == runId then s.copy(status = CellStatus.Running) else s)
      )
    })

  /** Apply a run's result; `sent` are the editor sources that travelled with
    * the request, folded into the local workspace so rebuilt editors show the
    * text the run actually used.
    */
  def applyRun(
      f: Future[RunResponse],
      sent: Vector[CellSource] = Vector.empty,
      focus: Option[CellId] = None
  ): Unit =
    f.onComplete {
      case Success(r) =>
        // text typed while the run was in flight must survive the rebuild:
        // live editor buffers win over both the sent sources and the snapshot
        val liveNow = NotebookView.liveDocs()
        viewVar.update(_.map { v =>
          val ws0 = sent.foldLeft(v.workspace)((w, s) => w.updateCell(s.id, s.source))
          val ws = liveNow.foldLeft(ws0)((w, kv) => w.updateCell(kv._1, kv._2))
          v.copy(workspace = ws.withEdges(r.edges), states = r.states)
        })
        // focus the run cell's first value in the sidebar inspector
        for
          cid <- focus
          state <- r.states.find(_.id == cid)
          key <- (if state.display.isDefined then Some("__result") else None)
            .orElse(state.bindings.headOption.map(_.name))
        do inspectVar.set(Some((cid, key)))
      case Failure(e) => notify(s"run failed: ${e.getMessage}")
    }

  def app: HtmlElement =
    div(
      child <-- viewVar.signal.map {
        case None       => div("loading…")
        case Some(view) => workspaceEl(view)
      },
      toastEl
    )

  /** Dismissible notification in its own fixed-position area, so messages
    * never reflow the toolbar.
    */
  private def toastEl: HtmlElement =
    div(
      cls := "toast",
      display <-- statusVar.signal.map(m => if m.isEmpty then "none" else "flex"),
      span(child.text <-- statusVar.signal),
      button("✕", onClick --> (_ => dismissNotification()))
    )

  private def workspaceEl(view: WorkspaceView): HtmlElement =
    val states = view.states.map(s => s.id -> s).toMap
    div(
      cls := "workspace",
      div(
        cls := "toolbar",
        h1(view.workspace.name),
        span(
          cls := "heartbeat",
          cls <-- healthVar.signal.map(h => s"hb-$h"),
          title <-- healthVar.signal.map {
            case "ok"          => "connected; kernel alive"
            case "kernel-dead" => "server connected; kernel not running"
            case "down"        => "backend unreachable"
            case _             => "checking…"
          }
        ),
        button(
          "notebook",
          onClick --> (_ => layoutVar.set(LayoutMode.Notebook))
        ),
        button(
          "graph",
          onClick --> (_ => layoutVar.set(LayoutMode.Graph))
        ),
        button(
          "+ code",
          onClick --> (_ => refresh(ApiClient.addCell(view.workspace.cells.lastOption.map(_.id), CellKind.Code)))
        ),
        button(
          "+ text",
          onClick --> (_ => refresh(ApiClient.addCell(view.workspace.cells.lastOption.map(_.id), CellKind.Text)))
        ),
        button(
          "save",
          onClick --> { _ =>
            ApiClient.save().onComplete {
              case Success(r) => notify(s"saved ${r.path} (${r.cachedOutputs} cached)")
              case Failure(e) => notify(s"save failed: ${e.getMessage}")
            }
          }
        )
      ),
      div(
        cls := "layout",
        div(
          cls := "main",
          child <-- layoutVar.signal.map {
            case LayoutMode.Notebook => NotebookView(view, states)
            case LayoutMode.Graph    => GraphView(view, states)
          }
        ),
        div(
          cls := "sidebar",
          child <-- inspectVar.signal.map(sel => sidebarContent(view, states, sel))
        )
      )
    )

  /** Sidebar inspector: renders the globally selected variable from current
    * state (so it refreshes automatically when cells re-run).
    */
  private def sidebarContent(
      view: WorkspaceView,
      states: Map[CellId, CellState],
      sel: Option[(CellId, String)]
  ): HtmlElement =
    val hint = div(cls := "sidebar-hint", "run a cell or click a variable to inspect it")
    sel match
      case None => hint
      case Some((cid, key)) =>
        states.get(cid) match
          case None => hint
          case Some(state) =>
            val entry: Option[(String, TypeInfo, DisplayValue)] =
              if key == "__result" then
                state.display.map(dv => ("(result)", state.resultType.getOrElse(TypeInfo.empty), dv))
              else state.bindings.find(_.name == key).map(b => (b.name, b.tpe, b.display))
            entry match
              case None => div(cls := "sidebar-hint", s"$key is not available — re-run $cid")
              case Some((name, tpe, dv)) =>
                div(
                  div(
                    cls := "sidebar-head",
                    span(cls := "cellref", cid),
                    code(name)
                  ),
                  // the rich type always renders as its own row — the tree is
                  // one line by default (refinement bodies fold to {…}), so
                  // simple and huge types get uniform treatment
                  if tpe.full.nonEmpty then
                    div(
                      cls := "type-section",
                      div(
                        cls := "type-full",
                        if tpe.tree.nodes.nonEmpty then TypeView(tpe.tree)
                        else span(cls := "ty-other", tpe.full)
                      )
                    )
                  else emptyNode,
                  div(cls := "sidebar-body output", DisplayView(dv, slice = Some((cid, key))))
                )
