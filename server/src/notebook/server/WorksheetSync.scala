package notebook.server

import notebook.core.CellId

/** Reconciles a worksheet edited on disk with the notebook's own unsaved
  * edits — a three-way merge at the granularity of cells.
  *
  *  - `base`:   the cells as of the last time notebook and file agreed (the
  *              last load, reload or save);
  *  - `mine`:   the notebook's cells now;
  *  - `theirs`: the cells of the file as it is on disk now, with ids
  *              assigned against `base` ([[WorksheetScript.assignIds]]).
  *
  * The rule: **everything follows the disk, except cells the notebook has
  * changed and not yet saved — those the notebook keeps.** A cell changed on
  * both sides is a conflict: the notebook's version stays (it is the one
  * with nowhere else to live; the disk version is still in the file until
  * the next save overwrites it) and the cell is reported.
  *
  * Order follows the disk; cells only the notebook has are placed after the
  * cell they follow in the notebook.
  */
object WorksheetSync:

  final case class Merged(
      cells: Vector[(CellId, String)],
      /** cells changed both on disk and in the notebook — notebook kept */
      conflicts: Vector[CellId]
  )

  def merge(
      base: Vector[(CellId, String)],
      mine: Vector[(CellId, String)],
      theirs: Vector[(CellId, String)]
  ): Merged =
    val b = base.toMap
    val m = mine.toMap
    val t = theirs.toMap
    val conflicts = Vector.newBuilder[CellId]

    // cells present on disk, in disk order
    val fromDisk: Vector[(CellId, String)] = theirs.flatMap { (id, theirSrc) =>
      (b.get(id), m.get(id)) match
        // new on disk
        case (None, None) => Some(id -> theirSrc)
        // an id the notebook also minted for a cell of its own: keep the
        // notebook's, it is unsaved
        case (None, Some(mySrc)) =>
          if mySrc != theirSrc then conflicts += id
          Some(id -> mySrc)
        // deleted in the notebook: stays deleted unless the disk changed it
        // meanwhile (then the content comes back rather than being lost)
        case (Some(baseSrc), None) =>
          if theirSrc == baseSrc then None else Some(id -> theirSrc)
        case (Some(baseSrc), Some(mySrc)) =>
          if theirSrc == baseSrc then Some(id -> mySrc) // only the notebook may have changed it
          else if mySrc == baseSrc || mySrc == theirSrc then Some(id -> theirSrc) // only the disk did
          else
            conflicts += id
            Some(id -> mySrc)
    }

    // cells only the notebook has: its own additions, and cells the disk
    // dropped while the notebook was editing them (a conflict — kept)
    val notebookOnly: Vector[(CellId, String)] = mine.filter { (id, mySrc) =>
      !t.contains(id) && (b.get(id) match
        case None => true
        case Some(baseSrc) =>
          val edited = mySrc != baseSrc
          if edited then conflicts += id
          edited
      )
    }

    // place each after the cell it follows in the notebook
    val myOrder = mine.map(_._1)
    val result = scala.collection.mutable.ArrayBuffer.from(fromDisk)
    for (id, src) <- notebookOnly do
      val before = myOrder.take(myOrder.indexOf(id)).reverse
      val anchor = before.iterator.map(a => result.indexWhere(_._1 == a)).find(_ >= 0)
      result.insert(anchor.fold(0)(_ + 1), id -> src)
    Merged(result.toVector, conflicts.result().distinct)
