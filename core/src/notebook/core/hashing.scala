package notebook.core

import scala.util.hashing.MurmurHash3

/** Content-addressed keys for cacheable outputs. A cell's hash covers its own
  * source and the hashes of everything it depends on, so any upstream edit
  * invalidates the whole downstream chain.
  *
  * MurmurHash3 (2 x 32-bit, differently seeded) keeps this identical on JVM and
  * JS; swap in SHA-256 server-side if collision resistance ever matters.
  */
object Hashing:

  def hashParts(parts: Seq[String]): String =
    val a = MurmurHash3.orderedHash(parts, 0x9747b28c)
    val b = MurmurHash3.orderedHash(parts, 0x85ebca6b)
    f"$a%08x$b%08x"

  /** Hash of every cell, computed dependencies-first. Cells on a dependency
    * cycle fall back to hashing source only.
    *
    * `context` contributes per-cell parts BEYOND the source that change the
    * cell's meaning — the import clauses inherited from cells above (an
    * upstream import edit must invalidate cached outputs below even though
    * no DAG edge records it).
    */
  def cellHashes(
      cells: Vector[Cell],
      dag: Dag,
      context: CellId => Seq[String] = _ => Nil
  ): Map[CellId, String] =
    val sources = cells.map(c => c.id -> c.source).toMap
    val order = dag.topologicalOrder(sources.keySet) match
      case Right(sorted) => sorted
      case Left(cyclic)  => sources.keySet.toVector.sorted // degraded: ignore dep hashes below
    order.foldLeft(Map.empty[CellId, String]) { (acc, id) =>
      val depHashes = dag.dependenciesOf(id).toVector.sorted.flatMap(acc.get)
      acc.updated(id, hashParts((sources(id) +: context(id)) ++ depHashes))
    }
