package notebook.server

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.collection.mutable
import scala.util.control.NonFatal

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}

import notebook.core.*
import notebook.core.KernelProtocol.{KernelRequest, KernelResponse}
import notebook.core.Protocol.cellStateCodec

/** Holds the live workspace: cells, the reactive DAG, per-cell evaluation
  * state, and the sidecar output cache. Evaluating a cell re-evaluates its
  * transitive dependents (and lazily evaluates missing upstream cells first).
  */
final class WorkspaceService(
    filePath: Path,
    kernel: KernelClient,
    pc: PcService,
    initial: Workspace,
    /** re-resolve + restart kernel/pc for a new toolchain: (dependency
      * coordinates, `using scala` version, `using options` flags)
      */
    onToolchainChanged: (Vector[String], Option[String], Vector[String]) => Unit = (_, _, _) => (),
    /** server-push sink: cell lifecycle events stream to connected clients */
    publish: WsEvent => Unit = _ => ()
):

  private var workspace: Workspace = initial
  private var dag: Dag = initial.dag
  private var states: Map[CellId, CellState] = Map.empty
  // cells evaluated successfully in the current kernel session
  private var sessionOk: Set[CellId] = Set.empty
  // cells whose top-level import set changed since their last applied source
  // — the next run sweeps every cell below them (imports have no DAG edges)
  private val importChangedRoots = mutable.Set.empty[CellId]
  // parse-level import clauses per source, memoized (recomputing hashes would
  // parse every cell otherwise); bounded — an edit-heavy session grows keys.
  // Declared before the constructor's refreshStates() call, which hashes.
  private val importScanMemo = mutable.Map.empty[String, Vector[String]]
  private def importsIn(source: String): Vector[String] =
    if importScanMemo.size > 512 then importScanMemo.clear()
    importScanMemo.getOrElseUpdate(source, CellScan.imports(source))
  // --- cancellation bookkeeping, written outside the service lock ---
  // cell the kernel is evaluating right now (kernel-side interrupt target)
  @volatile private var currentEval: Option[CellId] = None
  // is a run in flight? (scopes pendingCancels to the current run)
  @volatile private var runActive = false
  // cancels for cells the cascade has not reached yet: honored by failing the
  // cell as "cancelled" instead of evaluating it
  private val pendingCancels = java.util.concurrent.ConcurrentHashMap.newKeySet[CellId]()
  // reactive-var managed cells whose vars were written during the current run;
  // re-run (with their dependents) after the primary cascade. Guarded by the
  // run lock.
  private val pendingVarRuns = mutable.LinkedHashSet.empty[CellId]
  // last cell that wrote each pending var cell — names the culprit when a
  // write fails to converge
  private val lastVarWriter = mutable.Map.empty[CellId, CellId]
  private var toolchain: (Vector[String], Option[String], Vector[String]) =
    toolchainOf(initial.cells)

  private def toolchainOf(cells: Vector[Cell]) =
    (
      UsingDirectives.allDependencies(cells),
      UsingDirectives.scalaVersion(cells),
      UsingDirectives.scalacOptions(cells)
    )

  refreshStates()
  loadCache()

  private def cacheDir: Path =
    filePath.resolveSibling(filePath.getFileName.toString + ".cache")

  /** Each cell's hash covers the import clauses inherited from code cells
    * above it (notebook order — the same scope the kernel injects), so an
    * upstream import edit invalidates cached outputs below even though no
    * DAG edge records import-provided names. Cells absent from the layout
    * inherit everything, mirroring [[visibleAbove]].
    */
  private def currentHashes: Map[CellId, String] =
    val clausesById = workspace.cells.iterator
      .filter(_.kind == CellKind.Code)
      .map(c => c.id -> importsIn(c.source))
      .toMap
    val inheritedByCell = mutable.Map.empty[CellId, Vector[String]]
    var acc = Vector.empty[String]
    for cid <- workspace.layouts.notebook do
      inheritedByCell(cid) = acc
      acc = acc ++ clausesById.getOrElse(cid, Vector.empty)
    val all = acc
    Hashing.cellHashes(workspace.cells, dag, id => inheritedByCell.getOrElse(id, all))

  def view: WorkspaceView = synchronized {
    WorkspaceView(workspace.withEdges(dag.edges), orderedStates)
  }

  /** Sources to inline above a probe of `id`, so cross-cell names resolve
    * from sources alone (no evaluation needed). Two contributions:
    *
    *   - the recorded transitive DAG dependencies — authoritative once the
    *     cell has evaluated (or edges were loaded from the file);
    *   - name resolution for everything else: a cell that has never run has
    *     no edges yet, so any name its live source references is looked up
    *     among the other cells' top-level definitions and the defining cells
    *     are inlined too (closed to a fixpoint — definers may themselves
    *     reference further cells).
    *
    * Inlined in notebook order; template bodies accept forward references,
    * so ordering never breaks resolution.
    */
  def probeContext(id: CellId, source: String): Vector[String] = synchronized {
    def closure(frontier: Set[CellId], acc: Set[CellId]): Set[CellId] =
      if frontier.isEmpty then acc
      else
        val next = frontier.flatMap(dag.dependenciesOf) -- acc
        closure(next, acc ++ next)

    val layout = workspace.layouts.notebook
    val ordered =
      (layout.flatMap(workspace.cell) ++
        workspace.cells.filterNot(c => layout.contains(c.id)))
        .filter(c => c.kind == CellKind.Code && c.id != id)
    val defsBy = ordered.map(c => c.id -> CellScan.defs(c.source)).toMap
    // one coordinate system for "above/below": the notebook layout
    val layoutPos = layout.zipWithIndex.toMap
    def posOf(cid: CellId): Int = layoutPos.getOrElse(cid, Int.MaxValue - 1)
    val myPos = layoutPos.getOrElse(id, Int.MaxValue)

    val included = mutable.LinkedHashSet.empty[CellId]
    // dag-seeded context obeys notebook-order visibility too: old edges may
    // point below (recorded before scoping), and the kernel now refuses those
    (closure(Set(id), Set.empty) - id)
      .foreach(d => if defsBy.contains(d) && posOf(d) < myPos then included += d)

    val ownDefs = CellScan.defs(source)
    var changed = true
    while changed do
      changed = false
      val sourcesNow = source +: ordered.filter(c => included(c.id)).map(_.source)
      val provided = ownDefs ++ included.flatMap(defsBy)
      val unresolved = sourcesNow.flatMap(CellScan.refs).toSet -- provided
      for name <- unresolved do
        // definitions are visible only BELOW their cell: the closest definer
        // above wins; a definer below is deliberately out of scope
        val definers = ordered.filter(c =>
          defsBy(c.id).contains(name) && posOf(c.id) < myPos
        )
        val pick = definers.maxByOption(c => posOf(c.id))
        // a half-typed identifier is an unresolved PREFIX of its target —
        // include cells above defining longer names it starts, so
        // completions can offer them (bounded: two chars minimum)
        val prefixDefiners =
          if name.length < 2 then Vector.empty
          else
            ordered.filter(c =>
              posOf(c.id) < myPos
                && defsBy(c.id).exists(d => d.length > name.length && d.startsWith(name))
            )
        (pick.toVector ++ prefixDefiners).foreach { c =>
          if !included(c.id) then
            included += c.id
            changed = true
        }
    ordered.filter(c => included(c.id)).map(_.source)
  }

  def updateCell(id: CellId, source: String): WorkspaceView = synchronized {
    applySource(id, source)
    syncDeps()
    refreshStates()
    view
  }

  /** Update a cell's source; if it actually changed, the cell and its
    * transitive dependents are no longer session-consistent — a later run must
    * re-evaluate them rather than trust the kernel's existing bindings.
    */
  private def applySource(id: CellId, source: String): Unit =
    workspace.cell(id).filter(_.source != source).foreach { prev =>
      // an import edit changes name resolution for EVERY cell below — no DAG
      // edge can scope import-provided names (wildcards), so conservatively
      // drop their session state and let the next run sweep them
      if importsIn(prev.source) != importsIn(source) then
        importChangedRoots += id
        sessionOk --= cellsBelow(id)
      workspace = workspace.updateCell(id, source)
      sessionOk -= id
      sessionOk --= dag.transitiveDependents(id)
    }

  /** Cells strictly below `id` in notebook order. */
  private def cellsBelow(id: CellId): Vector[CellId] =
    val order = workspace.layouts.notebook
    order.indexOf(id) match
      case -1 => Vector.empty
      case i  => order.drop(i + 1)

  /** Cells strictly above `id` in notebook order — the binding-visibility
    * scope the kernel enforces (a cell only sees definitions from cells
    * above it). Cells absent from the layout count as below everything.
    */
  private def visibleAbove(id: CellId): Vector[CellId] =
    val order = workspace.layouts.notebook
    order.indexOf(id) match
      case -1 => order // not in layout: sees the whole notebook
      case i  => order.take(i)

  /** Managed cells are hard-attached to their owner: an insert "after" the
    * owner (or after one of its managed cells) lands below the whole run.
    */
  private def skipManagedRun(a: CellId): CellId =
    val order = workspace.layouts.notebook
    val owner = workspace.cell(a).flatMap(_.managedBy).getOrElse(a)
    order.indexOf(owner) match
      case -1 => a
      case start =>
        var i = start
        while i + 1 < order.length
          && workspace.cell(order(i + 1)).exists(_.managedBy.contains(owner))
        do i += 1
        order(i)

  def addCell(after: Option[CellId], kind: CellKind): WorkspaceView = synchronized {
    val id = workspace.freshId
    val source = kind match
      case CellKind.Code => ""
      case CellKind.Text => ""
    workspace = workspace.addCell(Cell(id, kind, source), after.map(skipManagedRun))
    refreshStates()
    view
  }

  def removeCell(id: CellId): WorkspaceView = synchronized {
    // a cell's managed widget cells share its lifecycle
    workspace.cells.filter(_.managedBy.contains(id)).map(_.id).foreach(dropCell)
    dropCell(id)
    syncDeps()
    refreshStates()
    view
  }

  private def dropCell(id: CellId): Unit =
    sessionOk -= id
    val dependents = dag.transitiveDependents(id)
    sessionOk --= dependents
    dependents.foreach(markStale)
    workspace = workspace.removeCell(id)
    dag = dag.without(id)
    states -= id
    kernel.request(KernelRequest.Invalidate(id))

  def moveNode(id: CellId, x: Double, y: Double): WorkspaceView = synchronized {
    val graph0 = workspace.layouts.graph.filterNot(_.id == id) :+ NodePos(id, x, y)
    workspace = workspace.copy(layouts = workspace.layouts.copy(graph = graph0))
    view
  }

  /** Evaluate `id` and cascade through the DAG: upstream cells missing from
    * the kernel session are evaluated first; transitive dependents are
    * re-evaluated after; dependents of a failed cell are marked stale.
    */
  def run(id: CellId, sources: Vector[CellSource] = Vector.empty): Either[String, RunResponse] = synchronized {
    runActive = true
    try runImpl(id, sources)
    finally
      runActive = false
      pendingCancels.clear() // cancels are scoped to the run they interrupt
  }

  private def runImpl(id: CellId, sources: Vector[CellSource]): Either[String, RunResponse] = {
    // apply the client's current editor contents first, atomically with the
    // evaluation — a run can never race ahead of the edits it includes
    sources.foreach(s => applySource(s.id, s.source))
    syncDeps()
    refreshStates()
    workspace.cell(id) match
      case None => Left(s"no such cell: $id")
      case Some(_) =>
        pendingVarRuns.clear()
        lastVarWriter.clear()
        val visiting = mutable.Set.empty[CellId]

        // cells that declared a reactive var (they own a ReactiveVar managed
        // cell). A writer references its var only by a name string, so before
        // evaluating a cell that looks like a writer, make sure every
        // declaration has run in this session — otherwise a fresh session can
        // reach the writer first and the store is empty. (The write also
        // records a real writer→declarer edge afterwards; this is the safety
        // net for a writer's very first run.)
        def varDeclarers: Vector[CellId] = workspace.cells
          .filter(_.widget.exists(_.spec.isInstanceOf[WidgetSpec.ReactiveVar]))
          .flatMap(_.managedBy)
          .distinct
        def looksLikeVarWriter(cid: CellId): Boolean =
          workspace.cell(cid).exists { c =>
            c.source.contains("Vars.set") || c.source.contains("Vars.update")
          }

        def ensureEvaluated(cid: CellId, force: Boolean): Boolean =
          if sessionOk.contains(cid) && !force then true
          else if !visiting.add(cid) then false // dependency cycle
          else
            try
              val depsOk = dag.dependenciesOf(cid).toVector.sorted
                .forall(dep => ensureEvaluated(dep, force = false))
              val declarersOk = !looksLikeVarWriter(cid)
                || varDeclarers.filterNot(_ == cid).forall(d => ensureEvaluated(d, force = false))
              depsOk && declarersOk && evalOne(cid)
            finally visiting -= cid

        // cascade: re-evaluate transitive dependents; the DAG can gain edges
        // as evaluations report their true dependencies, so recompute.
        def cascadeFrom(root: CellId): Unit =
          var done = Set(root)
          var failedOrSkipped = Set.empty[CellId]
          var continue = true
          while continue do
            dag.evaluationPlan(root) match
              case Left(_) => continue = false
              case Right(plan) =>
                plan.find(cid => !done(cid) && !failedOrSkipped(cid)) match
                  case None => continue = false
                  case Some(cid) =>
                    val blockedByFailure =
                      dag.dependenciesOf(cid).exists(failedOrSkipped)
                    if blockedByFailure then
                      markStale(cid)
                      failedOrSkipped += cid
                    else if ensureEvaluated(cid, force = true) then done += cid
                    else failedOrSkipped += cid

        val rootOk = ensureEvaluated(id, force = true)
        if rootOk then cascadeFrom(id)

        // import-change sweep: an edited import line above re-scopes every
        // cell below it; their session state was already dropped when the
        // edit applied, so re-run them in notebook order (dependencies are
        // ensured recursively; dependents always sit further down the order)
        if importChangedRoots.nonEmpty then
          val sweepFrom = importChangedRoots.toVector
          importChangedRoots.clear()
          for root <- sweepFrom do
            for cid <- cellsBelow(root) do
              val runnable = workspace.cell(cid).exists(_.kind == CellKind.Code)
              if runnable && !sessionOk.contains(cid) then ensureEvaluated(cid, force = false)

        // reactive-var writes are transactions: after the primary cascade,
        // re-run each written var's managed cell and its dependents (which
        // may write further vars — hence the loop). A var written again
        // while cascading its own dependents is a write cycle: fail it
        // instead of looping forever.
        var processedVars = Set.empty[CellId]
        while pendingVarRuns.nonEmpty do
          val w = pendingVarRuns.head
          pendingVarRuns.remove(w)
          if processedVars(w) then
            val hash = currentHashes.getOrElse(w, "")
            val writer = lastVarWriter.get(w).map(c => s"cell '$c'").getOrElse("a cell")
            setState(
              CellState(
                w, CellStatus.Error, hash, None, Vector.empty, "",
                Some(
                  s"reactive write did not converge: $writer keeps writing a NEW value to '$w' " +
                    "while reading it in the same cascade. Writes only propagate when the value " +
                    "changes, so read-and-write cells are fine when they settle (e.g. set(56)) — " +
                    "but an unconditional transformation like update(_ + 1) in a cell that also " +
                    "reads the var can never stabilize."
                ),
                0L
              )
            )
            sessionOk -= w
          else
            processedVars += w
            if ensureEvaluated(w, force = true) then cascadeFrom(w)

        refreshHashesAfterRun()
        Right(RunResponse(orderedStates, dag.edges))
  }

  /** Slice an evaluated binding's live value. Deliberately NOT synchronized on
    * this service — the kernel client has its own lock, and a slice must not
    * queue behind unrelated workspace mutations.
    */
  def slice(req: SliceRequest): Either[String, SliceResponse] =
    kernel.request(KernelRequest.FetchSlice(req.id, req.binding, req.offset, req.count)) match
      case KernelResponse.Sliced(rows, items, total) => Right(SliceResponse(rows, items, total))
      case KernelResponse.SliceError(message)        => Left(message)
      case KernelResponse.Crashed(message)           => Left(message)
      case other                                     => Left(s"unexpected kernel response: $other")

  /** Cancel the evaluation of `id`. NOT synchronized — the lock is held by
    * the very run being cancelled. Two cases: if the kernel is on `id` right
    * now, it gets an interrupt; if the run's cascade has not reached `id` yet
    * (an upstream is still evaluating), the cancel is recorded and honored
    * when `id`'s turn comes — without this, the kernel's interrupt would
    * target the wrong cell and be (correctly) ignored. Code that swallows
    * interrupts needs [[restartKernel]].
    */
  def cancel(id: CellId): Boolean =
    if !runActive then kernel.cancel(id) // outside a run only a direct interrupt can apply
    else
      pendingCancels.add(id)
      // and always forward the interrupt: if the kernel is on this very cell
      // it lands; a mismatched id is ignored kernel-side, so racing the
      // cascade is harmless
      kernel.cancel(id)
      true

  /** Kill and respawn the kernel — the escalation when an interrupt is
    * ignored. Works mid-run: destroying the process fails the in-flight
    * evaluation, which ends the run and frees this service's lock; only then
    * is the post-restart bookkeeping applied (all session bindings are gone,
    * so every evaluated cell drops to stale).
    */
  def restartKernel(): WorkspaceView =
    kernel.forceRestart() // deliberately before synchronized: see above
    synchronized {
      sessionOk = Set.empty
      workspace.cells.foreach(c => markStale(c.id))
      publish(WsEvent.KernelRestarted)
      view
    }

  /** Cells whose outputs depend on in-memory reactive-var state: their
    * results cannot be keyed by source hashes, so the output cache must skip
    * them (the managed var cells and everything downstream of them).
    */
  private def volatileCells: Set[CellId] =
    val roots = workspace.cells
      .filter(_.widget.exists(_.spec.isInstanceOf[WidgetSpec.ReactiveVar]))
      .map(_.id)
    roots.toSet ++ roots.flatMap(dag.transitiveDependents)

  def save(): SaveResponse = synchronized {
    workspace = workspace.withEdges(dag.edges)
    Files.writeString(filePath, WorkspaceFormat.render(workspace), StandardCharsets.UTF_8)
    Files.createDirectories(cacheDir)
    val hashes = currentHashes
    val volatile = volatileCells
    val cacheable = states.values.toVector.filter(s =>
      (s.status == CellStatus.Ok || s.status == CellStatus.Cached)
        && s.hash == hashes.getOrElse(s.id, "")
        && !volatile(s.id)
    )
    cacheable.foreach { s =>
      val path = cacheDir.resolve(s.hash + ".json")
      Files.writeString(path, writeToString(s.copy(status = CellStatus.Cached)), StandardCharsets.UTF_8)
    }
    SaveResponse(filePath.toString, cacheable.length)
  }

  // --- internals ---

  private def evalOne(cid: CellId): Boolean = workspace.cell(cid) match
    case None       => false
    case Some(cell) => evalCell(cell)

  private def setState(s: CellState): Unit =
    states = states.updated(s.id, s)
    publish(WsEvent.CellUpdated(s))

  private def evalCell(cell: Cell): Boolean =
    val cid = cell.id
    val hash = currentHashes.getOrElse(cid, "")
    cell.kind match
      case CellKind.Text =>
        setState(
          CellState(cid, CellStatus.Ok, hash, Some(DisplayValue.Markup(cell.source)), Vector.empty, "", None, 0L)
        )
        sessionOk += cid
        true
      case CellKind.Code =>
        // a cancel that arrived while an upstream was evaluating: fail this
        // cell without running it (the kernel never saw it, so no interrupt
        // could have applied)
        if pendingCancels.remove(cid) then
          setState(CellState(cid, CellStatus.Error, hash, None, Vector.empty, "", Some("cancelled"), 0L))
          sessionOk -= cid
          return false
        // flip to Running first so push clients (and late GET /workspace) see
        // the in-flight cell; previous output stays visible until the result
        val prev = states.getOrElse(cid, CellState.idle(cid, hash))
        setState(prev.copy(status = CellStatus.Running, hash = hash))
        publish(WsEvent.CellStarted(cid))
        currentEval = Some(cid)
        val response =
          try kernel.request(KernelRequest.Eval(cid, cell.source, visibleAbove(cid)))
          finally currentEval = None
        response match
          case ev: KernelResponse.Evaluated =>
            // a managed cell structurally depends on its owner (the kernel
            // only reports binding references, and a widget cell has none)
            // a writer references its reactive var only by name, invisible to
            // dependency scanning — record an edge onto the DECLARING cell so
            // a fresh session runs the declaration (which seeds the store)
            // before the writer. Persisted with the other edges, so cold
            // sessions order correctly from the start.
            val writtenVarCells = workspace.cells.filter(c =>
              c.widget.exists(w =>
                w.spec.isInstanceOf[WidgetSpec.ReactiveVar] && ev.varWrites.contains(w.name)
              )
            )
            val varDeclarers = writtenVarCells.flatMap(_.managedBy).filterNot(_ == cid)
            dag = dag.withDependencies(cid, ev.dependsOn.toSet ++ cell.managedBy ++ varDeclarers)
            reconcileWidgets(cell, ev.widgets)
            if ev.varWrites.nonEmpty then
              writtenVarCells.map(_.id).filterNot(_ == cid).foreach { w =>
                pendingVarRuns += w
                lastVarWriter(w) = cid
              }
            val valNames = ev.bindings.map(_.name).toSet
            setState(
              CellState(
                cid, CellStatus.Ok, hash, ev.display, ev.bindings, ev.stdout, None, ev.durationMs,
                defines = ev.exports.filterNot(valNames),
                resultType = ev.resultType,
                compileMs = ev.compileMs,
                execMs = ev.execMs,
                warnings = ev.warnings
              )
            )
            sessionOk += cid
            true
          case KernelResponse.EvalFailed(_, message, diagnostics, stdout) =>
            val detail = diagnostics
              .map(d => if d.line > 0 then s"line ${d.line}: ${d.message}" else d.message)
              .mkString("\n")
            val error = if detail.isEmpty then message else s"$message\n$detail"
            setState(
              CellState(cid, CellStatus.Error, hash, None, Vector.empty, stdout, Some(error), 0L)
            )
            sessionOk -= cid
            false
          case KernelResponse.Crashed(message) =>
            setState(
              CellState(cid, CellStatus.Error, hash, None, Vector.empty, "", Some(message), 0L)
            )
            sessionOk = Set.empty // kernel restarted; session bindings are gone
            false
          case _ => false

  /** Materialize the widgets a cell registered during evaluation as managed
    * cells: create missing ones (right below the owner, in declaration
    * order), refresh specs (a changed declaration resets the value to its
    * default), drop registrations that disappeared. Managed cells are
    * ordinary cells to the rest of the system — the value lives in their
    * one-line source, so hashing, staleness, caching, serialization, and the
    * inspector apply unchanged.
    */
  private def reconcileWidgets(owner: Cell, widgets: Vector[Widget]): Unit =
    val keep = widgets.map(w => managedId(owner.id, w.name)).toSet
    val orphaned = workspace.cells.filter(c => c.managedBy.contains(owner.id) && !keep(c.id))
    orphaned.map(_.id).foreach(dropCell)
    if widgets.isEmpty && orphaned.isEmpty then return
    val ownerHash = currentHashes.getOrElse(owner.id, "")
    var anchor = owner.id
    widgets.foreach { w =>
      val wid = managedId(owner.id, w.name)
      workspace.cell(wid) match
        case Some(c) =>
          val specChanged = !c.widget.map(_.spec).contains(w.spec)
          if specChanged then
            val reset = WidgetSpec.sourceFor(w.name, w.spec, WidgetSpec.defaultValue(w.spec))
            applySource(wid, reset)
            publish(WsEvent.CellSourceChanged(wid, reset))
          workspace = workspace.replaceCell(
            workspace.cell(wid).get.copy(widget = Some(w), registeredUnder = Some(ownerHash))
          )
        case None =>
          workspace = workspace.addCell(
            Cell(
              wid,
              CellKind.Code,
              WidgetSpec.sourceFor(w.name, w.spec, WidgetSpec.defaultValue(w.spec)),
              managedBy = Some(owner.id),
              widget = Some(w),
              registeredUnder = Some(ownerHash)
            ),
            after = Some(anchor)
          )
      dag = dag.withDependencies(wid, dag.dependenciesOf(wid) + owner.id)
      anchor = wid
    }
    refreshStates()
  end reconcileWidgets

  private def managedId(owner: CellId, name: String): CellId = s"$owner--$name"

  // --- widget coalescing (latest-wins) ---
  // newest pending value per widget cell; values arriving while a run is in
  // flight overwrite their slot, so a drag emits dozens of SetWidgets but
  // only the first and the newest actually run. Guarded by widgetLock, which
  // is never held across a run (lock order: widgetLock before the service
  // monitor, briefly, and never the other way).
  private val pendingWidgetValues = mutable.LinkedHashMap.empty[CellId, String]
  private var widgetDrainerActive = false
  private val widgetLock = new Object

  /** Fire-and-forget widget change from the WS command lane: record the
    * newest value and return immediately — the lane must stay free for the
    * cancels and further ticks a run would otherwise block. A single drainer
    * thread applies pending values one run at a time; result states stream
    * back as ordinary CellUpdated events.
    */
  def setWidgetAsync(id: CellId, value: String): Unit =
    val startDrainer = widgetLock.synchronized {
      pendingWidgetValues(id) = value
      !widgetDrainerActive && { widgetDrainerActive = true; true }
    }
    if startDrainer then
      val t = Thread(() => drainWidgetSets(), "widget-drainer")
      t.setDaemon(true)
      t.start()

  private def drainWidgetSets(): Unit =
    var next: Option[(CellId, String)] = Some(("", ""))
    while next.isDefined do
      next = widgetLock.synchronized {
        pendingWidgetValues.headOption match
          case some @ Some((id, _)) =>
            pendingWidgetValues -= id
            some
          case None =>
            widgetDrainerActive = false
            None
      }
      next.foreach { (id, value) =>
        // a release event re-sends the last streamed value; if that exact
        // source is already applied and evaluated, the run would be a no-op
        val alreadyApplied = synchronized {
          workspace.cell(id).exists(c =>
            sessionOk.contains(id)
              && c.widget.exists(w => WidgetSpec.sourceFor(w.name, w.spec, value) == c.source)
          )
        }
        if !alreadyApplied then
          try setWidget(id, value)
          catch case NonFatal(_) => ()
      }

  /** Set a widget's value: rewrite the managed cell's one-line source and run
    * it — a widget change IS an ordinary edit + run, cascading dependents.
    */
  def setWidget(id: CellId, value: String): Either[String, RunResponse] =
    val prepared = synchronized {
      workspace.cell(id) match
        case None => Left(s"no such cell: $id")
        case Some(c) =>
          c.widget match
            case None => Left(s"$id is not a widget cell")
            case Some(w) =>
              if !WidgetSpec.validate(w.spec, value) then
                Left(s"invalid value for widget '${w.name}': $value")
              else Right(WidgetSpec.sourceFor(w.name, w.spec, value))
    }
    prepared.flatMap { source =>
      // push the rewrite so every client's workspace copy (and any control
      // rendering the parsed value) tracks the new source
      publish(WsEvent.CellSourceChanged(id, source))
      run(id, Vector(CellSource(id, source)))
    }

  private def markStale(cid: CellId): Unit =
    states.get(cid).foreach { s =>
      val status = s.status match
        case CellStatus.Ok | CellStatus.Cached => CellStatus.Stale
        case other                             => other
      if status != s.status then setState(s.copy(status = status))
    }

  /** If the workspace's `//> using` toolchain (deps, scala version, options)
    * changed, re-resolve and restart the kernel + presentation compiler. The
    * kernel session is lost, so every evaluated cell becomes stale.
    */
  private def syncDeps(): Unit =
    val current = toolchainOf(workspace.cells)
    if current != toolchain then
      toolchain = current
      onToolchainChanged(current._1, current._2, current._3)
      sessionOk = Set.empty
      workspace.cells.foreach(c => markStale(c.id))

  private def orderedStates: Vector[CellState] =
    workspace.cells.map(c => states.getOrElse(c.id, CellState.idle(c.id, "")))

  /** Reconcile states with current sources: sync hashes, downgrade stale results. */
  private def refreshStates(): Unit =
    val hashes = currentHashes
    workspace.cells.foreach { c =>
      val hash = hashes.getOrElse(c.id, "")
      states.get(c.id) match
        case None => states = states.updated(c.id, CellState.idle(c.id, hash))
        case Some(s) if s.hash != hash =>
          val status = s.status match
            case CellStatus.Ok | CellStatus.Cached => CellStatus.Stale
            case other                             => other
          states = states.updated(c.id, s.copy(status = status))
        case Some(_) => ()
    }

  private def refreshHashesAfterRun(): Unit =
    // hashes may shift when the DAG gains edges; keep freshly-Ok cells current
    val hashes = currentHashes
    states = states.map { (id, s) =>
      val hash = hashes.getOrElse(id, s.hash)
      if s.status == CellStatus.Ok && sessionOk.contains(id) then id -> s.copy(hash = hash)
      else id -> s
    }

  private def loadCache(): Unit =
    if Files.isDirectory(cacheDir) then
      val hashes = currentHashes
      val volatile = volatileCells
      workspace.cells.filterNot(c => volatile(c.id)).foreach { c =>
        val hash = hashes.getOrElse(c.id, "")
        val path = cacheDir.resolve(hash + ".json")
        if hash.nonEmpty && Files.isRegularFile(path) then
          try
            val cached = readFromString[CellState](Files.readString(path, StandardCharsets.UTF_8))
            states = states.updated(c.id, cached.copy(id = c.id, hash = hash, status = CellStatus.Cached))
          catch case NonFatal(_) => ()
      }
