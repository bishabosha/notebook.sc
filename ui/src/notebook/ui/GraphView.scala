package notebook.ui

import com.raquo.laminar.api.L.*
import org.scalajs.dom

import notebook.core.*

/** Node-canvas layout: cells as draggable nodes, DAG edges as arrows.
  * The engine is layout-agnostic; this and [[NotebookView]] render the same
  * workspace.
  */
object GraphView:

  private val NodeW = 150.0
  private val NodeH = 44.0

  def apply(wsView: WorkspaceView, states: Map[CellId, CellState]): HtmlElement =
    val positions0: Map[CellId, (Double, Double)] =
      wsView.workspace.layouts.graph.map(p => p.id -> (p.x, p.y)).toMap
    val positionsVar = Var(
      wsView.workspace.cells.zipWithIndex.map { (c, i) =>
        c.id -> positions0.getOrElse(c.id, (40.0 + 60.0 * i, 40.0 + 80.0 * i))
      }.toMap
    )
    val draggingVar = Var(Option.empty[(CellId, Double, Double)]) // id, grab offset

    import svg.*
    div(
      svg(
        cls := "graph",
        width := "100%",
        height := "480",
        defs(
          marker(
            idAttr := "arrow",
            markerWidth := "10",
            markerHeight := "10",
            refX := "9",
            refY := "3",
            orient := "auto",
            path(d := "M0,0 L9,3 L0,6", fill := "context-stroke")
          )
        ),
        // edges: from depends on to (arrow points from dependency to dependent)
        children <-- positionsVar.signal.map { pos =>
          wsView.workspace.edges.flatMap { e =>
            for
              (fx, fy) <- pos.get(e.from)
              (tx, ty) <- pos.get(e.to)
            yield line(
              cls := "edge",
              x1 := (tx + NodeW / 2).toString,
              y1 := (ty + NodeH).toString,
              x2 := (fx + NodeW / 2).toString,
              y2 := fy.toString
            )
          }
        },
        children <-- positionsVar.signal.map { pos =>
          wsView.workspace.cells.map { cell =>
            val (nx, ny) = pos.getOrElse(cell.id, (40.0, 40.0))
            val status = states.get(cell.id).map(_.status).getOrElse(CellStatus.Idle)
            g(
              cls := "node",
              transform := s"translate($nx,$ny)",
              rect(width := NodeW.toString, height := NodeH.toString),
              text(
                x := "10",
                y := "18",
                cell.id + " · " + cell.kind.toString.toLowerCase
              ),
              text(
                x := "10",
                y := "36",
                cls := s"status-$status",
                status.toString
              ),
              onPointerDown --> { ev =>
                val (px, py) = pos.getOrElse(cell.id, (0.0, 0.0))
                draggingVar.set(Some((cell.id, ev.clientX - px, ev.clientY - py)))
              }
            )
          }
        },
        onPointerMove --> { ev =>
          draggingVar.now().foreach { (id, dx, dy) =>
            positionsVar.update(_.updated(id, (ev.clientX - dx, ev.clientY - dy)))
          }
        },
        onPointerUp --> { _ =>
          draggingVar.now().foreach { (id, _, _) =>
            positionsVar.now().get(id).foreach { (x, y) =>
              Main.refresh(ApiClient.moveNode(id, x, y))
            }
          }
          draggingVar.set(None)
        }
      )
    )
