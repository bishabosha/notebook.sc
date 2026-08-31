package notebook.core

/** Dependency graph over cells. `deps(a)` is the set of cells whose bindings
  * `a` reads; evaluation of a cell forces re-evaluation of its transitive
  * dependents, in topological order.
  */
final case class Dag(deps: Map[CellId, Set[CellId]]):

  def dependenciesOf(id: CellId): Set[CellId] = deps.getOrElse(id, Set.empty)

  def dependentsOf(id: CellId): Set[CellId] =
    deps.collect { case (k, v) if v.contains(id) => k }.toSet

  def transitiveDependents(id: CellId): Set[CellId] =
    def loop(frontier: Set[CellId], acc: Set[CellId]): Set[CellId] =
      if frontier.isEmpty then acc
      else
        val next = frontier.flatMap(dependentsOf) -- acc
        loop(next, acc ++ next)
    loop(Set(id), Set.empty) - id

  def withDependencies(id: CellId, dependencies: Set[CellId]): Dag =
    Dag(deps.updated(id, dependencies - id))

  def without(id: CellId): Dag =
    Dag((deps - id).view.mapValues(_ - id).toMap)

  def edges: Vector[DagEdge] =
    deps.toVector
      .flatMap((from, tos) => tos.toVector.map(DagEdge(from, _)))
      .sortBy(e => (e.from, e.to))

  def allIds: Set[CellId] = deps.keySet ++ deps.values.flatten

  /** Topological order of `ids` (dependencies first). Returns Left with the
    * cells involved in a cycle if one exists among `ids`.
    */
  def topologicalOrder(ids: Set[CellId]): Either[Set[CellId], Vector[CellId]] =
    val relevantDeps = ids.map(id => id -> (dependenciesOf(id) & ids)).toMap
    val sorted = Vector.newBuilder[CellId]
    var remaining = relevantDeps
    var done = Set.empty[CellId]
    var progress = true
    while remaining.nonEmpty && progress do
      val (ready, blocked) = remaining.partition((_, ds) => ds.subsetOf(done))
      if ready.isEmpty then progress = false
      else
        // deterministic order among ready cells
        val batch = ready.keys.toVector.sorted
        sorted ++= batch
        done ++= batch
        remaining = blocked
    if remaining.nonEmpty then Left(remaining.keySet) else Right(sorted.result())

  /** The cells to (re-)evaluate when `changed` is evaluated: the cell itself
    * plus all transitive dependents, dependencies-first.
    */
  def evaluationPlan(changed: CellId): Either[Set[CellId], Vector[CellId]] =
    topologicalOrder(transitiveDependents(changed) + changed)

  /** One merged, topologically-ordered plan for a SET of roots — a cascade
    * with several origins (a widget press touches the managed value cell AND
    * the declaring cell's handle observers) is one transaction: every
    * affected cell appears once, ordered across the whole union.
    */
  def evaluationPlan(changed: Set[CellId]): Either[Set[CellId], Vector[CellId]] =
    topologicalOrder(changed.flatMap(c => transitiveDependents(c) + c))

object Dag:
  val empty: Dag = Dag(Map.empty)

  def fromEdges(edges: IterableOnce[DagEdge]): Dag =
    Dag(edges.iterator.toVector.groupBy(_.from).view.mapValues(_.map(_.to).toSet).toMap)
