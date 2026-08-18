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
        val items = coll.iterator.take(ValueDisplay.MaxItems + 1).toVector
        val truncated = items.length > ValueDisplay.MaxItems
        DisplayValue.Sequence(
          Render.typeName(coll),
          items.take(ValueDisplay.MaxItems).map(d.display),
          truncated,
          total = coll.size
        )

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

  /** A collection of named tuples is a table with labelled columns — even when
    * empty, since the schema comes from the type. Takes precedence over
    * [[LowPriorityValueDisplay.nested]] for this shape.
    */
  inline given namedTupleSeq[N <: Tuple, V <: Tuple, C[X] <: Iterable[X]]
      : ValueDisplay[C[NamedTuple[N, V]]] =
    val labels = constValueTuple[N].toList.map(_.toString).toVector
    new ValueDisplay[C[NamedTuple[N, V]]]:
      def display(coll: C[NamedTuple[N, V]]): DisplayValue =
        val sample = coll.iterator.take(MaxRows).map(_.toTuple.productIterator.toVector).toVector
        val columns = labels.zipWithIndex.map { (l, i) =>
          TableColumn(l, sample.headOption.map(row => Render.typeName(row(i))).getOrElse(""))
        }
        val rows = sample.map(_.map(v => Render.truncate(String.valueOf(v))))
        DisplayValue.Table(columns, rows, coll.size)

object Inspect:
  /** Resolved at cell compile time: a derived [[ValueDisplay]] if one exists
    * for the binding's static type, the runtime renderer otherwise.
    */
  inline def of[T](value: T): DisplayValue =
    summonFrom:
      case d: ValueDisplay[T] => d.display(value)
      case _                  => Render(value)
