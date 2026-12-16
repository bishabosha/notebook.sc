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

enum Dock derives CanEqual:
  case Right, Bottom

object Main:

  val viewVar: Var[Option[WorkspaceView]] = Var(None)
  val layoutVar: Var[LayoutMode] = Var(LayoutMode.Notebook)
  val statusVar: Var[String] = Var("")
  /** globally selected variable shown in the sidebar inspector: (cell, binding key) */
  val inspectVar: Var[Option[(CellId, String)]] = Var(None)
  /** pinned watch cards, each a (cell, binding key) rendered live from
    * current states — a mini dashboard riding the ordinary view updates
    */
  val pinnedVar: Var[Vector[(CellId, String)]] = Var(Vector.empty)
  /** follow: focus the live slot on each run's result; locked: never steal */
  val followVar: Var[Boolean] = Var(true)
  val dockVar: Var[Dock] =
    Var(if lsGet("nb.sidebar.dock").contains("bottom") then Dock.Bottom else Dock.Right)
  val collapsedVar: Var[Boolean] = Var(lsGet("nb.sidebar.collapsed").contains("1"))
  /** dragged sizes in px; 0 = the CSS default (27rem wide / 320px tall) */
  val sidebarWVar: Var[Double] = Var(lsGet("nb.sidebar.w").flatMap(_.toDoubleOption).getOrElse(0))
  val sidebarHVar: Var[Double] = Var(lsGet("nb.sidebar.h").flatMap(_.toDoubleOption).getOrElse(0))
  private val cardCollapsedVar: Var[Set[(CellId, String)]] = Var(Set.empty)
  // last seen display hash per pin, for the value-change flash
  private var watchSeen = Map.empty[(CellId, String), Int]

  private def lsGet(k: String): Option[String] =
    Option(dom.window.localStorage.getItem(k))
  private def lsSet(k: String, v: String): Unit =
    try dom.window.localStorage.setItem(k, v)
    catch case _: Throwable => ()

  /** Select a binding in the live slot; reopens a collapsed inspector so
    * click-to-inspect never dead-ends.
    */
  def inspect(cid: CellId, key: String): Unit =
    inspectVar.set(Some((cid, key)))
    setCollapsed(false)

  def setCollapsed(c: Boolean): Unit =
    collapsedVar.set(c)
    lsSet("nb.sidebar.collapsed", if c then "1" else "0")
  /** heartbeat: "ok" | "kernel-dead" | "down" | "unknown" */
  val healthVar: Var[String] = Var("unknown")
  /** cells currently evaluating, with their start time (for the elapsed timer) */
  val runningVar: Var[Map[CellId, Double]] = Var(Map.empty)
  /** streamed stdout of running cells, accumulated chunk by chunk */
  val liveOutVar: Var[Map[CellId, String]] = Var(Map.empty)
  /** coarse clock driving elapsed displays; ticks only while something runs */
  val nowVar: Var[Double] = Var(0)

  /** Bumped on UI behavior fixes; check the browser console to confirm which
    * bundle is actually loaded.
    */
  val BuildTag = "notebook-ui 2026-12-01 coalesced-cell-events"

  def main(args: Array[String]): Unit =
    dom.console.log(BuildTag)
    renderOnDomContentLoaded(dom.document.getElementById("app"), app)
    refresh(ApiClient.workspace())
    startHeartbeat()
    Events.start()
    // Cmd+\ / Ctrl+\ toggles the inspector
    dom.document.addEventListener(
      "keydown",
      (e: dom.KeyboardEvent) =>
        if (e.metaKey || e.ctrlKey) && e.key == "\\" then
          e.preventDefault()
          setCollapsed(!collapsedVar.now())
    )
    timers.setInterval(250) {
      if runningVar.now().nonEmpty then nowVar.set(scala.scalajs.js.Date.now())
    }

  /** Apply one server-push event. Status changes fold into the shared view
    * (so cascades paint cell by cell); the high-frequency stdout chunks stay
    * in [[liveOutVar]], which only the streaming pane subscribes to.
    */
  def handleEvent(event: WsEvent): Unit = event match
    case WsEvent.CellStarted(id) =>
      runningVar.update(_ + (id -> scala.scalajs.js.Date.now()))
      nowVar.set(scala.scalajs.js.Date.now())
      liveOutVar.update(_ - id)
      queueCellEvent(id, event)
    case WsEvent.CellStdout(id, chunk) =>
      liveOutVar.update { m =>
        val next = m.getOrElse(id, "") + chunk
        // keep the tail: enough context to follow progress without an
        // unbounded DOM text node
        m + (id -> (if next.length > 200_000 then next.takeRight(150_000) else next))
      }
    case WsEvent.CellUpdated(state) =>
      if state.status != CellStatus.Running then
        runningVar.update(_ - state.id)
        liveOutVar.update(_ - state.id)
      queueCellEvent(state.id, event)
    case WsEvent.CellSourceChanged(id, source) =>
      // server-side rewrite (widget set / spec reset): track it locally so
      // value labels parsed from the source stay live
      foldSource(id, source)
    case WsEvent.KernelRestarted =>
      runningVar.set(Map.empty)
      liveOutVar.set(Map.empty)
      notify("kernel restarted — session cleared, evaluated cells are stale")
    case WsEvent.WorkspaceChanged(message) =>
      // cells were added, removed, reordered or rewritten server-side (the
      // file was edited outside the notebook): take the server's structure
      refreshFromServer()
      if message.nonEmpty then notify(message)

  // Cell lifecycle events are applied at most once per animation frame, and
  // only the NEWEST one per cell. The server re-runs a slider's dependents
  // faster than a browser can redraw them (a 2s drag is ~90 cascades, each
  // re-sending every table and chart downstream); painting each one in turn
  // builds a backlog that replays long after the drag ended. A result that
  // was superseded before it could be shown is simply never drawn. A frame
  // callback only runs once the previous redraw has finished, so the rate
  // adapts by itself to however slow the page's charts are.
  private var pendingCellEvents = Map.empty[CellId, WsEvent]
  private var cellFlushScheduled = false

  private def queueCellEvent(id: CellId, event: WsEvent): Unit =
    pendingCellEvents = pendingCellEvents.updated(id, event)
    if !cellFlushScheduled then
      cellFlushScheduled = true
      dom.window.requestAnimationFrame(_ => flushCellEvents())

  private def flushCellEvents(): Unit =
    cellFlushScheduled = false
    val batch = pendingCellEvents
    pendingCellEvents = Map.empty
    if batch.nonEmpty then
      updateStates { s =>
        batch.get(s.id) match
          case Some(WsEvent.CellUpdated(state)) => state
          case Some(WsEvent.CellStarted(_))     => s.copy(status = CellStatus.Running)
          case _                                => s
      }
      ensureKnownCells(batch.collect { case (id, _: WsEvent.CellUpdated) => id })

  /** Rebuild the view with transformed states, preserving what's being typed:
    * live editor buffers are folded into the workspace exactly like
    * [[applyRun]] does, so a rebuild mid-run never drops keystrokes.
    */
  private def updateStates(f: CellState => CellState): Unit =
    val liveNow = NotebookView.liveDocs()
    viewVar.update(_.map { v =>
      val ws = liveNow.foldLeft(v.workspace)((w, kv) => w.updateCell(kv._1, kv._2))
      v.copy(workspace = ws, states = v.states.map(f))
    })

  /** Evaluation can materialize cells server-side (widget declarations). When
    * a state arrives for a cell the local workspace doesn't know, fetch the
    * authoritative structure so the new cell can render.
    */
  private var structureRefreshPending = false
  def ensureKnownCells(ids: Iterable[CellId]): Unit =
    val known = viewVar.now().map(_.workspace.cells.map(_.id).toSet).getOrElse(Set.empty)
    if known.nonEmpty && ids.exists(!known(_)) && !structureRefreshPending then
      structureRefreshPending = true
      val f = ApiClient.workspace()
      f.onComplete(_ => structureRefreshPending = false)
      refresh(f)

  /** Adopt the server's workspace after it changed there. Unlike
    * [[refresh]], an editor buffer is kept only when it holds an edit of the
    * user's own: an untouched buffer still shows the OLD text, and folding
    * that over the snapshot would both hide the change and, on the next run,
    * push the old text back over it.
    */
  private def refreshFromServer(): Unit =
    val before = viewVar.now().map(_.workspace)
    ApiClient.workspace().onComplete {
      case Success(v) =>
        val liveNow = NotebookView.liveDocs()
        val unsaved = liveNow.filter((id, text) => before.flatMap(_.cell(id)).exists(_.source != text))
        val ws = unsaved.foldLeft(v.workspace)((w, kv) => w.updateCell(kv._1, kv._2))
        viewVar.set(Some(v.copy(workspace = ws)))
        // an untouched buffer follows the server even while focused (the
        // per-cell signal skips a focused editor so typing is never clobbered)
        ws.cells.foreach { c =>
          if !unsaved.contains(c.id) && liveNow.get(c.id).exists(_ != c.source) then
            NotebookView.replaceBuffer(c.id, c.source)
        }
      case Failure(e) => notify(s"error: ${e.getMessage}")
    }

  def refresh(f: Future[WorkspaceView]): Unit =
    f.onComplete {
      case Success(v) =>
        // every repaint folds live editor buffers over the server snapshot,
        // so a refresh can never wipe text that hasn't been pushed yet
        val liveNow = NotebookView.liveDocs()
        val ws = liveNow.foldLeft(v.workspace)((w, kv) => w.updateCell(kv._1, kv._2))
        viewVar.set(Some(v.copy(workspace = ws)))
      case Failure(e) => notify(s"error: ${e.getMessage}")
    }

  /** Action buttons steal focus on mousedown, which blurs the editor, whose
    * silent push rebuilds the DOM mid-click — and the mouseup then lands on a
    * different node, so the click never fires (a cancel that "does nothing").
    * Applying this to a button keeps focus where it is; the click proceeds on
    * the same node and the editor's cursor survives.
    */
  val keepFocus: Modifier[HtmlElement] = onMouseDown --> (_.preventDefault())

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
    // detect a server restart under an open tab: the heartbeat and WebSocket
    // reconnect so transparently that a tab can keep running a stale JS
    // bundle against a newer server without any visible symptom
    var knownServerStart: Option[Double] = None
    def pulse(): Unit =
      if !dom.document.hidden then
        ApiClient.ping().onComplete {
          case Success(p) =>
            healthVar.set(if p.kernelAlive then "ok" else "kernel-dead")
            if p.serverStartMs != 0L then
              val start = p.serverStartMs.toDouble
              knownServerStart match
                case None => knownServerStart = Some(start)
                case Some(prev) if prev != start =>
                  knownServerStart = Some(start)
                  notify("server restarted — reload the page so the UI matches (copy unsaved edits first)")
                case _ => ()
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
    // only rebuild when the text actually differs — a no-op blur must not
    // repaint (a mid-click rebuild swallows the very click being made)
    val changed = viewVar.now().exists(_.workspace.cell(id).exists(_.source != source))
    if changed then viewVar.update(_.map(foldSourceInto(_, id, source)))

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
        // the response is the authoritative end of the run: no cell is still
        // evaluating, even if a push event got dropped along the way
        runningVar.set(Map.empty)
        liveOutVar.set(Map.empty)
        // text typed while the run was in flight must survive the rebuild:
        // live editor buffers win over both the sent sources and the snapshot
        val liveNow = NotebookView.liveDocs()
        viewVar.update(_.map { v =>
          val ws0 = sent.foldLeft(v.workspace)((w, s) => w.updateCell(s.id, s.source))
          val ws = liveNow.foldLeft(ws0)((w, kv) => w.updateCell(kv._1, kv._2))
          v.copy(workspace = ws.withEdges(r.edges), states = r.states)
        })
        // the run may have materialized widget cells this client hasn't seen
        ensureKnownCells(r.states.map(_.id))
        // focus the run cell's first value in the sidebar inspector — only
        // in follow mode; locked (and pinned cards, always) keep their view
        for
          _ <- Option.when(followVar.now())(())
          cid <- focus
          state <- r.states.find(_.id == cid)
          key <- (if state.display.isDefined then Some("__result") else None)
            .orElse(state.bindings.headOption.map(_.name))
        do inspectVar.set(Some((cid, key)))
      case Failure(e) =>
        notify(s"run failed: ${e.getMessage}")
        // the local Running marker must not outlive a failed request — a cell
        // stuck at Running would refuse further run attempts
        runningVar.set(Map.empty)
        updateStates(s => if s.status == CellStatus.Running then s.copy(status = CellStatus.Stale) else s)
    }

  /** The workspace view as a total signal; only sampled once a view exists
    * (the shell is swapped in on the first Some), so the fallback is never
    * user-visible.
    */
  private val viewSig: Signal[WorkspaceView] =
    viewVar.signal.map(
      _.getOrElse(
        WorkspaceView(Workspace("", Vector.empty, Vector.empty, Layouts(Vector.empty, Vector.empty)), Vector.empty)
      )
    )

  def app: HtmlElement =
    div(
      // the shell is built exactly ONCE: cell DOM (and above all the
      // CodeMirror editors) must survive state changes — a full rebuild per
      // update re-created every editor, which re-fired every linter, turning
      // each run into a page-load's worth of presentation-compiler traffic
      child <-- viewVar.signal.map(_.isDefined).distinct.map {
        case false => div("loading…")
        case true  => workspaceShell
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

  // scroll positions survive full rebuilds (every run repaints the tree; a
  // cell at the bottom must not jump out of view when it's run)
  private var mainScroll: Double = 0
  private var sidebarScroll: Double = 0

  private def preserveScroll(save: Double => Unit, restore: () => Double): Seq[Modifier[HtmlElement]] =
    Seq(
      inContext(el => onScroll --> (_ => save(el.ref.scrollTop))),
      onMountCallback { ctx =>
        val el = ctx.thisNode.ref
        el.scrollTop = restore()
        // once more after layout settles (editors size themselves on mount)
        dom.window.requestAnimationFrame(_ => el.scrollTop = restore())
      }
    )

  private lazy val workspaceShell: HtmlElement =
    div(
      cls := "workspace",
      div(
        cls := "toolbar",
        h1(child.text <-- viewSig.map(_.workspace.name)),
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
          keepFocus,
          onClick --> (_ => layoutVar.set(LayoutMode.Notebook))
        ),
        button(
          "graph",
          keepFocus,
          onClick --> (_ => layoutVar.set(LayoutMode.Graph))
        ),
        button(
          "+ code",
          keepFocus,
          onClick --> (_ => refresh(ApiClient.addCell(lastCellId(), CellKind.Code)))
        ),
        button(
          "+ text",
          keepFocus,
          onClick --> (_ => refresh(ApiClient.addCell(lastCellId(), CellKind.Text)))
        ),
        button(
          "save",
          keepFocus,
          onClick --> { _ =>
            // buttons no longer blur the editor, so unsaved buffers must be
            // pushed explicitly before the (queued) save persists them
            NotebookView.syncDirty()
            ApiClient.save().onComplete {
              case Success(r) => notify(s"saved ${r.path} (${r.cachedOutputs} cached)")
              case Failure(e) => notify(s"save failed: ${e.getMessage}")
            }
          }
        ),
        button(
          child.text <-- collapsedVar.signal.map(c => if c then "inspector" else "inspector ✕"),
          keepFocus,
          title := "toggle the inspector sidebar (Cmd+\\)",
          onClick --> (_ => setCollapsed(!collapsedVar.now()))
        ),
        button(
          "⟳ kernel",
          keepFocus,
          title := "force-restart the kernel — stops stuck evaluations; session bindings are lost and evaluated cells become stale",
          onClick --> { _ =>
            notify("restarting kernel…")
            // over the WebSocket when possible: an HTTP restart can queue
            // behind the very stuck run it is meant to kill. State updates
            // arrive as events (CellUpdated staleness + KernelRestarted).
            if !Events.send(WsCommand.RestartKernel) then
              ApiClient.restartKernel().onComplete {
                case Success(v) => refresh(Future.successful(v)); notify("kernel restarted")
                case Failure(e) => notify(s"kernel restart failed: ${e.getMessage}")
              }
          }
        )
      ),
      div(
        cls := "layout",
        cls("dock-bottom") <-- dockVar.signal.map(_ == Dock.Bottom),
        div(
          cls := "main",
          preserveScroll(mainScroll = _, () => mainScroll),
          child <-- layoutVar.signal.map {
            case LayoutMode.Notebook => notebookEl // stable: editors survive
            case LayoutMode.Graph    => graphEl
          }
        ),
        div(
          cls := "sidebar-resizer",
          cls("hidden") <-- collapsedVar.signal,
          title := "drag to resize; double-click to reset",
          onDblClick --> { _ =>
            sidebarWVar.set(0); sidebarHVar.set(0)
            lsSet("nb.sidebar.w", "0"); lsSet("nb.sidebar.h", "0")
          },
          onMouseDown --> (e => startSidebarResize(e))
        ),
        div(
          cls := "sidebar",
          cls("hidden") <-- collapsedVar.signal,
          styleAttr <-- dockVar.signal
            .combineWith(sidebarWVar.signal, sidebarHVar.signal)
            .map { (d, w, h) =>
              d match
                case Dock.Right  => if w > 0 then s"width:${w.toInt}px" else ""
                case Dock.Bottom => if h > 0 then s"height:${h.toInt}px" else ""
            },
          preserveScroll(sidebarScroll = _, () => sidebarScroll),
          sidebarToolbar,
          div(
            cls := "live-slot",
            child <-- inspectVar.signal.combineWith(viewSig).map { (sel, v) =>
              sidebarContent(v, v.states.map(s => s.id -> s).toMap, sel)
            }
          ),
          children <-- pinnedVar.signal
            .combineWith(viewSig, cardCollapsedVar.signal)
            .map { (pins, v, folded) =>
              val states = v.states.map(s => s.id -> s).toMap
              pins.map(p => watchCard(states, p, folded(p)))
            }
        )
      )
    )

  /** Sticky inspector controls: follow/lock, pin the live selection, flip
    * the dock edge, collapse.
    */
  private lazy val sidebarToolbar: HtmlElement =
    div(
      cls := "sidebar-toolbar",
      button(
        child.text <-- followVar.signal.map(f => if f then "following" else "locked"),
        cls("active") <-- followVar.signal,
        title := "follow: each run focuses its result here; locked: keep the current selection",
        keepFocus,
        onClick --> (_ => followVar.update(!_))
      ),
      button(
        "pin",
        title := "pin the current selection as a live watch card",
        keepFocus,
        onClick --> { _ =>
          inspectVar.now().foreach(sel => pinnedVar.update(p => if p.contains(sel) then p else p :+ sel))
        }
      ),
      span(cls := "toolbar-spacer"),
      button(
        child.text <-- dockVar.signal.map {
          case Dock.Right  => "dock ↓"
          case Dock.Bottom => "dock →"
        },
        title := "move the inspector between the right and bottom edges",
        keepFocus,
        onClick --> { _ =>
          val next = if dockVar.now() == Dock.Right then Dock.Bottom else Dock.Right
          dockVar.set(next)
          lsSet("nb.sidebar.dock", if next == Dock.Bottom then "bottom" else "right")
        }
      ),
      button(
        "✕",
        title := "collapse the inspector (Cmd+\\ toggles)",
        keepFocus,
        onClick --> (_ => setCollapsed(true))
      )
    )

  /** One pinned watch: the same live lookup the live slot uses, so every
    * card repaints as cascades land; a value change flashes the card edge.
    */
  private def watchCard(
      states: Map[CellId, CellState],
      pin: (CellId, String),
      folded: Boolean
  ): HtmlElement =
    val (cid, key) = pin
    val entry = states.get(cid).flatMap(entryFor(_, key))
    val hash = entry.map(_._3.hashCode)
    val changed = hash.exists(h => watchSeen.get(pin).exists(_ != h))
    hash.foreach(h => watchSeen = watchSeen.updated(pin, h))
    div(
      cls := "watch-card",
      cls("flash") := changed,
      div(
        cls := "watch-head",
        span(cls := "cellref", cid),
        code(entry.map(_._1).getOrElse(key)),
        span(cls := "toolbar-spacer"),
        button(
          if folded then "▸" else "▾",
          title := "collapse this watch",
          keepFocus,
          onClick --> (_ => cardCollapsedVar.update(f => if f(pin) then f - pin else f + pin))
        ),
        button(
          "✕",
          title := "unpin this watch",
          keepFocus,
          onClick --> { _ =>
            pinnedVar.update(_.filterNot(_ == pin))
            watchSeen -= pin
          }
        )
      ),
      if folded then emptyNode
      else
        entry match
          case None => div(cls := "sidebar-hint", s"$key is not available — re-run $cid")
          case Some((_, _, dv)) =>
            div(cls := "sidebar-body output", DisplayView(dv, slice = Some((cid, key))))
    )

  private def startSidebarResize(e: org.scalajs.dom.MouseEvent): Unit =
    e.preventDefault()
    val bottom = dockVar.now() == Dock.Bottom
    val move: scala.scalajs.js.Function1[dom.MouseEvent, Unit] = ev =>
      if bottom then
        val h = (dom.window.innerHeight - ev.clientY - 12)
          .max(140.0)
          .min(dom.window.innerHeight * 0.7)
        sidebarHVar.set(h)
      else
        val w = (dom.window.innerWidth - ev.clientX - 12)
          .max(288.0)
          .min(dom.window.innerWidth * 0.6)
        sidebarWVar.set(w)
    lazy val up: scala.scalajs.js.Function1[dom.MouseEvent, Unit] = { (_: dom.MouseEvent) =>
      dom.document.removeEventListener("mousemove", move)
      dom.document.removeEventListener("mouseup", up)
      lsSet("nb.sidebar.w", sidebarWVar.now().toString)
      lsSet("nb.sidebar.h", sidebarHVar.now().toString)
    }
    dom.document.addEventListener("mousemove", move)
    dom.document.addEventListener("mouseup", up)

  private def lastCellId(): Option[CellId] =
    viewVar.now().flatMap(_.workspace.cells.lastOption).map(_.id)

  // both created once; the graph re-renders per view change (cheap SVG), the
  // notebook keys per-cell DOM by id so nothing is rebuilt needlessly
  private lazy val notebookEl: HtmlElement = NotebookView.live(viewSig)
  private lazy val graphEl: HtmlElement =
    div(child <-- viewSig.map(v => GraphView(v, v.states.map(s => s.id -> s).toMap)))

  /** Sidebar inspector: renders the globally selected variable from current
    * state (so it refreshes automatically when cells re-run).
    */
  private def entryFor(state: CellState, key: String): Option[(String, TypeInfo, DisplayValue)] =
    if key == "__result" then
      state.display.map(dv => ("(result)", state.resultType.getOrElse(TypeInfo.empty), dv))
    else state.bindings.find(_.name == key).map(b => (b.name, b.tpe, b.display))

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
            val entry = entryFor(state, key)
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
