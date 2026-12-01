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
    publish: WsEvent => Unit = _ => (),
    /** for a `.worksheet.sc`: the exact text `initial` was loaded from */
    worksheetText: Option[String] = None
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
  // top-level definitions per source, memoized like the import scan: the
  // duplicate-name check consults every cell above on EVERY evaluation, and
  // a widget tick must not pay a parse per cell
  private val definitionScanMemo = mutable.Map.empty[String, Vector[CellScan.Definition]]
  private def definitionsIn(source: String): Vector[CellScan.Definition] =
    if definitionScanMemo.size > 512 then definitionScanMemo.clear()
    definitionScanMemo.getOrElseUpdate(source, CellScan.definitions(source))
  private val refScanMemo = mutable.Map.empty[String, Set[String]]
  private def refsIn(source: String): Set[String] =
    if refScanMemo.size > 512 then refScanMemo.clear()
    refScanMemo.getOrElseUpdate(source, CellScan.refs(source))

  /** Before a cell that is not current in this session evaluates, make sure
    * the DAG knows what its SOURCE reads: the nearest cell above defining
    * each name it mentions. Recorded edges only describe the last
    * evaluation — a cell never run (typed into a new notebook, added by an
    * outside edit) has none, and one edited since may read new names; either
    * way running it must first run what it reads from. Over-approximate
    * (mentions are parse-level); evaluation replaces these with the real
    * dependencies. Memoized scans keep this off the widget-tick budget.
    */
  private def seedDependencies(cid: CellId): Unit =
    workspace.cell(cid).filter(_.kind == CellKind.Code).foreach { c =>
      val above = visibleAbove(cid).flatMap(workspace.cell).filter(a => a.kind == CellKind.Code && a.id != cid)
      val deps = refsIn(c.source).flatMap { name =>
        above.reverseIterator.find(a => definitionsIn(a.source).exists(_.name == name)).map(_.id)
      }
      val known = dag.dependenciesOf(cid)
      if !deps.subsetOf(known) then dag = dag.withDependencies(cid, known ++ deps)
    }

  private def cellsInNotebookOrder: Vector[Cell] =
    val byId = workspace.cells.iterator.map(c => c.id -> c).toMap
    val laidOut = workspace.layouts.notebook.flatMap(byId.get)
    laidOut ++ workspace.cells.filterNot(c => workspace.layouts.notebook.contains(c.id))

  /** Names `source` (the possibly unsaved contents of cell `id`) defines
    * that another cell also defines — see [[DuplicateNames]].
    */
  def duplicateNames(id: CellId, source: String): Vector[DuplicateNames.Clash] = synchronized {
    DuplicateNames.clashes(id, source, cellsInNotebookOrder, definitionsIn)
  }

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
  // imports seeded into the kernel for not-yet-evaluated cells this session
  // (the compile-scope dependency, satisfied without evaluation)
  private val sessionSeeded = mutable.Map.empty[CellId, Vector[String]]
  // programmatic widget writes (handle.set/press) recorded during the current
  // run; applied after the primary cascade like var writes. Guarded by the
  // run lock.
  private val pendingWidgetWrites = mutable.LinkedHashMap.empty[CellId, String]
  // last cell that wrote each pending var cell — names the culprit when a
  // write fails to converge
  private val lastVarWriter = mutable.Map.empty[CellId, CellId]
  // was the pending write to a var cell a CHANGE of value (else only
  // observers re-run)? Guarded by the run lock, like pendingVarRuns.
  private val pendingVarChanged = mutable.Map.empty[CellId, Boolean]
  // the var transaction being propagated: (var cell, the cell whose write
  // caused it). A cell that writes the same var again while its own write
  // is being propagated is a write cycle.
  private var currentVarTx: Option[(CellId, CellId)] = None
  private val divergedVars = mutable.Map.empty[CellId, CellId]
  // what each cell read through var handles the last time it ran — the
  // re-run rule for vars is dynamic: `get` subscribes to the value,
  // `updated` to every write (TODO.md, "Everything is a reactive var")
  private val varReadsBy = mutable.Map.empty[CellId, Set[String]]
  private val varObservesBy = mutable.Map.empty[CellId, Set[String]]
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

  /** Sources to inline above a probe of `id` — see [[ProbeContext.assemble]]. */
  def probeContext(id: CellId, source: String): Vector[String] = synchronized {
    ProbeContext.assemble(
      workspace.cells,
      workspace.layouts.notebook,
      dag.dependenciesOf,
      id,
      source
    )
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
      if prev.kind == CellKind.Code && importsIn(prev.source) != importsIn(source) then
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
    // other clients (a second tab, an API script) only learn of a cell
    // through events — without this they keep showing the old set of cells
    publish(WsEvent.WorkspaceChanged(""))
    view
  }

  def removeCell(id: CellId): WorkspaceView = synchronized {
    // a cell's managed widget cells share its lifecycle
    workspace.cells.filter(_.managedBy.contains(id)).map(_.id).foreach(dropCell)
    dropCell(id)
    syncDeps()
    refreshStates()
    publish(WsEvent.WorkspaceChanged(""))
    view
  }

  private def dropCell(id: CellId): Unit =
    varReadsBy -= id
    varObservesBy -= id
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
  def run(
      id: CellId,
      sources: Vector[CellSource] = Vector.empty,
      trigger: Option[CellId] = None,
      /** an extra cascade root whose DEPENDENTS re-run (the root itself is
        * not re-evaluated): on a button press / form submit this is the
        * declaring cell, so cells that observe only the HANDLE
        * (`if btnH.pressed then ...`) re-run without referencing the count
        */
      alsoDependentsOf: Option[CellId] = None
  ): Either[String, RunResponse] = synchronized {
    runActive = true
    currentTrigger = trigger
    currentExtraCascade = alsoDependentsOf
    try runImpl(id, sources)
    finally
      runActive = false
      currentTrigger = None
      currentExtraCascade = None
      pendingCancels.clear() // cancels are scoped to the run they interrupt
  }

  private var currentExtraCascade: Option[CellId] = None

  /** The managed cell whose SetWidget initiated the current run — threaded
    * into every Eval of the cascade so `Press.pressed`/`submitted` can see
    * their own press (cascade provenance).
    */
  private var currentTrigger: Option[CellId] = None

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
        pendingVarChanged.clear()
        pendingWidgetWrites.clear()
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

        // cells whose top-level imports scope every cell below them
        // (notebook-order, REPL-style). The kernel folds an import layer only
        // for cells EVALUATED this session, and import-provided names never
        // create DAG edges (dependsOn reports resolved cell-object members
        // only) — so on a cold session a dependent could compile before its
        // import provider ever ran ("Not found: Widgets" from a button
        // press). Same safety-net shape as varDeclarers above.
        def importProviders(cid: CellId): Vector[CellId] =
          val cellsNow = workspace.cells
          val idx = cellsNow.indexWhere(_.id == cid)
          if idx <= 0 then Vector.empty
          else
            cellsNow
              .take(idx)
              .filter(c => CellScan.imports(c.source).nonEmpty)
              .map(_.id)

        // satisfy a compile-scope dependency WITHOUT evaluating the provider:
        // seed its parse-level imports into the kernel as an imports-only
        // context layer (re-typed at injection; a real evaluation supersedes
        // the seed). This is what lets a cold-start button press compile its
        // dependents while heavy import-bearing cells above stay un-run.
        def seedImportsFor(pid: CellId): Unit =
          if !sessionOk.contains(pid) then
            workspace.cell(pid).foreach { c =>
              val imports = importsIn(c.source)
              if !sessionSeeded.get(pid).contains(imports) then
                try
                  kernel.request(KernelRequest.SeedImports(pid, imports))
                  sessionSeeded(pid) = imports
                catch case NonFatal(_) => ()
            }

        def ensureEvaluated(cid: CellId, force: Boolean): Boolean =
          if sessionOk.contains(cid) && !force then true
          else if !visiting.add(cid) then false // dependency cycle
          else
            try
              if !sessionOk.contains(cid) then seedDependencies(cid)
              val depsOk = dag.dependenciesOf(cid).toVector.sorted
                .forall(dep => ensureEvaluated(dep, force = false))
              importProviders(cid).filterNot(_ == cid).foreach(seedImportsFor)
              val declarersOk = !looksLikeVarWriter(cid)
                || varDeclarers.filterNot(_ == cid).forall(d => ensureEvaluated(d, force = false))
              val ok = depsOk && declarersOk && evalOne(cid)
              // a cell's managed cells are part of what it provides: bring
              // them up with it. A `notebook.api` widget declaration and its
              // managed cell export the SAME name, and a reader reached
              // before the managed cell ever ran would bind the
              // declaration's default — and then never hear a widget change.
              if ok then
                workspace.cells
                  .filter(m => m.managedBy.contains(cid) && !sessionOk.contains(m.id))
                  .foreach(m => ensureEvaluated(m.id, force = false))
              ok
            finally visiting -= cid

        // cascade: re-evaluate transitive dependents; the DAG can gain edges
        // as evaluations report their true dependencies, so recompute.
        // one cascade = one TRANSACTION over a root set (Jamie's framing):
        // a press/submit touches the managed value cell AND the declaring
        // cell (whose dependents observe the handle) — one merged plan,
        // every affected cell evaluated at most once, topologically ordered
        // ACROSS both subtrees. Roots are pre-marked done: the managed cell
        // was force-evaluated by the caller; the declaring cell must not
        // re-run at all.
        // `alsoRun`: further cells that must themselves re-evaluate (and
        // cascade) in the same plan — the cells that read a var through its
        // handle, which are not DAG dependents of the var's managed cell.
        def cascadeFrom(roots: Set[CellId], alsoRun: Set[CellId] = Set.empty): Unit =
          var done = roots
          var failedOrSkipped = Set.empty[CellId]
          var continue = true
          while continue do
            dag.evaluationPlan(roots ++ alsoRun) match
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
        if rootOk then cascadeFrom(Set(id) ++ currentExtraCascade.filterNot(_ == id))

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
        // each written var is propagated in turn (which may write further
        // vars — hence the loop). Propagating a write re-runs
        //  - when the value changed: the var's managed cell and its
        //    dependents (readers of the exported binding), plus every cell
        //    that read the var through its handle (`get`);
        //  - always: every cell that asked `updated` of it — a write is an
        //    event for them whether or not the value moved.
        // The var is the cascade's trigger, which is what `updated` sees.
        // A cell writing the var again while its OWN write is being
        // propagated is a write cycle: fail it instead of looping forever
        // (a different cell writing in response is a new transaction — a
        // cell that observes and then writes must settle on its next run;
        // the transaction count bounds anything that never does).
        def varWriteDidNotConverge(w: CellId, writer: CellId, why: String): Unit =
          val hash = currentHashes.getOrElse(w, "")
          setState(
            CellState(
              w, CellStatus.Error, hash, None, Vector.empty, "",
              Some(
                s"reactive write did not converge: cell '$writer' $why '$w'. " +
                  "Writes of an unchanged value do not re-run value readers, so read-and-write " +
                  "cells are fine when they settle (e.g. set(56)) — but an unconditional " +
                  "transformation like update(_ + 1) in a cell that also reads the var, or an " +
                  "unconditional write in a cell that asks `updated` of it, can never stabilize."
              ),
              0L
            )
          )
          sessionOk -= w
        divergedVars.clear()
        var varTransactions = 0
        while pendingVarRuns.nonEmpty do
          val w = pendingVarRuns.head
          pendingVarRuns.remove(w)
          val changed = pendingVarChanged.remove(w).getOrElse(true)
          val writer = lastVarWriter.getOrElse(w, "")
          varTransactions += 1
          if varTransactions > 64 then
            varWriteDidNotConverge(w, writer, "is part of a chain of writes that never settles, last to")
            pendingVarRuns.clear()
            pendingVarChanged.clear()
          else
            val name = workspace.cell(w).flatMap(_.widget).map(_.name).getOrElse("")
            def cellsWith(index: mutable.Map[CellId, Set[String]]): Set[CellId] =
              index.iterator.collect { case (c, names) if names(name) && workspace.cell(c).isDefined => c }.toSet
            val observers = cellsWith(varObservesBy)
            val readers = if changed then cellsWith(varReadsBy) else Set.empty[CellId]
            val savedTrigger = currentTrigger
            currentTrigger = Some(w)
            currentVarTx = Some((w, writer))
            try
              if changed then
                if ensureEvaluated(w, force = true) then cascadeFrom(Set(w), alsoRun = readers ++ observers)
              else if observers.nonEmpty then cascadeFrom(Set.empty, alsoRun = observers)
            finally
              currentTrigger = savedTrigger
              currentVarTx = None
            divergedVars.remove(w).foreach { again =>
              varWriteDidNotConverge(w, again, "keeps writing, while its own write is being propagated, to")
              pendingVarRuns -= w
              pendingVarChanged -= w
            }

        // programmatic widget writes (handle.set / handle.press) are the
        // durable twin of var writes: rewrite the managed source and cascade,
        // AFTER the writer's own cascade. Convergence rule: a write whose
        // rendered source equals the current source is a no-op (a button
        // press always bumps the count, so presses always cascade). The
        // written widget becomes the trigger for its own cascade.
        var processedWidgets = Set.empty[CellId]
        while pendingWidgetWrites.nonEmpty do
          val (wid, value) = pendingWidgetWrites.head
          pendingWidgetWrites.remove(wid)
          if !processedWidgets(wid) then
            processedWidgets += wid
            workspace.cell(wid).foreach { c =>
              c.widget.foreach { w =>
                val resolved =
                  if value == "+1" && w.spec.isInstanceOf[WidgetSpec.Button] then
                    val cur =
                      WidgetSpec.parseValue(w.name, w.spec, c.source).flatMap(_.toIntOption)
                    (cur.getOrElse(0) + 1).toString
                  else value
                if WidgetSpec.validate(w.spec, resolved) then
                  val source = WidgetSpec.sourceFor(w.name, w.spec, resolved, wid)
                  if source != c.source then
                    publish(WsEvent.CellSourceChanged(wid, source))
                    applySource(wid, source)
                    refreshStates()
                    val saved = currentTrigger
                    currentTrigger = Some(wid)
                    try
                      if ensureEvaluated(wid, force = true) then
                        val intent = w.spec.isInstanceOf[WidgetSpec.Button]
                          || w.spec.isInstanceOf[WidgetSpec.Form]
                        val owners =
                          if intent then c.managedBy.filterNot(_ == wid).toSet else Set.empty
                        cascadeFrom(Set(wid) ++ owners)
                    finally currentTrigger = saved
              }
            }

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
      sessionSeeded.clear()
      workspace.cells.foreach(c => markStale(c.id))
      publish(WsEvent.KernelRestarted)
      view
    }

  /** Cells whose outputs depend on in-memory reactive-var state: their
    * results cannot be keyed by source hashes, so the output cache must skip
    * them (the managed var cells and everything downstream of them).
    */
  private def volatileCells: Set[CellId] =
    val varRoots = workspace.cells
      .filter(_.widget.exists(_.spec.isInstanceOf[WidgetSpec.ReactiveVar]))
      .map(_.id)
    // provenance-consulting cells (`.pressed`/`.submitted`) are impure
    // w.r.t. their source hash: the same source computes differently
    // depending on what triggered the cascade
    val provenance = workspace.cells
      .filter(c => c.source.contains(".pressed") || c.source.contains(".submitted"))
      .map(_.id)
    // cells that read a var through its handle: their result depends on
    // a value their source hash knows nothing about (until var values are
    // serialized and folded into the hashes — stage two)
    val handleReaders = (varReadsBy.keysIterator ++ varObservesBy.iterator.collect {
      case (c, names) if names.nonEmpty => c
    }).filter(c => varReadsBy.get(c).exists(_.nonEmpty) || varObservesBy.get(c).exists(_.nonEmpty))
    val roots = varRoots ++ provenance ++ handleReaders
    roots.toSet ++ roots.flatMap(dag.transitiveDependents)

  // --- worksheet-script notebooks: the file is the user's script ---

  /** A `.worksheet.sc` is never rendered as SON: saving writes each cell
    * back into the script's own text ([[WorksheetScript.render]]), and the
    * file may also change under us (an editor) — see [[reloadFromDisk]].
    */
  private val isWorksheet: Boolean =
    WorksheetScript.isWorksheet(filePath.getFileName.toString)

  // the last text notebook and file AGREED on (load, reload or save) …
  private var diskLayout: WorksheetScript.Layout =
    WorksheetScript.layout(worksheetText.getOrElse(""))
  // … and its cells, position by position with diskLayout's spans. Comparing
  // the workspace against these is what "unsaved notebook edit" means.
  private var baseCells: Vector[(CellId, String)] =
    if isWorksheet then initial.cells.filter(_.managedBy.isEmpty).map(c => c.id -> c.source)
    else Vector.empty

  /** The file text the notebook last agreed with — a watcher compares the
    * file against this to tell an outside edit from our own save.
    */
  def knownDiskText: Option[String] = synchronized {
    if isWorksheet then Some(diskLayout.text) else None
  }

  /** The user's own cells (no managed widget cells), in notebook order. */
  private def userCells: Vector[Cell] = cellsInNotebookOrder.filter(_.managedBy.isEmpty)

  /** Widget values from a worksheet's companion state file, by widget name —
    * the starting value of each managed cell as it materializes (managed
    * cells are not in a worksheet's text, so they do not exist until their
    * declaration first evaluates).
    */
  private lazy val companionValues: Map[String, String] =
    if isWorksheet then WorksheetState.read(filePath) else Map.empty

  /** Current value of every value-holding widget, by widget name. */
  private def widgetValues: Vector[(String, String)] =
    cellsInNotebookOrder.flatMap { c =>
      for
        w <- c.widget
        if c.managedBy.isDefined
        value <- WidgetSpec.parseValue(w.name, w.spec, c.source)
      yield w.name -> value
    }

  /** Make the workspace's user cells exactly `target` (ids, sources, order),
    * keeping the identity — outputs, session state, managed widget cells —
    * of every cell that is still there. Returns the cells that are new or
    * whose source changed.
    */
  private def applyCells(target: Vector[(CellId, String)]): Vector[CellId] =
    val targetIds = target.map(_._1).toSet
    val touched = Vector.newBuilder[CellId]
    userCells.filterNot(c => targetIds(c.id)).foreach { c =>
      val managed = workspace.cells.filter(_.managedBy.contains(c.id)).map(_.id)
      // whatever read from a vanished cell lost its dependency edge with
      // it: those cells need their edges re-seeded and a re-run (the name
      // may now come from elsewhere — or from nowhere, which is an error
      // worth showing)
      touched ++= (c.id +: managed).flatMap(dag.dependentsOf).filter(d => targetIds(d))
      managed.foreach(dropCell)
      dropCell(c.id)
    }
    var prev: Option[CellId] = None
    for (id, source) <- target do
      workspace.cell(id) match
        case Some(c) =>
          if c.source != source then
            applySource(id, source)
            publish(WsEvent.CellSourceChanged(id, source))
            touched += id
        case None =>
          workspace = workspace.addCell(Cell(id, CellKind.Code, source), prev.map(skipManagedRun))
          touched += id
      prev = Some(id)
    // order: the target's, each cell followed by its managed cells
    val byId = workspace.cells.iterator.map(c => c.id -> c).toMap
    val managedOf = cellsInNotebookOrder.filter(_.managedBy.isDefined).groupBy(_.managedBy.get)
    val ordered = target.flatMap((id, _) => byId.get(id).toVector ++ managedOf.getOrElse(id, Vector.empty))
    val rest = workspace.cells.filterNot(c => ordered.exists(_.id == c.id))
    workspace = workspace.copy(
      cells = ordered ++ rest,
      layouts = workspace.layouts.copy(notebook = (ordered ++ rest).map(_.id))
    )
    // a new or rewritten cell has no (or outdated) recorded dependencies:
    // seed them from the sources, as at load, so running it first runs what
    // it reads from. Evaluation replaces them with the real ones.
    val touchedIds = touched.result().distinct
    if touchedIds.nonEmpty then
      val seeded = WorksheetScript.seedEdges(userCells).groupBy(_.from)
      touchedIds.foreach { id =>
        val deps = seeded.getOrElse(id, Vector.empty).map(_.to).toSet
        dag = dag.withDependencies(id, dag.dependenciesOf(id) ++ deps)
      }
    syncDeps()
    refreshStates()
    touchedIds

  /** Bring the notebook in line with `text`, the worksheet as it now is on
    * disk, without losing unsaved notebook edits ([[WorksheetSync]]).
    */
  private def syncWith(text: String): (Vector[CellId], Vector[CellId]) =
    val layout = WorksheetScript.layout(text)
    val mine = userCells.map(c => c.id -> c.source)
    val notebookOnly = mine.map(_._1).toSet -- baseCells.map(_._1)
    val theirs = WorksheetScript.assignIds(layout.sources, baseCells, reserved = notebookOnly)
    val merged = WorksheetSync.merge(baseCells, mine, theirs)
    diskLayout = layout
    baseCells = theirs
    (applyCells(merged.cells), merged.conflicts)

  final case class Reloaded(touched: Vector[CellId], conflicts: Vector[CellId])

  /** The worksheet file was edited outside the notebook: follow it. Cells
    * the notebook has unsaved edits to are kept (and listed as conflicts
    * when the disk changed them too). None when `text` is what we already
    * have.
    */
  def reloadFromDisk(text: String): Option[Reloaded] = synchronized {
    if !isWorksheet || text == diskLayout.text then None
    else
      val (touched, conflicts) = syncWith(text)
      val changed =
        if touched.isEmpty then "file changed on disk"
        else s"file changed on disk — ${touched.length} cell(s) updated"
      val kept =
        if conflicts.isEmpty then ""
        else
          s"; kept the notebook's unsaved version of ${conflicts.mkString(", ")} " +
            "(saving will overwrite the file's)"
      publish(WsEvent.WorkspaceChanged(changed + kept))
      Some(Reloaded(touched, conflicts))
  }

  /** Re-run cells an outside edit touched, in notebook order; each run
    * cascades, so a cell an earlier run already re-evaluated is skipped.
    */
  def runTouched(ids: Vector[CellId]): Unit =
    val order = synchronized(cellsInNotebookOrder.map(_.id))
    order.filter(ids.contains).foreach { id =>
      val pending = synchronized {
        workspace.cell(id).exists(_.kind == CellKind.Code)
          && !(sessionOk.contains(id) && states.get(id).exists(_.status == CellStatus.Ok))
      }
      if pending then run(id)
    }

  def save(): SaveResponse = synchronized {
    workspace = workspace.withEdges(dag.edges)
    if isWorksheet then saveWorksheet()
    else Files.writeString(filePath, WorkspaceFormat.render(workspace), StandardCharsets.UTF_8)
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

  /** Write the user's cells back into the worksheet's text, and the widget
    * values to its companion file. Throws (→ "save failed: …") rather than
    * silently overwrite an outside edit the notebook kept its own version
    * over.
    */
  private def saveWorksheet(): Unit =
    // 1. never clobber what we have not seen: merge in the file as it is now
    val onDisk =
      try Files.readString(filePath, StandardCharsets.UTF_8)
      catch case NonFatal(_) => diskLayout.text
    if onDisk != diskLayout.text then
      val (_, conflicts) = syncWith(onDisk)
      publish(WsEvent.WorkspaceChanged(""))
      if conflicts.nonEmpty then
        throw IllegalStateException(
          s"the file changed on disk in cells the notebook also edited (${conflicts.mkString(", ")}). " +
            "Nothing was written; the notebook kept its versions — save again to overwrite the file's."
        )
    // 2. a worksheet has no text cells: prose becomes a comment (which, on
    //    re-reading, belongs to the cell below it)
    workspace.cells.filter(c => c.kind == CellKind.Text && c.managedBy.isEmpty).foreach { c =>
      val commented = c.source.linesIterator.map(l => if l.isBlank then "//" else s"// $l").mkString("\n")
      workspace = workspace.replaceCell(c.copy(kind = CellKind.Code, source = commented))
    }
    // 3. write, reusing the file's own text wherever a cell is untouched
    val cells = userCells.map(c => c.id -> c.source)
    val text = WorksheetScript.render(diskLayout, baseCells.map(_._1), cells)
    Files.writeString(filePath, text, StandardCharsets.UTF_8)
    // 4. agree with what the format makes of that text: an edited cell may
    //    now be two (a blank line), a widget gets a cell of its own, a
    //    comment-only cell joins its neighbour. Empty cells were not written
    //    and stay as the notebook's own.
    baseCells = cells.filterNot(_._2.isBlank)
    val before = userCells.map(c => c.id -> c.source)
    syncWith(text)
    if userCells.map(c => c.id -> c.source) != before then publish(WsEvent.WorkspaceChanged(""))
    // 5. volatile state: what the widgets hold (kept once it exists, so
    //    clearing the last widget also clears its remembered value)
    val values = widgetValues
    if values.nonEmpty || Files.exists(WorksheetState.pathFor(filePath)) then
      WorksheetState.write(filePath, values)

  // --- internals ---

  private def evalOne(cid: CellId): Boolean = workspace.cell(cid) match
    case None       => false
    case Some(cell) => evalCell(cell)

  private def setState(s: CellState): Unit =
    states = states.updated(s.id, s)
    publish(WsEvent.CellUpdated(s))

  private def evalCell(cell: Cell): Boolean =
    val cid = cell.id
    val hashBeforeEval = currentHashes.getOrElse(cid, "")
    val hash = hashBeforeEval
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
        // a name may be defined by only one cell: the LOWER definer fails,
        // without reaching the kernel (which would let it shadow)
        DuplicateNames.runError(
          DuplicateNames.clashes(cid, cell.source, cellsInNotebookOrder, definitionsIn)
        ) match
          case Some(error) =>
            setState(CellState(cid, CellStatus.Error, hash, None, Vector.empty, "", Some(error), 0L))
            sessionOk -= cid
            return false
          case None => ()
        // flip to Running first so push clients (and late GET /workspace) see
        // the in-flight cell; previous output stays visible until the result
        val prev = states.getOrElse(cid, CellState.idle(cid, hash))
        setState(prev.copy(status = CellStatus.Running, hash = hash))
        publish(WsEvent.CellStarted(cid))
        currentEval = Some(cid)
        val response =
          try kernel.request(KernelRequest.Eval(cid, cell.source, visibleAbove(cid), currentTrigger))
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
            // every var the cell wrote — `varTouches` includes writes of
            // an unchanged value (older kernels report only `varWrites`)
            val touchedVars = (ev.varTouches ++ ev.varWrites).toSet
            val writtenVarCells = workspace.cells.filter(c =>
              c.widget.exists(w =>
                w.spec.isInstanceOf[WidgetSpec.ReactiveVar] && touchedVars(w.name)
              )
            )
            varReadsBy(cid) = ev.varReads.toSet
            varObservesBy(cid) = ev.varObserves.toSet
            val varDeclarers = writtenVarCells.flatMap(_.managedBy).filterNot(_ == cid)
            val depsBefore = dag.dependenciesOf(cid)
            dag = dag.withDependencies(cid, ev.dependsOn.toSet ++ cell.managedBy ++ varDeclarers)
            // the hash chains dependency hashes, so when evaluation corrects
            // this cell's edges (a worksheet's seeded edges; a reader moving
            // from a widget's declaration to its managed cell) the result
            // belongs under the NEW hash. Left under the old one, the next
            // mid-run refreshStates (widget reconciliation) would mark this
            // just-evaluated cell Stale.
            val hash =
              if dag.dependenciesOf(cid) == depsBefore then hashBeforeEval
              else currentHashes.getOrElse(cid, hashBeforeEval)
            reconcileWidgets(cell, ev.widgets)
            writtenVarCells.filterNot(_.id == cid).foreach { varCell =>
              val w = varCell.id
              val name = varCell.widget.map(_.name).getOrElse("")
              val changed = ev.varWrites.contains(name)
              // an unchanged write matters only to cells that asked `updated`
              val observed = varObservesBy.exists((c, names) => names(name) && workspace.cell(c).isDefined)
              if changed || observed then
                // writing again while one's own write to the same var is
                // being propagated: a cycle, unless this write is an
                // unchanged value that this cell does not itself observe
                // (the settling re-run of a read-and-write cell)
                val ownTransaction = currentVarTx.contains((w, cid))
                val retriggersSelf = changed || varObservesBy.get(cid).exists(_(name))
                if ownTransaction && retriggersSelf then divergedVars(w) = cid
                else if !(ownTransaction && !retriggersSelf) then
                  pendingVarRuns += w
                  pendingVarChanged(w) = changed || pendingVarChanged.getOrElse(w, false)
                  lastVarWriter(w) = cid
            }
            ev.widgetWrites.foreach { ww =>
              workspace.cells
                .filter(c =>
                  c.widget.exists(w =>
                    w.name == ww.name && !w.spec.isInstanceOf[WidgetSpec.ReactiveVar]
                  )
                )
                .foreach(c => pendingWidgetWrites(c.id) = ww.value)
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
            sessionSeeded.clear()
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
    // clients render a control from the cell's widget spec (a select's
    // options, a slider's bounds); nothing else tells them when a
    // re-evaluated declaration changed it, or dropped a widget
    var controlsChanged = orphaned.nonEmpty
    widgets.foreach { w =>
      val wid = managedId(owner.id, w.name)
      workspace.cell(wid) match
        case Some(c) =>
          val specChanged = !c.widget.map(_.spec).contains(w.spec)
          if specChanged then controlsChanged = true
          // a changed declaration resets the value to its default — except
          // when only the CHOICES moved under a value that is still valid
          // and the default itself is unchanged (a select over a directory
          // listing gains a file: the current pick must survive)
          val keepsValue = c.widget.exists { old =>
            WidgetSpec.defaultValue(old.spec) == WidgetSpec.defaultValue(w.spec)
              && WidgetSpec.parseValue(old.name, old.spec, c.source).exists(WidgetSpec.validate(w.spec, _))
              && old.spec.ordinal == w.spec.ordinal
          }
          if specChanged && !keepsValue then
            val reset = WidgetSpec.sourceFor(w.name, w.spec, WidgetSpec.defaultValue(w.spec))
            applySource(wid, reset)
            publish(WsEvent.CellSourceChanged(wid, reset))
          workspace = workspace.replaceCell(
            workspace.cell(wid).get.copy(widget = Some(w), registeredUnder = Some(ownerHash))
          )
        case None =>
          // a worksheet's companion file remembers what was last chosen
          val initial = companionValues
            .get(w.name)
            .filter(WidgetSpec.validate(w.spec, _))
            .getOrElse(WidgetSpec.defaultValue(w.spec))
          workspace = workspace.addCell(
            Cell(
              wid,
              CellKind.Code,
              WidgetSpec.sourceFor(w.name, w.spec, initial),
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
    if controlsChanged then publish(WsEvent.WorkspaceChanged(""))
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
        // buttons and forms are INTENT updates: a press/resubmit must start
        // a cascade (with provenance) even when the value — and therefore
        // the source — is unchanged. The echo-skip stays for streaming
        // widgets (slider drags re-send the last value on release).
        val alreadyApplied = synchronized {
          workspace.cell(id).exists(c =>
            sessionOk.contains(id)
              && c.widget.exists(w =>
                !w.spec.isInstanceOf[WidgetSpec.Button]
                  && !w.spec.isInstanceOf[WidgetSpec.Form]
                  && WidgetSpec.sourceFor(w.name, w.spec, value, id) == c.source
              )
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
              // "+1" is the wire form of a programmatic button press
              // (ButtonHandle.press): resolve against the current count
              val resolved =
                if value == "+1" && w.spec.isInstanceOf[WidgetSpec.Button] then
                  val cur = WidgetSpec.parseValue(w.name, w.spec, c.source).flatMap(_.toIntOption)
                  (cur.getOrElse(0) + 1).toString
                else value
              if !WidgetSpec.validate(w.spec, resolved) then
                Left(s"invalid value for widget '${w.name}': $resolved")
              else Right(WidgetSpec.sourceFor(w.name, w.spec, resolved, id))
    }
    prepared.flatMap { source =>
      // push the rewrite so every client's workspace copy (and any control
      // rendering the parsed value) tracks the new source
      publish(WsEvent.CellSourceChanged(id, source))
      val intentOwner = synchronized {
        workspace.cell(id).filter(c =>
          c.widget.exists(w =>
            w.spec.isInstanceOf[WidgetSpec.Button] || w.spec.isInstanceOf[WidgetSpec.Form]
          )
        ).flatMap(_.managedBy)
      }
      run(id, Vector(CellSource(id, source)), trigger = Some(id), alsoDependentsOf = intentOwner)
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
      sessionSeeded.clear()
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
