package notebook.ui

import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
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

  /** Bumped on UI behavior fixes; check the browser console to confirm which
    * bundle is actually loaded.
    */
  val BuildTag = "notebook-ui 2026-08-17 silent-blur"

  def main(args: Array[String]): Unit =
    dom.console.log(BuildTag)
    renderOnDomContentLoaded(dom.document.getElementById("app"), app)
    refresh(ApiClient.workspace())

  def refresh(f: Future[WorkspaceView]): Unit =
    f.onComplete {
      case Success(v) => viewVar.set(Some(v))
      case Failure(e) => statusVar.set(s"error: ${e.getMessage}")
    }

  /** Locally record an edited source without touching the server snapshot:
    * the workspace text updates, and the edited cell plus its transitive
    * dependents flip to Stale (mirroring what the server will conclude).
    * Used by silent blur-pushes so their responses never repaint the UI.
    */
  def foldSource(id: CellId, source: String): Unit =
    viewVar.update(_.map { v =>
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
    })

  /** Optimistic feedback: the run cell shows Running the moment it is clicked. */
  def markRunning(id: CellId): Unit =
    viewVar.update(_.map { v =>
      v.copy(states = v.states.map(s => if s.id == id then s.copy(status = CellStatus.Running) else s))
    })

  /** Apply a run's result; `sent` are the editor sources that travelled with
    * the request, folded into the local workspace so rebuilt editors show the
    * text the run actually used.
    */
  def applyRun(f: Future[RunResponse], sent: Vector[CellSource] = Vector.empty): Unit =
    f.onComplete {
      case Success(r) =>
        viewVar.update(_.map { v =>
          val ws = sent.foldLeft(v.workspace)((w, s) => w.updateCell(s.id, s.source))
          v.copy(workspace = ws.withEdges(r.edges), states = r.states)
        })
        statusVar.set("")
      case Failure(e) => statusVar.set(s"run failed: ${e.getMessage}")
    }

  def app: HtmlElement =
    div(
      child <-- viewVar.signal.map {
        case None       => div("loading…")
        case Some(view) => workspaceEl(view)
      }
    )

  private def workspaceEl(view: WorkspaceView): HtmlElement =
    val states = view.states.map(s => s.id -> s).toMap
    div(
      div(
        cls := "toolbar",
        h1(view.workspace.name),
        span(child.text <-- statusVar.signal),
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
              case Success(r) => statusVar.set(s"saved ${r.path} (${r.cachedOutputs} cached)")
              case Failure(e) => statusVar.set(s"save failed: ${e.getMessage}")
            }
          }
        )
      ),
      child <-- layoutVar.signal.map {
        case LayoutMode.Notebook => NotebookView(view, states)
        case LayoutMode.Graph    => GraphView(view, states)
      }
    )
