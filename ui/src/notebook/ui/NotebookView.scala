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

  /** Replace an editor's text from outside (the server's copy changed and
    * the buffer held no edit of the user's) — by cell id.
    */
  private var bufferSetters: Map[CellId, String => Unit] = Map.empty
  private[ui] def replaceBuffer(id: CellId, source: String): Unit =
    bufferSetters.get(id).foreach(_(source))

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

  /** Keyed, signal-driven notebook: each cell's DOM is built once per id and
    * kept alive across state changes. This is what makes runs cheap — a full
    * rebuild re-created every CodeMirror editor, and every recreated editor
    * re-fired its linter (a presentation-compiler compile per cell, per
    * repaint).
    */
  def live(viewSig: Signal[WorkspaceView]): HtmlElement =
    val cellsSig: Signal[Vector[Cell]] = viewSig.map { v =>
      val order = v.workspace.layouts.notebook
      order.flatMap(v.workspace.cell) ++ v.workspace.cells.filterNot(c => order.contains(c.id))
    }
    // managed cells are hard-attached to their owner: no insert point between
    // a cell and a following managed cell (the server would skip past the run
    // anyway)
    val beforeManagedSig: Signal[Set[CellId]] = cellsSig.map { cs =>
      cs.iterator
        .zip(cs.iterator.drop(1))
        .collect { case (c, next) if next.managedBy.isDefined => c.id }
        .toSet
    }
    div(
      insertBar(after = None, hiddenSig = Signal.fromValue(false)),
      children <-- cellsSig.split(_.id) { (id, initial, cellSig) =>
        val stateSig = viewSig.map(_.states.find(_.id == id)).distinct
        div(
          cellEl(id, initial, cellSig, stateSig),
          insertBar(after = Some(id), hiddenSig = beforeManagedSig.map(_.contains(id)).distinct)
        )
      }
    )

  /** Slim divider offering to insert a cell at this position (visible on hover). */
  private def insertBar(after: Option[CellId], hiddenSig: Signal[Boolean]): HtmlElement =
    div(
      cls := "insert-bar",
      display <-- hiddenSig.map(h => if h then "none" else ""),
      button("+ code", Main.keepFocus, onClick --> (_ => Main.refresh(ApiClient.addCell(after, CellKind.Code)))),
      button("+ text", Main.keepFocus, onClick --> (_ => Main.refresh(ApiClient.addCell(after, CellKind.Text))))
    )

  private def cellEl(
      id: CellId,
      initial: Cell,
      cellSig: Signal[Cell],
      stateSig: Signal[Option[CellState]]
  ): HtmlElement =
    val sourceVar = Var(initial.source)

    def runCell(): Unit =
      // ignore run requests while this cell already evaluates: the FIFO chain
      // would queue a duplicate run that re-runs the cell the moment a cancel
      // kills the current one — making cancellation look broken
      val alreadyRunning = Main.viewVar
        .now()
        .exists(_.states.exists(s => s.id == id && s.status == CellStatus.Running))
      if !alreadyRunning then
        // one atomic request: every dirty editor's source travels with the run,
        // so evaluation can never race ahead of (or miss) pending edits
        val sources = dirtySources()
        Main.beginRun(id, sources)
        Main.applyRun(ApiClient.run(id, sources), sources, focus = Some(id))

    def pushSource(source: String): Unit =
      // silent persistence: fold locally, ignore the response — a truthful
      // but mid-flight "stale" snapshot must never repaint over a run.
      // Compare against the CURRENT workspace text, not a mount-time snapshot.
      val serverSource = Main.viewVar.now().flatMap(_.workspace.cell(id)).map(_.source)
      if !serverSource.contains(source) then
        Main.foldSource(id, source)
        ApiClient.updateCell(id, source) // enqueued; response discarded

    def cancelCell(): Unit =
      // the interrupt itself travels over the WebSocket (immune to HTTP
      // connection queuing); the POST below is belt-and-braces plus the
      // response that drives the escalation toast
      Events.send(WsCommand.CancelCell(id))
      ApiClient.cancel(id).onComplete {
        case scala.util.Success(r) if !r.delivered =>
          Main.notify("nothing to cancel — the kernel is not evaluating")
        case scala.util.Failure(e) => Main.notify(s"cancel failed: ${e.getMessage}")
        case _ =>
          // interrupt delivered; if the code ignores it, point at the escalation
          scala.scalajs.js.timers.setTimeout(5000) {
            if Main.runningVar.now().contains(id) then
              Main.notify(s"$id is still running — it ignores interrupts; use ⟳ kernel to force-stop")
          }
      }

    val statusSig: Signal[CellStatus] =
      stateSig.map(_.map(_.status).getOrElse(CellStatus.Idle)).distinct
    // elapsed ticker: only rendered while this cell is in runningVar
    val elapsedSig = Main.runningVar.signal.combineWith(Main.nowVar.signal).map { (running, now) =>
      running.get(id).map(start => f"${((now - start) / 1000).max(0)}%.1fs").getOrElse("")
    }
    div(
      cls := "cell",
      div(
        cls := "cell-head",
        span(id),
        span(
          cls <-- statusSig.map(s => s"status-$s"),
          child.text <-- statusSig.map(_.toString)
        ),
        child <-- statusSig.combineWith(stateSig).map { (status, state) =>
          if status == CellStatus.Running then
            span(cls := "elapsed", child.text <-- elapsedSig)
          else state.filter(_.durationMs > 0).map(durationEl).getOrElse(emptyNode)
        },
        if initial.managedBy.isDefined then span(cls := "managed-badge", "widget") else emptyNode,
        span(styleAttr := "margin-left:auto"),
        child <-- statusSig.map { status =>
          if status == CellStatus.Running then
            button("cancel", Main.keepFocus, onClick --> (_ => cancelCell()))
          else button("run", Main.keepFocus, onClick --> (_ => runCell()))
        },
        // managed cells share their owner's lifecycle; no independent delete
        if initial.managedBy.isDefined then emptyNode
        else button("✕", Main.keepFocus, onClick --> (_ => Main.refresh(ApiClient.removeCell(id))))
      ),
      div(
        cls := "cell-body",
        initial.widget match
          case Some(_) =>
            // rebuild the control only when the declaration itself changes
            // (new options, new bounds) — value updates flow through signals
            child <-- cellSig.map(_.widget).distinct.map {
              case Some(w) => widgetControl(id, w, cellSig)
              case None    => emptyNode
            }
          case None =>
            initial.kind match
              case CellKind.Code => codeEditor(id, sourceVar, cellSig, runCell, pushSource)
              case CellKind.Text => textEditor(id, initial, sourceVar, cellSig, pushSource)
        ,
        liveStdoutEl(id),
        child <-- stateSig.map(_.map(outputEl).getOrElse(emptyNode))
      )
    )

  /** A managed widget cell renders as its control, not an editor. The current
    * value is parsed from the cell's one-line source; changes ride the events
    * socket (HTTP fallback), and the resulting cascade streams back as
    * ordinary cell events.
    */
  private def widgetControl(id: CellId, w: Widget, cellSig: Signal[Cell]): HtmlElement =
    def currentOf(c: Cell): String =
      c.widget
        .flatMap(cw => WidgetSpec.parseValue(cw.name, cw.spec, c.source))
        .getOrElse(WidgetSpec.defaultValue(w.spec))
    def latest(): String =
      Main.viewVar.now().flatMap(_.workspace.cell(id)).map(currentOf).getOrElse("")
    def send(value: String): Unit =
      // optimistic: fold the rewrite locally so labels (and the next
      // `latest()` — the button's increment!) never act on a stale source;
      // the server's CellSourceChanged echo then confirms it
      val newSource = WidgetSpec.sourceFor(w.name, w.spec, value)
      Main.foldSource(id, newSource)
      // a large value (a pasted file in a form's text area) goes over HTTP:
      // it can exceed what one WebSocket frame carries
      if value.length > 16000 || !Events.send(WsCommand.SetWidget(id, value)) then
        Main.applyRun(ApiClient.setWidget(id, value), sent = Vector(CellSource(id, newSource)))
    val valueSig = cellSig.map(currentOf).distinct
    // newest slider value not yet sent this frame
    var pendingDrag: Option[String] = None
    div(
      cls := "cell-widget",
      span(cls := "widget-label", code(w.name)),
      w.spec match
        case WidgetSpec.Select(options, _) =>
          select(
            options.map(o => option(value := o, o)),
            inContext { el =>
              Seq(
                valueSig --> { v => if el.ref.value != v then el.ref.value = v },
                onChange.mapToValue --> (v => send(v))
              )
            }
          )
        case WidgetSpec.TextInput(_) =>
          input(
            typ := "text",
            inContext { el =>
              Seq(
                valueSig --> { v =>
                  if org.scalajs.dom.document.activeElement != el.ref && el.ref.value != v then
                    el.ref.value = v
                },
                onKeyDown.filter(_.key == "Enter") --> (_ => send(el.ref.value)),
                onBlur --> (_ => if el.ref.value != latest() then send(el.ref.value))
              )
            }
          )
        case WidgetSpec.IntSlider(min, max, step, _) =>
          div(
            cls := "widget-slider",
            input(
              typ := "range",
              minAttr := min.toString,
              maxAttr := max.toString,
              stepAttr := step.toString,
              inContext { el =>
                Seq(
                  // don't fight the thumb mid-drag: a late echo of an older
                  // applied value must not snap the slider backwards
                  valueSig --> { v =>
                    if org.scalajs.dom.document.activeElement != el.ref && el.ref.value != v then
                      el.ref.value = v
                  },
                  // stream while dragging — at most one value per animation
                  // frame (a pointer can fire faster), newest wins; the server
                  // coalesces latest-wins too. Never stream over HTTP.
                  onInput.mapToValue --> { v =>
                    if Events.connected then
                      val idle = pendingDrag.isEmpty
                      pendingDrag = Some(v)
                      if idle then
                        org.scalajs.dom.window.requestAnimationFrame { _ =>
                          val latestValue = pendingDrag
                          pendingDrag = None
                          latestValue.foreach(send)
                        }
                  },
                  // release commits (and is the whole path when the socket is
                  // down); an already-applied value is skipped server-side
                  onChange.mapToValue --> (v => send(v))
                )
              }
            ),
            span(cls := "widget-value", child.text <-- valueSig)
          )
        case WidgetSpec.Button(label) =>
          button(
            label,
            Main.keepFocus,
            onClick --> (_ => send((latest().toIntOption.getOrElse(0) + 1).toString))
          )
        case WidgetSpec.Form(formFields) => formControl(w.name, formFields, valueSig, latest, send)
        case WidgetSpec.ReactiveVar(tpe) =>
          span(cls := "widget-note", s"reactive var · ${shortTypeName(tpe)}")
    )

  /** Display-only shortening of the macro-captured (fully qualified) type in
    * a reactive var's spec — the FQN belongs in the generated source, not on
    * screen (`scala.collection.immutable.Vector[scala.Predef.String]` →
    * `Vector[String]`).
    */
  private def shortTypeName(tpe: String): String =
    tpe.replaceAll("""[A-Za-z_][A-Za-z0-9_]*\.""", "")

  /** A form: field edits stay local to the control; submit sends the whole
    * value atomically, so dependents re-run once with a consistent snapshot.
    */
  private def formControl(
      name: String,
      formFields: Vector[FormField],
      valueSig: Signal[String],
      latest: () => String,
      send: String => Unit
  ): HtmlElement =
    // raw element handles per field: read on submit, write on external change
    var elems = Map.empty[String, org.scalajs.dom.Element]
    // per-field default restorers, for the reset button (local draft only —
    // like typing, nothing is sent until submit)
    var resets = List.empty[() => Unit]
    def readOf(el: org.scalajs.dom.Element): String = el match
      case i: org.scalajs.dom.html.Input    => i.value
      case s: org.scalajs.dom.html.Select   => s.value
      case t: org.scalajs.dom.html.TextArea => t.value
      case _                                => ""
    def writeTo(el: org.scalajs.dom.Element, v: String): Unit = el match
      case i: org.scalajs.dom.html.Input    => i.value = v
      case s: org.scalajs.dom.html.Select   => s.value = v
      case t: org.scalajs.dom.html.TextArea => t.value = v
      case _                                => ()

    def fieldEl(f: FormField): HtmlElement =
      val default = WidgetSpec.defaultValue(FieldSpec.widen(f.spec))
      val init = WidgetSpec
        .decodeFields(latest())
        .getOrElse(f.name, default)
      val localSlider = Var(init)
      resets ::= { () =>
        elems.get(f.name).foreach(writeTo(_, default))
        localSlider.set(default)
      }
      val control: HtmlElement = f.spec match
        case FieldSpec.Select(options, _) =>
          select(
            options.map(o => option(value := o, o)),
            onMountCallback { ctx =>
              writeTo(ctx.thisNode.ref, init)
              elems += f.name -> ctx.thisNode.ref
            }
          )
        case FieldSpec.TextInput(_) =>
          input(
            typ := "text",
            onMountCallback { ctx =>
              writeTo(ctx.thisNode.ref, init)
              elems += f.name -> ctx.thisNode.ref
            }
          )
        case FieldSpec.TextArea(_) =>
          textArea(
            rows := 4,
            onMountCallback { ctx =>
              writeTo(ctx.thisNode.ref, init)
              elems += f.name -> ctx.thisNode.ref
            }
          )
        case FieldSpec.IntSlider(min, max, step, _) =>
          div(
            cls := "widget-slider",
            input(
              typ := "range",
              minAttr := min.toString,
              maxAttr := max.toString,
              stepAttr := step.toString,
              onMountCallback { ctx =>
                writeTo(ctx.thisNode.ref, init)
                elems += f.name -> ctx.thisNode.ref
              },
              onInput.mapToValue --> localSlider // local display only, no send
            ),
            span(cls := "widget-value", child.text <-- localSlider.signal)
          )
      div(cls := "form-field", span(cls := "widget-label", code(f.name)), control)

    def submit(): Unit =
      send(
        WidgetSpec.encodeFields(
          formFields.map(f => f.name -> elems.get(f.name).map(readOf).getOrElse(""))
        )
      )

    div(
      cls := "widget-form",
      formFields.map(fieldEl),
      div(
        cls := "form-buttons",
        button("reset", cls := "form-reset", Main.keepFocus, onClick --> (_ => resets.foreach(_()))),
        button("submit", cls := "form-submit", Main.keepFocus, onClick --> (_ => submit()))
      ),
      // a submit from elsewhere (another client) resets fields not being edited
      valueSig --> { encoded =>
        val vals = WidgetSpec.decodeFields(encoded)
        elems.foreach { (n, el) =>
          if org.scalajs.dom.document.activeElement != el then vals.get(n).foreach(writeTo(el, _))
        }
      }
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
      id: CellId,
      sourceVar: Var[String],
      cellSig: Signal[Cell],
      runCell: () => Unit,
      pushSource: String => Unit
  ): HtmlElement =
    var handle: Option[Editor.Handle] = None
    div(
      cls := "cell-editor",
      onMountUnmountCallback(
        mount = ctx =>
          val h = Editor.create(ctx.thisNode.ref, id, sourceVar.now(), sourceVar, runCell, pushSource)
          handle = Some(h)
          liveEditors = liveEditors.updated(id, () => h.source)
          bufferSetters = bufferSetters.updated(
            id,
            src =>
              if h.source != src then
                h.setSource(src)
                sourceVar.set(src)
          )
        ,
        unmount = _ =>
          liveEditors -= id
          bufferSetters -= id
          handle.foreach(_.destroy())
          handle = None
      ),
      // the editor outlives repaints, so external source changes (another
      // client, a server-side rewrite) update the doc in place — never while
      // the user is typing in it
      cellSig.map(_.source).distinct --> { src =>
        handle.foreach { h =>
          if !h.hasFocus && h.source != src then
            h.setSource(src)
            sourceVar.set(src)
        }
      }
    )

  private def textEditor(
      id: CellId,
      initial: Cell,
      sourceVar: Var[String],
      cellSig: Signal[Cell],
      pushSource: String => Unit
  ): HtmlElement =
    textArea(
      rows := math.max(3, initial.source.linesIterator.length + 1),
      defaultValue := initial.source,
      onInput.mapToValue --> sourceVar,
      onBlur.mapToValue --> (v => pushSource(v)),
      onMountUnmountCallback(
        mount = _ => liveEditors = liveEditors.updated(id, () => sourceVar.now()),
        unmount = _ => liveEditors -= id
      ),
      inContext { el =>
        cellSig.map(_.source).distinct --> { src =>
          if org.scalajs.dom.document.activeElement != el.ref && el.ref.value != src then
            el.ref.value = src
            sourceVar.set(src)
        }
      }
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
      state.warnings.map(w => div(cls := "output warning", s"⚠ $w")),
      if entries.nonEmpty then
        div(
          cls := "cell-vars",
          entries.map { (key, name, tpe) =>
            div(
              cls := "var-chip",
              Main.keepFocus,
              cls("selected") <-- Main.inspectVar.signal.map(_.contains((state.id, key))),
              onClick --> (_ => Main.inspect(state.id, key)),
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
