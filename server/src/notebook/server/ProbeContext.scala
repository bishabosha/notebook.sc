package notebook.server

import scala.collection.mutable

import notebook.core.*

/** Assembles the sources the presentation compiler inlines above a probe of
  * one cell, so cross-cell names resolve from sources alone (no evaluation
  * needed). Three contributions:
  *
  *   - the recorded transitive DAG dependencies — authoritative once the
  *     cell has evaluated (or edges were loaded from the file);
  *   - name resolution for everything else: a cell that has never run has
  *     no edges yet, so any name its live source references is looked up
  *     among the other cells' top-level definitions and the defining cells
  *     are inlined too (closed to a fixpoint — definers may themselves
  *     reference further cells);
  *   - inherited imports: at eval time the kernel injects every ABOVE
  *     cell's top-level imports (visible to cells below), whether or not a
  *     DAG edge exists — a name imported upstream resolves to the LIBRARY,
  *     so no edge ever records the dependency (`DataFrame` used below an
  *     `import ntdataframe.DataFrame` cell). Above-cells not inlined in
  *     full contribute just their import clauses, at their notebook
  *     position, so the probe scopes exactly like the evaluator: imports
  *     shadow top-down and never leak upward.
  *
  * Inlined in notebook order; template bodies accept forward references,
  * so ordering never breaks resolution of definitions (imports, by design,
  * only apply below their position).
  */
private[server] object ProbeContext:

  def assemble(
      cells: Vector[Cell],
      layout: Vector[CellId],
      dependenciesOf: CellId => Set[CellId],
      id: CellId,
      source: String
  ): Vector[String] =
    def closure(frontier: Set[CellId], acc: Set[CellId]): Set[CellId] =
      if frontier.isEmpty then acc
      else
        val next = frontier.flatMap(dependenciesOf) -- acc
        closure(next, acc ++ next)

    val byId = cells.map(c => c.id -> c).toMap
    val ordered =
      (layout.flatMap(byId.get) ++
        cells.filterNot(c => layout.contains(c.id)))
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

    // a `notebook.api` widget declaration (`val n = slider(…)`) and its
    // managed cell (`val n: Int = 7`) define the same name; inlining both
    // into one probe would be a double definition. The managed cell is the
    // one cells below actually see, so its declaration is left out whenever
    // the managed cell is in the probe (or IS the cell being probed).
    val shadowedOwners: Set[CellId] = cells.iterator
      .filter(m => m.id == id || included(m.id))
      .flatMap { m =>
        val managedDefs = if m.id == id then ownDefs else defsBy.getOrElse(m.id, Set.empty)
        m.managedBy.filter(owner => defsBy.get(owner).exists(_.exists(managedDefs)))
      }
      .toSet

    // full source for inlined cells; import clauses alone for every other
    // cell above — both at their notebook position
    ordered.filter(c => posOf(c.id) < myPos).flatMap { c =>
      if included(c.id) && !shadowedOwners(c.id) then Some(c.source)
      else
        val imports = CellScan.imports(c.source)
        if imports.isEmpty then None else Some(imports.mkString("\n"))
    }
