package notebook.kernel

import notebook.core.{DisplayValue, TableColumn}
import DisplayValue.*

/** Renders JVM values into the wire display schema. Record-shaped values follow
  * scala-object-notation structure; homogeneous collections of records and
  * dataframes collapse into the tabular schema.
  */
object Render:

  private val MaxItems = 100
  private val MaxRows = 50
  private val MaxDepth = 3
  private val MaxRepr = 1000
  private val MaxGridCols = 100

  def apply(value: Any): DisplayValue = render(value, 0)

  /** Render as a nested item (no top-level table collapsing of the value itself). */
  def item(value: Any): DisplayValue = render(value, 1)

  private def render(value: Any, depth: Int): DisplayValue = value match
    case null => Atom("Null", "null")
    case v: ntdataframe.DataFrame[?] =>
      val columns = v.columnNames.zip(v.columnTypeNames).map(TableColumn(_, _)).toVector
      val rows = v.rowStrings(0, MaxRows).map(_.toVector).toVector
      Table(columns, rows, v.len)
    case v: ntdataframe.VegaChart => DisplayValue.Chart(v.spec)
    case notebook.kernel.Html(page) => DisplayValue.Html(page)
    case notebook.kernel.Extension(kind, payload, fallback) =>
      DisplayValue.Extension(kind, payload, fallback)
    case v: String  => Atom("String", v)
    case v: Char    => Atom("Char", v.toString)
    case v: Boolean => Atom("Boolean", v.toString)
    case v: Byte    => Atom("Byte", v.toString)
    case v: Short   => Atom("Short", v.toString)
    case v: Int     => Atom("Int", v.toString)
    case v: Long    => Atom("Long", v.toString)
    case v: Float   => Atom("Float", v.toString)
    case v: Double  => Atom("Double", v.toString)
    case v: Unit    => Atom("Unit", "()")
    case v: Map[?, ?] =>
      if depth >= MaxDepth then Atom(typeName(v), truncate(v.toString))
      else
        val entries = v.iterator.take(MaxItems).toVector
        DisplayValue.struct(
          typeName(v),
          entries.map((k, x) => truncate(String.valueOf(k)) -> render(x, depth + 1))
        )
    case v: Iterable[?] => renderCollection(typeName(v), v.iterator, v.size, depth)
    case v: Array[?]    => renderCollection(s"Array[${v.getClass.getComponentType.getSimpleName}]", v.iterator, v.length, depth)
    case v: Product if v.productArity > 0 && depth < MaxDepth =>
      DisplayValue.struct(
        typeName(v),
        v.productElementNames.zip(v.productIterator).map((n, x) => n -> render(x, depth + 1)).toVector
      )
    case other => Atom(typeName(other), truncate(String.valueOf(other)))

  private def renderCollection(tpe: String, it: Iterator[Any], size: Int, depth: Int): DisplayValue =
    val items = it.take(MaxItems + 1).toVector
    val truncated = items.length > MaxItems
    val shown = items.take(MaxItems)
    asTable(shown, size)
      .orElse(asGrid(shown, size))
      .getOrElse {
        if depth >= MaxDepth then Atom(tpe, truncate(shown.mkString(", ")))
        else Sequence(tpe, shown.map(render(_, depth + 1)), truncated, total = size)
      }

  /** A collection whose elements are same-shaped records becomes a table. */
  private def asTable(items: Vector[Any], totalRows: Int): Option[DisplayValue] =
    items.headOption match
      case Some(head: Product) if head.productArity > 0 && !head.isInstanceOf[Iterable[?]] =>
        val cls = head.getClass
        val sameShape = items.forall(x => x.getClass == cls)
        if !sameShape then None
        else
          val columns = head.productElementNames.zipWithIndex.map { (n, i) =>
            TableColumn(n, typeName(head.productElement(i)))
          }.toVector
          val rows = items.take(MaxRows).collect { case p: Product =>
            p.productIterator.map(x => truncate(String.valueOf(x))).toVector
          }
          Some(Table(columns, rows, totalRows))
      case _ => None

  private val boxedNames = Map(
    "Integer" -> "Int",
    "Character" -> "Char",
    "Boolean" -> "Boolean",
    "Byte" -> "Byte",
    "Short" -> "Short",
    "Long" -> "Long",
    "Float" -> "Float",
    "Double" -> "Double"
  )

  /** A collection of same-length collections of scalars is a grid: one table
    * with numbered columns (e.g. `Vector.tabulate(5, 5)(...)`). Jagged rows,
    * over-wide rows, or non-scalar cells fall back to the sequence view.
    */
  private[kernel] def asGrid(
      items: Vector[Any],
      totalRows: Int,
      maxRows: Int = MaxRows
  ): Option[DisplayValue.Table] =
    def cellsOf(v: Any): Option[Vector[Any]] = v match
      case it: Iterable[?] => Some(it.iterator.take(MaxGridCols + 1).toVector)
      case arr: Array[?]   => Some(arr.iterator.take(MaxGridCols + 1).toVector)
      case _               => None
    def scalar(v: Any): Boolean = v match
      case null                             => true
      case _: Iterable[?] | _: Array[?]     => false
      case p: Product if p.productArity > 0 => false
      case _                                => true
    if items.isEmpty then None
    else
      val cellRows = items.map(cellsOf)
      if cellRows.exists(_.isEmpty) then None
      else
        val rows = cellRows.flatten
        val width = rows.head.length
        val uniform = width > 0 && width <= MaxGridCols
          && rows.forall(r => r.length == width && r.forall(scalar))
        if !uniform then None
        else
          val columns = (0 until width).map(i => TableColumn(i.toString, typeName(rows.head(i)))).toVector
          Some(
            DisplayValue.Table(
              columns,
              rows.take(maxRows).map(_.map(c => truncate(String.valueOf(c)))),
              totalRows
            )
          )

  def typeName(v: Any): String =
    if v == null then "Null"
    else
      val n = v.getClass.getName
      n.stripSuffix("$").replace('$', '.') match
        // Vector's runtime depth classes (Vector0..Vector6) are an implementation detail
        case s if s.matches("""scala\.collection\.immutable\.Vector\d""") => "Vector"
        case s if s.startsWith("scala.collection.immutable.") => s.stripPrefix("scala.collection.immutable.")
        case s if s.startsWith("java.lang.") =>
          val short = s.stripPrefix("java.lang.")
          boxedNames.getOrElse(short, short)
        case s => s

  def truncate(s: String): String =
    if s.length <= MaxRepr then s else s.take(MaxRepr) + s"… (${s.length} chars)"
