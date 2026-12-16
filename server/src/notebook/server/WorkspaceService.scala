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
    worksheetText: Option[String] = None,
    /** the kernel's working directory — what a watched path resolves against */
    workDir: Option[Path] = None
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
  // reactive vars written during the current run, by name: (the cell that
  // wrote it — "" for a write from outside — and whether the value changed).
  // Propagated after the primary cascade. Guarded by the run lock.
  private val pendingVarTx = mutable.LinkedHashMap.empty[String, (CellId, Boolean)]
  // imports seeded into the kernel for not-yet-evaluated cells this session
  // (the compile-scope dependency, satisfied without evaluation)
  private val sessionSeeded = mutable.Map.empty[CellId, Vector[String]]
  // the var write being propagated: (var, the cell whose write caused it).
  // A cell that writes the same var again while its own write is being
  // propagated is a write cycle.
  private var currentVarTx: Option[(String, CellId)] = None
  private val divergedVars = mutable.Map.empty[String, CellId]
  // a write from outside the kernel (the browser's control, a watched path)
  // that the run in progress is to apply: (var, wire value)
  private var currentVarWrite: Option[(String, String)] = None
  // what each cell read through var handles the last time it ran — the
  // re-run rule for vars is dynamic: `get` subscribes to the value,
  // `updated` to every write (TODO.md, "Everything is a reactive var")
  private val varReadsBy = mutable.Map.empty[CellId, Set[String]]
  private val varObservesBy = mutable.Map.empty[CellId, Set[String]]
  // cells whose LAST run was part of a write to a var they observe: what
  // they computed then depended on the write, not only on values, so that
  // result must not be cached. (A run outside any such write sees `updated`
  // as None — exactly what a new session would compute — and is cacheable.)
  private val ranOnUpdate = mutable.Set.empty[CellId]
  // The notebook's saved volatile state (`<file>.state`). Loaded here, ahead
  // of the constructor's refreshStates()/loadCache(), because hashing needs
  // it: a cell's hash folds in the values of the vars it read.
  private val savedState: WorksheetState.State = WorksheetState.read(filePath)
  // vars' current values as SON text, by var name
  private val varSon = mutable.Map.from(savedState.varValues)

  /** A reactive var as the server knows it: the cell whose last evaluation
    * declared it, the control that edits it (None: plain state), and the
    * path to watch for it, if it is an input from disk.
    */
  private final case class VarInfo(cell: CellId, control: Option[WidgetSpec], watch: Option[String])
  private val varInfo = mutable.LinkedHashMap.empty[String, VarInfo]
  // vars' current values in the widgets' wire encoding (what a control shows)
  private val varWire = mutable.Map.empty[String, String]
  // have this kernel session's var seeds been handed over?
  private var varSeedsSent = false
  locally {
    val known = initial.cells.iterator.map(_.id).toSet
    savedState.readsByCell.foreach((cell, vars) => if known(cell) then varReadsBy(cell) = vars)
    // controls are shown before their declaring cell has run again
    savedState.controls.foreach { c =>
      if known(c.cell) then
        varInfo(c.name) = VarInfo(c.cell, c.control, c.watch)
        varWire(c.name) = c.wire
    }
    // a worksheet script carries no edges of its own: prefer the ones its
    // last evaluation recorded over the loader's parse-level guess
    if WorksheetScript.isWorksheet(filePath.getFileName.toString) then
      savedState.edges.groupBy(_.from).foreach { (from, es) =>
        if known(from) then dag = dag.withDependencies(from, es.map(_.to).filter(known).toSet)
      }
  }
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
    Hashing.cellHashes(workspace.cells, dag, id => inheritedByCell.getOrElse(id, all) ++ varSalt(id))

  /** What a cell's hash owes to reactive vars: the serialized value of each
    * var it read (`get`) the last time it ran. This is what makes such cells
    * cacheable: their output is keyed by the values it was computed from.
    * (Every var has a serialized form — its type must have a ReadWriter.)
    */
  private def varSalt(id: CellId): Seq[String] =
    varReadsBy.getOrElse(id, Set.empty).toVector.sorted.flatMap { name =>
      varSon.get(name).map(son => s"var $name = $son")
    }

  def view: WorkspaceView = synchronized {
    WorkspaceView(withControls(workspace.withEdges(dag.edges)), orderedStates)
  }

  // --- reactive vars as the clients see them ---
  // A var with a control is PRESENTED as a widget cell right below its
  // declaring cell — the shape the UI already draws a control from (a cell
  // with a widget spec, whose one-line source carries the current value).
  // It exists only in this view: the kernel, the DAG, hashing and the saved
  // notebook know nothing of it; the var's state lives in the kernel's
  // store. A SetWidget addressed to one is a write to the var.

  private def controlId(cell: CellId, name: String): CellId = s"$cell--$name"

  /** The var a control cell id stands for. */
  private def controlVar(id: CellId): Option[(String, VarInfo)] =
    varInfo.collectFirst { case (name, info) if info.control.isDefined && controlId(info.cell, name) == id => name -> info }

  private def controlSource(name: String, spec: WidgetSpec): String =
    WidgetSpec.sourceFor(name, spec, varWire.getOrElse(name, WidgetSpec.defaultValue(spec)))

  private def withControls(ws: Workspace): Workspace =
    var last = Map.empty[CellId, CellId] // owner -> the last cell of its run so far
    varInfo.foldLeft(ws) { case (acc, (name, info)) =>
      info.control match
        case Some(spec) if acc.cell(info.cell).isDefined =>
          val id = controlId(info.cell, name)
          val after = last.getOrElse(info.cell, info.cell)
          last = last.updated(info.cell, id)
          acc.addCell(
            Cell(id, CellKind.Code, controlSource(name, spec), managedBy = Some(info.cell), widget = Some(Widget(name, spec))),
            Some(after)
          )
        case _ => acc
    }

  /** The latest value of a var, from the kernel. Clients are told when what
    * a control shows has moved.
    */
  private def recordVarValue(v: KernelProtocol.VarValue): Unit =
    varSon(v.name) = v.son
    if !varWire.get(v.name).contains(v.wire) then
      varWire(v.name) = v.wire
      varInfo.get(v.name).foreach { info =>
        info.control.foreach(spec => publish(WsEvent.CellSourceChanged(controlId(info.cell, v.name), controlSource(v.name, spec))))
      }

  /** A cell's vars are exactly the ones its last evaluation declared. */
  private def recordDeclarations(cid: CellId, decls: Vector[KernelProtocol.VarDecl]): Unit =
    val declared = decls.map(_.name).toSet
    val gone = varInfo.collect { case (name, info) if info.cell == cid && !declared(name) => name }.toVector
    gone.foreach(forgetVar)
    var controlsChanged = gone.nonEmpty
    decls.foreach { d =>
      val now = VarInfo(cid, d.control, d.watch)
      if !varInfo.get(d.name).contains(now) then
        if varInfo.get(d.name).forall(old => old.control != now.control || old.cell != now.cell) then controlsChanged = true
        varInfo(d.name) = now
    }
    if controlsChanged then publish(WsEvent.WorkspaceChanged(""))

  private def forgetVar(name: String): Unit =
    varInfo -= name
    varSon -= name
    varWire -= name
    watchStamps -= name

  // --- inputs from disk: vars the server writes when a path changes ---

  private val watchStamps = mutable.Map.empty[String, Long]

  /** A number that changes whenever the file or directory does (0: absent). */
  private def stampOf(path: String): Long =
    try
      val p = workDir.orElse(Option(filePath.getParent)).getOrElse(java.nio.file.Paths.get("")).resolve(path)
      if Files.isDirectory(p) then
        val entries = Files.list(p)
        try
          var acc = 17L
          entries.forEach { e =>
            acc = acc * 31 + e.getFileName.toString.hashCode
            acc = acc * 31 + (try Files.getLastModifiedTime(e).toMillis catch case _: Exception => 0L)
          }
          acc
        finally entries.close()
      else if Files.exists(p) then Files.getLastModifiedTime(p).toMillis
      else 0L
    catch case NonFatal(_) => 0L

  /** Look at every watched path once; write the var of each that changed
    * since the last look (the first look only takes note). Called by the
    * watcher thread.
    */
  def pollWatches(): Unit =
    val watched = synchronized(varInfo.toVector.collect { case (name, VarInfo(_, _, Some(path))) => name -> path })
    watched.foreach { (name, path) =>
      val now = stampOf(path)
      val before = synchronized(watchStamps.put(name, now))
      if before.exists(_ != now) then
        try setVar(name, now.toString)
        catch case NonFatal(_) => ()
    }

  /** Write a var from outside the kernel — a control in the browser, or a
    * watched path — and re-run what reads it. `wire` is the widgets' wire
    * encoding of the value.
    */
  def setVar(name: String, wire: String): Either[String, RunResponse] =
    val prepared = synchronized {
      varInfo.get(name) match
        case None => Left(s"no such var: $name")
        case Some(info) =>
          info.control match
            case Some(spec) if !WidgetSpec.validate(spec, wire) => Left(s"invalid value for '$name': $wire")
            case _                                              => Right(info.cell)
    }
    prepared.flatMap(cell => run(cell, varWrite = Some((name, wire))))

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

  /** A var's control is drawn below its declaring cell but is not a cell of
    * the notebook: inserting "after" one means after the declaring cell.
    */
  private def realCell(a: CellId): CellId = controlVar(a).map(_._2.cell).getOrElse(a)

  def addCell(after: Option[CellId], kind: CellKind): WorkspaceView = synchronized {
    val id = workspace.freshId
    val source = kind match
      case CellKind.Code => ""
      case CellKind.Text => ""
    workspace = workspace.addCell(Cell(id, kind, source), after.map(realCell))
    refreshStates()
    // other clients (a second tab, an API script) only learn of a cell
    // through events — without this they keep showing the old set of cells
    publish(WsEvent.WorkspaceChanged(""))
    view
  }

  def removeCell(id: CellId): WorkspaceView = synchronized {
    dropCell(id)
    syncDeps()
    refreshStates()
    publish(WsEvent.WorkspaceChanged(""))
    view
  }

  private def dropCell(id: CellId): Unit =
    varReadsBy -= id
    varObservesBy -= id
    ranOnUpdate -= id
    varInfo.collect { case (name, info) if info.cell == id => name }.toVector.foreach(forgetVar)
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
      /** instead of evaluating `id`: apply this outside write to a var that
        * `id` declares, and re-run what reads the var
        */
      varWrite: Option[(String, String)] = None
  ): Either[String, RunResponse] = synchronized {
    runActive = true
    currentTrigger = trigger
    currentVarWrite = varWrite
    // "running" a var's control means running the cell that declares it
    val target = controlVar(id).map(_._2.cell).getOrElse(id)
    try runImpl(target, sources)
    finally
      runActive = false
      currentTrigger = None
      currentVarWrite = None
      pendingCancels.clear() // cancels are scoped to the run they interrupt
  }

  /** The var whose write is being propagated (`var:<name>`) — threaded into
    * every Eval of that cascade, which is what `Var.updated` sees.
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
        pendingVarTx.clear()
        val visiting = mutable.Set.empty[CellId]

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
              val ok = depsOk && evalOne(cid)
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

        currentVarWrite match
          case None =>
            val rootOk = ensureEvaluated(id, force = true)
            if rootOk then cascadeFrom(Set(id))
          case Some((name, wire)) =>
            // an outside write: the declaring cell is NOT re-run (the var's
            // state outlives it) — only brought up if this session has not
            // run it, since the var exists in the kernel once declared
            if ensureEvaluated(id, force = false) then
              kernel.request(KernelRequest.SetVar(name, wire)) match
                case KernelResponse.VarSet(changed, Some(v)) =>
                  recordVarValue(v)
                  pendingVarTx(name) = ("", changed)
                case _ => ()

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
        // vars — hence the loop). Propagating a write re-runs, in one plan,
        //  - the cells that READ the var (`get`), when the value changed;
        //  - the cells that OBSERVE it (`updated`), on every write.
        // The var is the cascade's trigger, which is what `updated` sees.
        // A cell writing the var again while its OWN write is being
        // propagated is a write cycle: fail it instead of looping forever
        // (a different cell writing in response is a new transaction — a
        // cell that observes and then writes must settle on its next run;
        // the transaction count bounds anything that never does).
        def varWriteDidNotConverge(name: String, writer: CellId, why: String): Unit =
          workspace.cell(writer).orElse(varInfo.get(name).flatMap(i => workspace.cell(i.cell))).foreach { c =>
            val hash = currentHashes.getOrElse(c.id, "")
            setState(
              CellState(
                c.id, CellStatus.Error, hash, None, Vector.empty, "",
                Some(
                  s"reactive write did not converge: cell '$writer' $why '$name'. " +
                    "A write of an unchanged value does not re-run value readers, so a cell that " +
                    "reads and writes a var is fine when it settles (e.g. set(56)) — but an " +
                    "unconditional transformation like update(_ + 1) in a cell that also reads the " +
                    "var with get, or an unconditional write in a cell that asks `updated` of it, " +
                    "can never stabilize."
                ),
                0L
              )
            )
            sessionOk -= c.id
          }
        divergedVars.clear()
        var varTransactions = 0
        while pendingVarTx.nonEmpty do
          val (name, (writer, changed)) = pendingVarTx.head
          pendingVarTx.remove(name)
          varTransactions += 1
          if varTransactions > 64 then
            varWriteDidNotConverge(name, writer, "is part of a chain of writes that never settles, last to")
            pendingVarTx.clear()
          else
            def cellsWith(index: mutable.Map[CellId, Set[String]]): Set[CellId] =
              index.iterator.collect { case (c, names) if names(name) && workspace.cell(c).isDefined => c }.toSet
            val observers = cellsWith(varObservesBy)
            val readers = if changed then cellsWith(varReadsBy) else Set.empty[CellId]
            val savedTrigger = currentTrigger
            currentTrigger = Some(s"var:$name")
            currentVarTx = Some((name, writer))
            try
              if readers.nonEmpty || observers.nonEmpty then
                refreshStates() // the value moved: its readers' hashes did too
                cascadeFrom(Set.empty, alsoRun = readers ++ observers)
            finally
              currentTrigger = savedTrigger
              currentVarTx = None
            divergedVars.remove(name).foreach { again =>
              varWriteDidNotConverge(name, again, "keeps writing, while its own write is being propagated, to")
              pendingVarTx -= name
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
      varSeedsSent = false
      workspace.cells.foreach(c => markStale(c.id))
      publish(WsEvent.KernelRestarted)
      view
    }

  /** Cells whose outputs depend on in-memory reactive-var state: their
    * results cannot be keyed by source hashes, so the output cache must skip
    * them (the managed var cells and everything downstream of them).
    */
  private def volatileCells: Set[CellId] =
    // cells whose last run reacted to a write (`updated` was Some): that
    // result depended on what triggered the run. (Reading a var's VALUE is
    // no reason to skip the cache — the value is part of the cell's hash.)
    val observers = ranOnUpdate.toVector
    val roots = observers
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
    if isWorksheet then initial.cells.map(c => c.id -> c.source)
    else Vector.empty

  /** The file text the notebook last agreed with — a watcher compares the
    * file against this to tell an outside edit from our own save.
    */
  def knownDiskText: Option[String] = synchronized {
    if isWorksheet then Some(diskLayout.text) else None
  }

  /** The notebook's cells, in notebook order. */
  private def userCells: Vector[Cell] = cellsInNotebookOrder

  /** Make the workspace's user cells exactly `target` (ids, sources, order),
    * keeping the identity — outputs, session state, managed widget cells —
    * of every cell that is still there. Returns the cells that are new or
    * whose source changed.
    */
  private def applyCells(target: Vector[(CellId, String)]): Vector[CellId] =
    val targetIds = target.map(_._1).toSet
    val touched = Vector.newBuilder[CellId]
    userCells.filterNot(c => targetIds(c.id)).foreach { c =>
      // whatever read from a vanished cell lost its dependency edge with
      // it: those cells need their edges re-seeded and a re-run (the name
      // may now come from elsewhere — or from nowhere, which is an error
      // worth showing)
      touched ++= dag.dependentsOf(c.id).filter(d => targetIds(d))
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
          workspace = workspace.addCell(Cell(id, CellKind.Code, source), prev)
          touched += id
      prev = Some(id)
    // order: the target's
    val byId = workspace.cells.iterator.map(c => c.id -> c).toMap
    val ordered = target.flatMap((id, _) => byId.get(id))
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
    saveVolatileState()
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

  /** The companion `.state` file: flushed here, on save, and nowhere else —
    * interaction (a slider drag, a var write) never touches the disk. Kept
    * once it exists, so state that has gone away is also cleared from it.
    */
  private def saveVolatileState(): Unit =
    val cellIds = workspace.cells.iterator.map(_.id).toSet
    val state = WorksheetState.State(
      vars = varSon.toVector.sorted.map(WorksheetState.VarValue(_, _)),
      controls = varInfo.toVector.collect {
        case (name, info) if cellIds(info.cell) =>
          WorksheetState.ControlEntry(name, info.cell, info.control, info.watch, varWire.getOrElse(name, ""))
      },
      reads = varReadsBy.toVector
        .collect { case (cell, vars) if vars.nonEmpty && cellIds(cell) => WorksheetState.CellReads(cell, vars.toVector.sorted) }
        .sortBy(_.cell),
      edges = if isWorksheet then dag.edges.filter(e => cellIds(e.from) && cellIds(e.to)) else Vector.empty
    )
    if !state.isEmpty || Files.exists(WorksheetState.pathFor(filePath)) then
      WorksheetState.write(filePath, state)

  /** Write the user's cells back into the worksheet's text. Throws (→ "save failed: …") rather than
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
    workspace.cells.filter(_.kind == CellKind.Text).foreach { c =>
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
        // a new kernel session starts its vars from their saved values
        if !varSeedsSent then
          varSeedsSent = true
          if varSon.nonEmpty then
            try
              kernel.request(
                KernelRequest.SeedVars(varSon.toVector.sorted.map(KernelProtocol.VarValue(_, _)))
              )
            catch case NonFatal(_) => ()
        currentEval = Some(cid)
        val response =
          try kernel.request(KernelRequest.Eval(cid, cell.source, visibleAbove(cid), currentTrigger))
          finally currentEval = None
        response match
          case ev: KernelResponse.Evaluated =>
            // a managed cell structurally depends on its owner (the kernel
            // only reports binding references, and a widget cell has none)
            // every var the cell wrote, changed value or not
            val touchedVars = (ev.varTouches ++ ev.varWrites).distinct
            val readsBefore = varReadsBy.getOrElse(cid, Set.empty)
            varReadsBy(cid) = ev.varReads.toSet
            varObservesBy(cid) = ev.varObserves.toSet
            if currentTrigger.exists(t => ev.varObserves.exists(n => t == s"var:$n")) then ranOnUpdate += cid
            else ranOnUpdate -= cid
            // the vars this cell declared, and the values of the vars it
            // declared or changed
            recordDeclarations(cid, ev.varDecls)
            val reported = ev.varValues
            reported.foreach(recordVarValue)
            val depsBefore = dag.dependenciesOf(cid)
            dag = dag.withDependencies(cid, ev.dependsOn.toSet)
            // the hash chains dependency hashes, so when evaluation corrects
            // this cell's edges (a worksheet's seeded edges; a reader moving
            // from a widget's declaration to its managed cell) the result
            // belongs under the NEW hash. Left under the old one, the next
            // mid-run refreshStates (widget reconciliation) would mark this
            // just-evaluated cell Stale.
            // (the same goes for the vars it read: their values are part
            // of the hash, and which ones it reads is only known now)
            val hash =
              if dag.dependenciesOf(cid) == depsBefore && varReadsBy(cid) == readsBefore && reported.isEmpty
              then hashBeforeEval
              else currentHashes.getOrElse(cid, hashBeforeEval)
            touchedVars.foreach { name =>
              val changed = ev.varWrites.contains(name)
              // an unchanged write matters only to cells that asked `updated`
              val observed = varObservesBy.exists((c, names) => names(name) && workspace.cell(c).isDefined)
              if changed || observed then
                // writing again while one's own write to the same var is
                // being propagated: a cycle, unless this write is an
                // unchanged value that this cell does not itself observe
                // (the settling re-run of a read-and-write cell)
                val ownTransaction = currentVarTx.contains((name, cid))
                val retriggersSelf = changed || varObservesBy.get(cid).exists(_(name))
                if ownTransaction && retriggersSelf then divergedVars(name) = cid
                else if !ownTransaction then
                  pendingVarTx(name) = (cid, changed || pendingVarTx.get(name).exists(_._2))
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
            varSeedsSent = false
            false
          case _ => false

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
          // a var's control: skip the echo of a value it already holds
          // (a slider re-sends its last value on release) — but a button or
          // a form is an intent, and every press / submit is a write
          controlVar(id).exists { (name, info) =>
            varWire.get(name).contains(value)
              && !info.control.exists(sp => sp.isInstanceOf[WidgetSpec.Button] || sp.isInstanceOf[WidgetSpec.Form])
          }
        }
        if !alreadyApplied then
          try setWidget(id, value)
          catch case NonFatal(_) => ()
      }

  /** A control's value was changed in the browser: `id` is the control cell
    * the client sees ([[withControls]]); the write goes to its var.
    */
  def setWidget(id: CellId, value: String): Either[String, RunResponse] =
    synchronized(controlVar(id)) match
      case Some((name, _)) => setVar(name, value)
      case None            => Left(s"$id is not a control")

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
      varSeedsSent = false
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
