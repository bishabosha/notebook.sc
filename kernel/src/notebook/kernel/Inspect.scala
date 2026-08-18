package notebook.kernel

import scala.compiletime.{constValueTuple, erasedValue, summonFrom}
import scala.NamedTuple.NamedTuple

import notebook.core.{DisplayValue, TableColumn}

/** Compile-time derivation of value visualisers. The kernel appends
  * `val __display_x = notebook.kernel.Inspect.of(x)` to each cell wrapper, so
  * this inline expansion happens during the *cell's* compilation — where the
  * full static type is known. Derivation is recursive: at every level (nested
  * collections, named-tuple fields) resolution either finds a derived
  * instance or falls back to the runtime-structural [[Render]] for that part.
  *
  * The flagship case: named tuples erase to plain tuples at runtime, so only
  * compile-time derivation can render their labels.
  */
trait ValueDisplay[T]:
  def display(value: T): DisplayValue

trait LowPriorityValueDisplay:
  /** Collections recurse: `Vector[Vector[(x: Int, y: Int)]]` renders as a
    * sequence of labelled tables. Applies only when the element type itself
    * has a derived display — plain `Vector[Int]` stays on the runtime path.
    */
  inline given nested[A, C[X] <: Iterable[X]](using d: ValueDisplay[A]): ValueDisplay[C[A]] =
    new ValueDisplay[C[A]]:
      def display(coll: C[A]): DisplayValue =
        ValueDisplay.derivedSequence(Render.typeName(coll), coll.iterator, coll.size, d)

  inline given nestedArray[A](using d: ValueDisplay[A]): ValueDisplay[Array[A]] =
    new ValueDisplay[Array[A]]:
      def display(arr: Array[A]): DisplayValue =
        ValueDisplay.derivedSequence("Array", arr.iterator, arr.length, d)

  inline given nestedIArray[A](using d: ValueDisplay[A]): ValueDisplay[IArray[A]] =
    new ValueDisplay[IArray[A]]:
      def display(arr: IArray[A]): DisplayValue =
        ValueDisplay.derivedSequence("IArray", arr.iterator, arr.length, d)

object ValueDisplay extends LowPriorityValueDisplay:

  private[kernel] val MaxRows = 50
  private[kernel] val MaxItems = 100

  /** One renderer per tuple element type, each resolved at compile time:
    * derived instance if the element type has one, runtime [[Render]] if not.
    */
  inline def elemRenderers[V <: Tuple]: List[Any => DisplayValue] =
    inline erasedValue[V] match
      case _: EmptyTuple => Nil
      case _: (h *: t) =>
        ((x: Any) => Inspect.of[h](x.asInstanceOf[h])) :: elemRenderers[t]

  /** A named tuple renders as a labelled record, not the underlying TupleN. */
  inline given namedTuple[N <: Tuple, V <: Tuple]: ValueDisplay[NamedTuple[N, V]] =
    val labels = constValueTuple[N].toList.map(_.toString).toVector
    val renderers = elemRenderers[V].toVector
    new ValueDisplay[NamedTuple[N, V]]:
      def display(value: NamedTuple[N, V]): DisplayValue =
        val values = value.toTuple.productIterator.toVector
        DisplayValue.struct(
          "NamedTuple",
          labels.indices.map(i => labels(i) -> renderers(i)(values(i))).toVector
        )

  /** Table for any labelled-record collection: `labels` are compile-time
    * named-tuple names; rows come from the runtime tuples (schema available
    * even for empty collections).
    */
  private[kernel] def namedTupleTable(
      labels: Vector[String],
      it: Iterator[Any],
      total: Int
  ): DisplayValue =
    val sample = it.take(MaxRows).map(_.asInstanceOf[Product].productIterator.toVector).toVector
    val columns = labels.zipWithIndex.map { (l, i) =>
      TableColumn(l, sample.headOption.map(row => Render.typeName(row(i))).getOrElse(""))
    }
    val rows = sample.map(_.map(v => Render.truncate(String.valueOf(v))))
    DisplayValue.Table(columns, rows, total)

  private[kernel] def derivedSequence(
      tpe: String,
      it: Iterator[Any],
      total: Int,
      d: ValueDisplay[?]
  ): DisplayValue =
    val items = it.take(MaxItems + 1).toVector
    val truncated = items.length > MaxItems
    DisplayValue.Sequence(
      tpe,
      items.take(MaxItems).map(v => d.asInstanceOf[ValueDisplay[Any]].display(v)),
      truncated,
      total = total
    )

  /** A collection of named tuples is a table with labelled columns — even when
    * empty, since the schema comes from the type. Takes precedence over
    * [[LowPriorityValueDisplay.nested]] for this shape.
    */
  inline given namedTupleSeq[N <: Tuple, V <: Tuple, C[X] <: Iterable[X]]
      : ValueDisplay[C[NamedTuple[N, V]]] =
    val labels = constValueTuple[N].toList.map(_.toString).toVector
    new ValueDisplay[C[NamedTuple[N, V]]]:
      def display(coll: C[NamedTuple[N, V]]): DisplayValue =
        namedTupleTable(labels, coll.iterator, coll.size)

  /** Arrays are not Iterable, so they get their own labelled-table instances. */
  inline given namedTupleArray[N <: Tuple, V <: Tuple]: ValueDisplay[Array[NamedTuple[N, V]]] =
    val labels = constValueTuple[N].toList.map(_.toString).toVector
    new ValueDisplay[Array[NamedTuple[N, V]]]:
      def display(arr: Array[NamedTuple[N, V]]): DisplayValue =
        namedTupleTable(labels, arr.iterator, arr.length)

  inline given namedTupleIArray[N <: Tuple, V <: Tuple]: ValueDisplay[IArray[NamedTuple[N, V]]] =
    val labels = constValueTuple[N].toList.map(_.toString).toVector
    new ValueDisplay[IArray[NamedTuple[N, V]]]:
      def display(arr: IArray[NamedTuple[N, V]]): DisplayValue =
        namedTupleTable(labels, arr.iterator, arr.length)

object Inspect:
  /** Resolved at cell compile time: a derived [[ValueDisplay]] if one exists
    * for the binding's static type, the runtime renderer otherwise.
    */
  inline def of[T](value: T): DisplayValue =
    summonFrom:
      case d: ValueDisplay[T] => d.display(value)
      case _                  => Render(value)
