package ntdataframe

import java.time.LocalDate
import scala.reflect.ClassTag
import scala.util.chaining.*
import scala.collection.mutable

import NamedTuple.{NamedTuple, AnyNamedTuple, Names, DropNames}
import DataFrame.Col
import DataFrame.SparseArr
import DataFrame.TagsOf

import TupleUtils.*
import scala.util.boundary, boundary.break
import scala.deriving.Mirror
import scala.collection.mutable.ArrayBuilder
import ntdataframe.DataFrame.Single
import ntdataframe.DataFrame.IsExprRes
import ntdataframe.DataFrame.IsScanRes
import ntdataframe.DataFrame.IsGExprRes
import ntdataframe.DataFrame.IsConcat
import ntdataframe.DataFrame.ExprFunc

object DataFrame:

  def showDF[T](df: DataFrame[T], n: Int = 10): String =
    if df.cols.isEmpty then return "Empty DataFrame"
    val shape = s"shape: (${df.len}, ${df.cols.size})"

    val dataRows: IndexedSeq[IArray[String]] = df.rowStrings(0, n)

    // Calculate column widths
    val columnWidths: Seq[Int] = df.cols.zipWithIndex.map: (col, index) =>
      val headerWidth = col.name.length
      val dataWidth = dataRows.map(_(index).length).maxOption.getOrElse(0)
      math.max(headerWidth, dataWidth) + 2 // Add padding

    // Format header
    val header = df.cols
      .zip(columnWidths)
      .map: (col, width) =>
        String.format(s" %-${width - 2}s ", col.name)
      .mkString("│", "┆", "│")
    val headerLine = "┌" + columnWidths.map("─" * _).mkString("┬") + "┐"
    val headerSeparator = "╞" + columnWidths.map("═" * _).mkString("╪") + "╡"
    // Format data rows
    val formattedRows = dataRows.map { row =>
      row
        .zip(columnWidths)
        .map: (value, width) =>
          String.format(s" %-${width - 2}s ", value)
        .mkString("│", "┆", "│")
    }

    val footerLine = "└" + columnWidths.map("─" * _).mkString("┴") + "┘"

    // Print the formatted output
    val sb = StringBuilder()
    sb ++= shape += '\n'
    sb ++= headerLine += '\n'
    sb ++= header += '\n'
    sb ++= headerSeparator += '\n'
    formattedRows.foreach(sb ++= _ += '\n')
    sb ++= footerLine
    sb.result()
  end showDF

  trait TagsOf[T]:
    def names: IArray[String]
    def tags: IArray[ClassTag[?]]
    def shows: IArray[DFShow[?]]

  object TagsOf:
    final class TagsOfNT[T](val names: IArray[String], ts: Tuple, ss: Tuple) extends TagsOf[T]:
      val tags = ts.toIArray.map(_.asInstanceOf[ClassTag[?]])
      val shows = ss.toIArray.map(_.asInstanceOf[DFShow[?]])

    transparent inline given [T: NamesOf as ns]: TagsOf[T] =
      TagsOfNT[T](
        ns.names,
        compiletime.summonAll[Tuple.Map[DropNames[NamedTuple.From[T]], ClassTag]],
        compiletime.summonAll[Tuple.Map[DropNames[NamedTuple.From[T]], DFShow]]
      )

  def col[T: {Ref as ref}]: ref.type = ref
  def group[D <: AnyNamedTuple, T](using ref: GRef[D, T]): ref.type = ref

  final class GRef[D <: AnyNamedTuple, T](arity: Int = 1):
    def key: NamedTuple.Map[D, GExpr] =
      Tuple.fromArray(Array.tabulate[Any](arity)(i => GKeys[Any](i))).asInstanceOf
    def size: GExpr[Int] = GCount

  /** Column aggregations usable inside [[GroupBy.agg]], e.g.
    * `group.key ++ (total = sum(col.amount))`.
    */
  def sum[A: {Numeric as num}](ref: ColRef[?, A]): GExpr[A] = GSum(ref.name, num)
  def min[A: {Ordering as ord}](ref: ColRef[?, A]): GExpr[A] = GMin(ref.name, ord)
  def max[A: {Ordering as ord}](ref: ColRef[?, A]): GExpr[A] = GMax(ref.name, ord)
  def mean[A: {Fractional as frac}](ref: ColRef[?, A]): GExpr[A] = GMean(ref.name, frac)
  def first[A](ref: ColRef[?, A]): GExpr[A] = GFirst(ref.name)
  def last[A](ref: ColRef[?, A]): GExpr[A] = GLast(ref.name)
  /** Row count — usable in [[DataFrame.aggregate]] (grouped `agg` has `group.size`). */
  def count: GExpr[Int] = GCount

  /** Running sum of a column — the common [[scan]]:
    * `df.withScan((cum = cumSum(col.gain)))`.
    */
  def cumSum[A: {Numeric as num}](ref: ColRef[?, A]): ScanExpr[A] =
    scan(num.zero)((acc: A, v: A) => num.plus(acc, v))(ref)

  /** Comparison/logic/mapping operators on column expressions, so the common
    * cases need no `fun` ceremony: `df.filter(col.State === "COMPLETED")`,
    * `col.date.map(YearMonth.from)`, `col.Debit.nonEmpty && !col.flag`.
    *
    * Comparisons and logic build REIFIED nodes ([[Cmp]]/[[Equality]]/
    * [[And]]/[[Or]]/[[Not]]) rather than opaque closures, so predicate
    * evaluation can compile them into per-column primitive kernels (see
    * `evalMask`) instead of routing every row through a lambda chain.
    * `fun`/`map`/`mapN` remain the general escape hatch and keep the
    * interpreted per-row path.
    */
  extension [A](e: Expr[?, A])
    /** Unary column function with the input type inferred from the column. */
    def map[B](f: A => B): Expr[Any, B] = fun(f)(e)
    def ===(rhs: Expr[?, A]): Expr[Any, Boolean] = Equality(negated = false, e, rhs)
    /** NOTE: ends in `=` without being `<=`/`>=`/`!=`, so Scala parses it at
      * assignment precedence — parenthesise inside `&&`/`||` chains.
      */
    def !==(rhs: Expr[?, A]): Expr[Any, Boolean] = Equality(negated = true, e, rhs)
    def isIn(vs: Set[A]): Expr[Any, Boolean] = fun((a: A) => vs(a))(e)

  extension [A, B](t: (Expr[?, A], Expr[?, B]))
    /** Binary column function with input types inferred from the columns:
      * `(col.amount, col.currency).map2((a, c) => Money(a, Currency.valueOf(c)))`.
      */
    def map2[C](f: (A, B) => C): Expr[Any, C] = fun(f)(t(0), t(1))

  extension [A, B, C](t: (Expr[?, A], Expr[?, B], Expr[?, C]))
    /** Ternary column function with input types inferred from the columns. */
    def map3[D](f: (A, B, C) => D): Expr[Any, D] = fun(f)(t(0), t(1), t(2))

  extension [A, B, C, D](t: (Expr[?, A], Expr[?, B], Expr[?, C], Expr[?, D]))
    /** 4-ary column function with input types inferred from the columns. */
    def map4[E](f: (A, B, C, D) => E): Expr[Any, E] = fun(f)(t(0), t(1), t(2), t(3))

  extension [A, B, C, D, E](t: (Expr[?, A], Expr[?, B], Expr[?, C], Expr[?, D], Expr[?, E]))
    /** 5-ary column function with input types inferred from the columns. */
    def map5[F](f: (A, B, C, D, E) => F): Expr[Any, F] = fun(f)(t(0), t(1), t(2), t(3), t(4))

  /** Plan-visible constant column: `series = lit("Total Spending")` — the
    * reified [[Lit]] node, where `fun(v)` would hide the constant in a splice.
    */
  def lit[A](v: A): Expr[Any, A] = Lit(v)

  /** 1-based running count of equal values seen so far in the column — the
    * disambiguator for repeated keys (same-day transactions etc.):
    * `df.withScan((dateIdx = occurrence(col.date)))`.
    */
  def occurrence[A](e: Expr[?, A]): ScanExpr[Int] =
    ScanExpr(
      0,
      args =>
        val x = args(0).asInstanceOf[ExprFunc[A]]
        val counts = scala.collection.mutable.Map.empty[A, Int].withDefaultValue(0)
        (_, i) =>
          val k = x(i)
          val next = counts(k) + 1
          counts(k) = next
          next,
      IArray(e)
    )

  // Binary helpers take an Expr rhs uniformly: a literal is written
  // explicitly as `lit(v)` (`col.date > lit(cutoff)`), and a second column
  // works with no extra API (`col.date > col.seedDate`).
  extension [A](e: Expr[?, A])(using ord: Ordering[A])
    def <(rhs: Expr[?, A]): Expr[Any, Boolean] = Cmp(CmpOp.Lt, e, rhs, ord)
    def <=(rhs: Expr[?, A]): Expr[Any, Boolean] = Cmp(CmpOp.Le, e, rhs, ord)
    def >(rhs: Expr[?, A]): Expr[Any, Boolean] = Cmp(CmpOp.Gt, e, rhs, ord)
    def >=(rhs: Expr[?, A]): Expr[Any, Boolean] = Cmp(CmpOp.Ge, e, rhs, ord)

  /** Reified arithmetic on numeric columns — plan-visible [[Arith]] nodes:
    * `amount = col.credit - col.debit`, `col.value * lit(2)`.
    */
  extension [A](e: Expr[?, A])(using num: Numeric[A])
    def +(rhs: Expr[?, A]): Expr[Any, A] = Arith(ArithOp.Add, e, rhs, num)
    def -(rhs: Expr[?, A]): Expr[Any, A] = Arith(ArithOp.Sub, e, rhs, num)
    def *(rhs: Expr[?, A]): Expr[Any, A] = Arith(ArithOp.Mul, e, rhs, num)
    def unary_- : Expr[Any, A] = Arith(ArithOp.Sub, Lit(num.zero), e, num)

  extension (e: Expr[?, String])
    def isEmpty: Expr[Any, Boolean] = fun((s: String) => s.isEmpty)(e)
    def nonEmpty: Expr[Any, Boolean] = fun((s: String) => s.nonEmpty)(e)
    def containsSubstring(rhs: Expr[?, String]): Expr[Any, Boolean] =
      fun((s: String, v: String) => s.contains(v))(e, rhs)
    def startsWith(rhs: Expr[?, String]): Expr[Any, Boolean] =
      fun((s: String, v: String) => s.startsWith(v))(e, rhs)

  /** Option-typed columns (as produced by [[leftJoin]]) coalesce at the
    * expression level: `col.byDate.orElse(col.single).getOrElse(col.cur)`.
    */
  extension [A](e: Expr[?, Option[A]])
    def orElse(rhs: Expr[?, Option[A]]): Expr[Any, Option[A]] =
      fun((a: Option[A], b: Option[A]) => a.orElse(b))(e, rhs)
    def getOrElse(rhs: Expr[?, A]): Expr[Any, A] =
      fun((a: Option[A], b: A) => a.getOrElse(b))(e, rhs)

  /** String expressions joined with a separator (polars `concat_str`):
    * `name = concatStr(" - ")(col.kind, col.merchant)`.
    */
  def concatStr(sep: String)(exprs: Expr[?, String]*): Expr[Any, String] =
    val opt: IArray[ExprFunc[?]] => ExprFunc[String] = args =>
      i => args.map(a => a(i).asInstanceOf[String]).mkString(sep)
    Splice(opt, IArray.from(exprs))

  extension (e: Expr[?, Boolean])
    def unary_! : Expr[Any, Boolean] = Not(e)
    // NOTE not short-circuiting: both sides evaluate for every row (as the
    // closure-based version always did), which keeps batch evaluation exact
    def &&(other: Expr[?, Boolean]): Expr[Any, Boolean] = And(e, other)
    def ||(other: Expr[?, Boolean]): Expr[Any, Boolean] = Or(e, other)

  inline def loop[T](arr: IArray[T])(inline f: (T, Int) => Unit): Unit =
    var i = 0
    val len = arr.length
    while i < len do
      f(arr(i), i)
      i += 1

  inline def loop[T](sparse: SparseArr[T])(inline f: (T, Int) => Unit): Unit =
    var init = 0
    var i = 0
    val cells = sparse.untils.length
    while i < cells do
      val limit = sparse.untils(i)
      val cell = sparse.values(i)
      var j = init
      while j < limit do
        f(cell, j)
        j += 1
      i += 1
      init = limit
    end while

  private inline def binarySearch[T](arr: IArray[T])(inline upperBoundedBy: T => Boolean): Int =
    var low = 0
    var high = arr.length - 1
    var result = -1 // Default: not found

    while low <= high do
      val mid = low + ((high - low) / 2)
      if upperBoundedBy(arr(mid)) then
        result = mid
        high = mid - 1
      else low = mid + 1
    result
  end binarySearch

  def check[T](sparse: SparseArr[T]): Unit =
    require(
      sparse.untils.length == sparse.values.length,
      s"inconsistent sparse array, untils: ${sparse.untils.length}, values: ${sparse.values.length}"
    )

  inline def loopRanges[T](sparse: SparseArr[T])(inline f: (T, Int, Int) => Unit): Unit =
    check(sparse)
    var init = 0
    var i = 0
    val cells = sparse.untils.length
    while i < cells do
      val limit = sparse.untils(i)
      val cell = sparse.values(i)
      f(cell, init, limit)
      i += 1
      init = limit
    end while

  case class Col[T](name: String, isDense: Boolean, tag: ClassTag[T], dfShow: DFShow[T])
  case class SparseArr[T](untils: IArray[Int], values: IArray[T]):
    self =>
    def size: Int =
      check(self)
      if untils.isEmpty then 0 else untils.last

    def apply(i: Int): T =
      check(self)
      val cellIdx = binarySearch(untils)(_ > i)
      if i < 0 || cellIdx == -1 then throw IndexOutOfBoundsException(s"index $i out of bounds")
      values(cellIdx)

    def slice(startIdx: Int, untilIdx: Int)(using ClassTag[T]): SparseArr[T] =
      check(self)
      val uBuf = IArray.newBuilder[Int]
      val dBuf = IArray.newBuilder[T]
      sliceTo(startIdx, untilIdx, 0, uBuf, dBuf)
      SparseArr(
        uBuf.result(),
        dBuf.result()
      )

    type BuilderOf[T] = scala.collection.mutable.Builder[T, IArray[T]]
    private[SparseArr] def sliceTo(
        startIdx: Int,
        untilIdx: Int,
        offset: Int,
        uBuf: BuilderOf[Int],
        dBuf: BuilderOf[T]
    )(using ClassTag[T]): Unit =
      val len = untilIdx - startIdx
      boundary:
        loop(untils): (limit, i) =>
          if limit > startIdx || limit >= untilIdx then
            if limit >= untilIdx then
              uBuf += offset + len
              dBuf += values(i)
              break()
            else
              uBuf += offset + (limit - startIdx)
              dBuf += values(i)

    override def toString(): String =
      check(self)
      val sb = StringBuilder()
      sb ++= "SparseArr("
      var seen = 0
      loopRanges(self) { (cell, from, until) =>
        if seen > 0 then sb ++= ", "
        sb ++= s"$cell[$from..<$until]"
        seen += 1
      }
      sb ++= ")"
      sb.result()
  end SparseArr

  object SparseArr:
    class Builder[T: ClassTag](len: Int):
      private val untils = IArray.newBuilder[Int]
      private val values = IArray.newBuilder[T]
      private var init = 0

      def copyFromSparse(sparse: SparseArr[T], from: Int, until: Int): Unit =
        sparse.sliceTo(from, until, init, untils, values)
        init += until - from

      def result: SparseArr[T] =
        assert(init == len, s"expected $len elements, got $init")
        SparseArr(untils.result(), values.result()).tap(check)

  /** The lookup key for one group: the bare value for single-column groupings,
    * the tuple of key values for multi-column groupings.
    */
  type GroupKey[A <: AnyNamedTuple] = DropNames[A] match
    case v *: EmptyTuple => v
    case _               => DropNames[A]

  trait GroupBy[A <: AnyNamedTuple, T]:
    def keys: DataFrame[A]
    def get(filter: GroupKey[A]): Option[DataFrame[T]]
    /** All groups as (key, frame) pairs in first-occurrence order — on a
      * sorted frame, that is sorted order, so ordered traversal (e.g. a
      * month-by-month report) needs no keys/sort/get dance.
      */
    def groups: Iterator[(GroupKey[A], DataFrame[T])]
    def columns[Exprs <: Tuple](
        f: DataFrame.Ref[T] ?=> Exprs
    )[Ls <: Tuple: {DataFrame.IsExprLabels[Exprs], SubNames[T]}]: GroupBy[A, FilterNames[Ls, T]]
    def agg[F <: AnyNamedTuple](
        f: (DataFrame.GRef[A, T], DataFrame.Ref[T]) ?=> F
    )[R <: AnyNamedTuple: {IsGExprRes[F], TagsOf}]: DataFrame[R]

    /** Transform each group and merge the results in group order — the
      * `groups.map(f).reduce(_.concat(_))` idiom, empty-safe:
      * `byKind.transform((_, g) => g.withScan(...))`.
      */
    def transform[U: {Mirror.ProductOf, TagsOf}](
        f: (GroupKey[A], DataFrame[T]) => DataFrame[U]
    ): DataFrame[U] =
      groups.map(f(_, _)).reduceLeftOption(_.concat(_)).getOrElse(DataFrame.empty[U])

  private class GroupByImpl[N <: String, V: ClassTag, T](
      upstream: DataFrame[?],
      // LinkedHashMap: groups keep first-occurrence order, so aggregation
      // output is deterministic (a HashMap here visibly scrambled time series)
      mask: Either[
        mutable.LinkedHashMap[V, mutable.BitSet],
        mutable.LinkedHashMap[V, mutable.ArrayBuffer[Range]]
      ],
      keyCol: Int,
      val keys: DataFrame[Single[N, V]],
      private val dCols: IArray[Col[?]]
  ) extends GroupBy[Single[N, V], T] {
    type Index = V

    require(keys.cols.size == 1 && keys.cols(0).isDense)

    override def columns[Exprs <: Tuple](
        f: Ref[T] ?=> Exprs
    )[Ls <: Tuple: {DataFrame.IsExprLabels[Exprs], SubNames[T]}]
        : GroupBy[Single[N, V], FilterNames[Ls, T]] =
      val strings =
        f(using DataFrame.Ref[T]()).toIArray.map(_.asInstanceOf[DataFrame.ColRef[?, ?]].name)
      val set = strings.toSet
      val dCols0 = dCols.filter(c => set(c.name))
      val keyCol0 =
        if keyCol < 0 then -1
        else
          val needle = dCols(keyCol).name
          dCols0.indexWhere(_.name == needle)
      GroupByImpl(upstream.columnsRaw(strings), mask, keyCol0, keys, dCols0)

    def agg[F <: AnyNamedTuple](
        f: (DataFrame.GRef[Single[N, V], T], DataFrame.Ref[T]) ?=> F
    )[R <: AnyNamedTuple: {IsGExprRes[F], TagsOf as ts}]: DataFrame[R] =
      val dcols = ts.names
        .lazyZip(ts.tags)
        .lazyZip(ts.shows)
        .map: (name, tag, show) =>
          Col(name, isDense = true, tag, show.asInstanceOf)
      val gexprs =
        f(using GRef[Single[N, V], T](1), Ref[T]())
          .asInstanceOf[Tuple]
          .toIArray
          .map(_.asInstanceOf[GExpr[?]])
      val dBuf = new Array[AnyRef](dcols.length)

      val foreachIdx: (Int, Int => Unit) => Unit =
        val keyData = keys.data(0).asInstanceOf[Array[V]]
        mask match
          case Left(buckets)  => (g, f) => buckets(keyData(g)).foreach(f)
          case Right(buckets) => (g, f) => buckets(keyData(g)).foreach(_.foreach(f))

      def materializeExpr[T: ClassTag](col: Col[T], gexpr: GExpr[T]): Array[T] =
        gexpr match
          case GKeys(idx) =>
            assert(idx == 0 && keys.cols(0).tag == reflect.classTag[T])
            keys.data(0).asInstanceOf[Array[T]]
          case GCount =>
            val len = keys.len
            val keyData = keys.data(0).asInstanceOf[Array[V]]
            val arr = new Array[Int](len)
            val addFreq: ExprAction = mask match
              case Left(buckets)  => i => arr(i) = buckets(keyData(i)).size
              case Right(buckets) => i => arr(i) = buckets(keyData(i)).map(_.size).sum
            var i = 0
            while i < len do
              addFreq(i)
              i += 1
            arr
          case other =>
            DataFrame.materializeAggCol(other, upstream, keys.len, foreachIdx)
      end materializeExpr

      loop(dcols): (col, i) =>
        col.tag match
          case given ClassTag[t1] =>
            val gexpr: GExpr[t1] = gexprs(i).asInstanceOf[GExpr[t1]]
            dBuf(i) = materializeExpr(col, gexpr)
      DataFrame[R](dcols, keys.len, IArray.unsafeFromArray(dBuf))
    end agg

    def get(filter: Index): Option[DataFrame[T]] =
      materialize(filter)

    def groups: Iterator[(GroupKey[Single[N, V]], DataFrame[T])] =
      val it = mask match
        case Left(buckets)  => buckets.iterator.map((k, bs) => k -> materializeDense(k, bs))
        case Right(buckets) => buckets.iterator.map((k, rs) => k -> materializeSparse(k, rs))
      it.asInstanceOf[Iterator[(GroupKey[Single[N, V]], DataFrame[T])]]

    private def materialize(key: V): Option[DataFrame[T]] =
      mask match
        case Left(buckets) =>
          buckets.get(key).map(materializeDense(key, _))
        case Right(buckets) =>
          buckets.get(key).map(materializeSparse(key, _))

    private def materializeDense(
        k: V,
        buckets: mutable.BitSet
    ): DataFrame[T] =
      val len = buckets.size
      val dBuf = IArray.newBuilder[AnyRef]
      var vArr: Array[Int] = buckets.toArray
      val data = upstream.data
      DataFrame.loop(upstream.cols) { (col, i) =>
        if i == keyCol then dBuf += SparseArr[V](IArray(len), IArray(k))
        else
          col.tag match
            case given ClassTag[u] =>
              if col.isDense then
                val arr = data(i).asInstanceOf[Array[u]]
                dBuf += vArr.map(arr(_))
              else
                val sparse = data(i).asInstanceOf[SparseArr[u]]
                dBuf += vArr.map(sparse(_))
      }
      DataFrame[T](dCols, len, dBuf.result())

    private def materializeSparse(
        k: V,
        buckets: mutable.ArrayBuffer[Range]
    ): DataFrame[T] =
      val len = buckets.map(_.size).sum
      val dBuf = IArray.newBuilder[AnyRef]
      val data = upstream.data
      DataFrame.loop(upstream.cols) { (col, i) =>
        if i == keyCol then dBuf += SparseArr[V](IArray(len), IArray(k))
        else
          col.tag match
            case given ClassTag[u] =>
              if col.isDense then
                val arr = data(i).asInstanceOf[Array[u]]
                dBuf += {
                  val col = new Array[u](len)
                  var idx = 0
                  for r <- buckets do
                    Array.copy(arr, r.start, col, idx, r.size)
                    idx += r.size
                  col
                }
              else
                val sparse = data(i).asInstanceOf[SparseArr[u]]
                dBuf += {
                  if buckets.isEmpty then SparseArr[V](IArray.empty, IArray.empty)
                  else
                    val buf = SparseArr.Builder(len)
                    for r <- buckets do buf.copyFromSparse(sparse, r.start, r.end)
                    buf.result
                }
      }
      DataFrame[T](dCols, len, dBuf.result())
  }

  /** Multi-column grouping: keys are row tuples in first-occurrence order,
    * groups are plain row-index sets over the upstream frame.
    */
  private class GroupByNImpl[A <: AnyNamedTuple, T](
      upstream: DataFrame[?],
      // keyed by the compositeKey representation, which matches GroupKey[A]
      buckets: mutable.LinkedHashMap[Any, mutable.BitSet],
      val keys: DataFrame[A]
  ) extends GroupBy[A, T]:

    private val keyArity = keys.cols.length
    private val groupsInOrder: Array[mutable.BitSet] = buckets.valuesIterator.toArray

    override def columns[Exprs <: Tuple](
        f: Ref[T] ?=> Exprs
    )[Ls <: Tuple: {DataFrame.IsExprLabels[Exprs], SubNames[T]}]
        : GroupBy[A, FilterNames[Ls, T]] =
      val strings =
        f(using DataFrame.Ref[T]()).toIArray.map(_.asInstanceOf[DataFrame.ColRef[?, ?]].name)
      GroupByNImpl(upstream.columnsRaw(strings), buckets, keys)

    def get(filter: GroupKey[A]): Option[DataFrame[T]] =
      buckets.get(filter).map(rows => upstream.selectRows(rows.toArray).asInstanceOf[DataFrame[T]])

    def groups: Iterator[(GroupKey[A], DataFrame[T])] =
      buckets.iterator.map: (key, rows) =>
        key.asInstanceOf[GroupKey[A]] ->
          upstream.selectRows(rows.toArray).asInstanceOf[DataFrame[T]]

    def agg[F <: AnyNamedTuple](
        f: (DataFrame.GRef[A, T], DataFrame.Ref[T]) ?=> F
    )[R <: AnyNamedTuple: {IsGExprRes[F], TagsOf as ts}]: DataFrame[R] =
      val dcols = ts.names
        .lazyZip(ts.tags)
        .lazyZip(ts.shows)
        .map: (name, tag, show) =>
          Col(name, isDense = true, tag, show.asInstanceOf)
      val gexprs =
        f(using GRef[A, T](keyArity), Ref[T]())
          .asInstanceOf[Tuple]
          .toIArray
          .map(_.asInstanceOf[GExpr[?]])
      val foreachIdx: (Int, Int => Unit) => Unit = (g, f) => groupsInOrder(g).foreach(f)
      val dBuf = new Array[AnyRef](dcols.length)
      loop(dcols): (col, i) =>
        col.tag match
          case given ClassTag[t1] =>
            dBuf(i) = gexprs(i).asInstanceOf[GExpr[t1]] match
              case GKeys(idx) => keys.data(idx)
              case GCount =>
                val arr = new Array[Int](keys.len)
                var g = 0
                while g < keys.len do
                  arr(g) = groupsInOrder(g).size
                  g += 1
                arr
              case other => materializeAggCol(other, upstream, keys.len, foreachIdx)
      DataFrame[R](dcols, keys.len, IArray.unsafeFromArray(dBuf))
  end GroupByNImpl

  @FunctionalInterface
  trait ExprFunc[T]:
    def apply(i: Int): T

  /** Cheapest composite key per row: the bare value for one key column
    * (no allocation beyond boxing), a small tuple for 2-3, a list beyond.
    * The representation is also what [[GroupBy.get]]/[[GroupBy.groups]]
    * expose as `GroupKey`, so multi-key lookups need no conversion.
    */
  private[ntdataframe] def compositeKey(getters: IArray[ExprFunc[Any]], i: Int): Any =
    getters.length match
      case 1 => getters(0)(i)
      case 2 => (getters(0)(i), getters(1)(i))
      case 3 => (getters(0)(i), getters(1)(i), getters(2)(i))
      case n => List.tabulate(n)(k => getters(k)(i))

  private[ntdataframe] def keyElem(key: Any, arity: Int, j: Int): Any =
    if arity == 1 then key
    else
      key match
        case l: List[?] => l(j) // the beyond-3-keys representation
        case p: Product => p.productElement(j)
        case other      => throw IllegalStateException(s"not a composite key: $other")

  @FunctionalInterface
  trait ExprAction:
    def apply(i: Int): Unit

  private[ntdataframe] def compile[T](df: DataFrame[?], expr: Expr[?, T]): ExprFunc[T] =
    expr match {
      case ColRef(name) =>
        val idx = df.cols.indexWhere(_.name == name)
        val col = df.cols(idx).asInstanceOf[Col[T]]
        col.tag match
          case given ClassTag[T] =>
            if col.isDense then
              val arr = df.data(idx).asInstanceOf[Array[T]]
              arr(_)
            else
              val sparse = df.data(idx).asInstanceOf[SparseArr[T]]
              sparse(_)
        end match
      case Splice(opt, args) =>
        opt(args.map(compile(df, _)))
      case RowExpr =>
        val getters = df.cols.map(c => compile[Any](df, ColRef[Any, Any](c.name)))
        i => Tuple.fromIArray(getters.map(_(i))).asInstanceOf[T]
      case Lit(v) =>
        val value = v.asInstanceOf[T]
        _ => value
      case Arith(op, lhs, rhs, num0) =>
        val l = compile[Any](df, lhs.asInstanceOf[Expr[?, Any]])
        val r = compile[Any](df, rhs.asInstanceOf[Expr[?, Any]])
        val num = num0.asInstanceOf[Numeric[Any]]
        val f: ExprFunc[Any] = op match
          case ArithOp.Add => i => num.plus(l(i), r(i))
          case ArithOp.Sub => i => num.minus(l(i), r(i))
          case ArithOp.Mul => i => num.times(l(i), r(i))
        f.asInstanceOf[ExprFunc[T]]
      case Cmp(op, lhs, rhs, ord0) =>
        val l = compile(df, lhs)
        val r = compile(df, rhs)
        val ord = ord0.asInstanceOf[Ordering[Any]]
        val f: ExprFunc[Boolean] = op match
          case CmpOp.Lt => i => ord.lt(l(i), r(i))
          case CmpOp.Le => i => ord.lteq(l(i), r(i))
          case CmpOp.Gt => i => ord.gt(l(i), r(i))
          case CmpOp.Ge => i => ord.gteq(l(i), r(i))
        f.asInstanceOf[ExprFunc[T]]
      case Equality(negated, lhs, rhs) =>
        val l = compile(df, lhs)
        val r = compile(df, rhs)
        val f: ExprFunc[Boolean] =
          if negated then i => l(i) != r(i) else i => l(i) == r(i)
        f.asInstanceOf[ExprFunc[T]]
      case And(lhs, rhs) =>
        val l = compile(df, lhs).asInstanceOf[ExprFunc[Boolean]]
        val r = compile(df, rhs).asInstanceOf[ExprFunc[Boolean]]
        val f: ExprFunc[Boolean] = i => l(i) && r(i)
        f.asInstanceOf[ExprFunc[T]]
      case Or(lhs, rhs) =>
        val l = compile(df, lhs).asInstanceOf[ExprFunc[Boolean]]
        val r = compile(df, rhs).asInstanceOf[ExprFunc[Boolean]]
        val f: ExprFunc[Boolean] = i => l(i) || r(i)
        f.asInstanceOf[ExprFunc[T]]
      case Not(e) =>
        val inner = compile(df, e).asInstanceOf[ExprFunc[Boolean]]
        val f: ExprFunc[Boolean] = i => !inner(i)
        f.asInstanceOf[ExprFunc[T]]
    }

  /** Monomorphic index-gather per runtime array type (the generic path pays
    * reflective element access per cell).
    */
  private[ntdataframe] def gather(src: AnyRef, indices: Array[Int]): AnyRef =
    val n = indices.length
    src match
      case a: Array[Int] =>
        val out = new Array[Int](n)
        var j = 0
        while j < n do { out(j) = a(indices(j)); j += 1 }
        out
      case a: Array[Long] =>
        val out = new Array[Long](n)
        var j = 0
        while j < n do { out(j) = a(indices(j)); j += 1 }
        out
      case a: Array[Double] =>
        val out = new Array[Double](n)
        var j = 0
        while j < n do { out(j) = a(indices(j)); j += 1 }
        out
      case a: Array[Boolean] =>
        val out = new Array[Boolean](n)
        var j = 0
        while j < n do { out(j) = a(indices(j)); j += 1 }
        out
      case a: Array[AnyRef] =>
        val out = java.lang.reflect.Array
          .newInstance(a.getClass.getComponentType, n)
          .asInstanceOf[Array[AnyRef]]
        var j = 0
        while j < n do { out(j) = a(indices(j)); j += 1 }
        out
      case other => // Float/Byte/Short/Char columns: rare, reflective fallback
        import java.lang.reflect.Array as JArray
        val out = JArray.newInstance(other.getClass.getComponentType.nn, n).asInstanceOf[AnyRef]
        var j = 0
        while j < n do
          JArray.set(out, j, JArray.get(other, indices(j)))
          j += 1
        out

  /** Batch predicate evaluation: the plan-visible boolean algebra
    * ([[Cmp]]/[[Equality]]/[[And]]/[[Or]]/[[Not]]) evaluates whole columns
    * at a time — comparisons against a dense primitive column with its
    * natural ordering run as monomorphic array kernels (no boxing, no
    * per-row dispatch); anything opaque (a [[Splice]] from `fun`/`map`)
    * falls back to the interpreted per-row path for that node only.
    */
  private[ntdataframe] def evalMask(df: DataFrame[?], expr: Expr[?, Boolean]): Array[Boolean] =
    val n = df.len

    def fallback(e: Expr[?, Boolean]): Array[Boolean] =
      val f = compile(df, e)
      val out = new Array[Boolean](n)
      var i = 0
      while i < n do
        out(i) = f(i)
        i += 1
      out

    def denseArray(name: String): AnyRef | Null =
      val idx = df.cols.indexWhere(_.name == name)
      if idx >= 0 && df.cols(idx).isDense then df.data(idx) else null

    inline def kernel[P](xs: Array[P], inline pred: P => Boolean): Array[Boolean] =
      val out = new Array[Boolean](n)
      var i = 0
      while i < n do
        out(i) = pred(xs(i))
        i += 1
      out

    expr match
      case And(l, r) =>
        val a = evalMask(df, l)
        val b = evalMask(df, r)
        var i = 0
        while i < n do
          a(i) = a(i) && b(i)
          i += 1
        a
      case Or(l, r) =>
        val a = evalMask(df, l)
        val b = evalMask(df, r)
        var i = 0
        while i < n do
          a(i) = a(i) || b(i)
          i += 1
        a
      case Not(e) =>
        val a = evalMask(df, e)
        var i = 0
        while i < n do
          a(i) = !a(i)
          i += 1
        a
      case cmp @ Cmp(op, ColRef(name), Lit(v), ord) =>
        denseArray(name) match
          case xs: Array[Int] if ord eq Ordering.Int =>
            val k = v.asInstanceOf[Int]
            op match
              case CmpOp.Lt => kernel[Int](xs, _ < k)
              case CmpOp.Le => kernel[Int](xs, _ <= k)
              case CmpOp.Gt => kernel[Int](xs, _ > k)
              case CmpOp.Ge => kernel[Int](xs, _ >= k)
          case xs: Array[Long] if ord eq Ordering.Long =>
            val k = v.asInstanceOf[Long]
            op match
              case CmpOp.Lt => kernel[Long](xs, _ < k)
              case CmpOp.Le => kernel[Long](xs, _ <= k)
              case CmpOp.Gt => kernel[Long](xs, _ > k)
              case CmpOp.Ge => kernel[Long](xs, _ >= k)
          case xs: Array[Double] if ord eq Ordering.Double.TotalOrdering =>
            val k = v.asInstanceOf[Double]
            op match
              case CmpOp.Lt => kernel[Double](xs, _ < k)
              case CmpOp.Le => kernel[Double](xs, _ <= k)
              case CmpOp.Gt => kernel[Double](xs, _ > k)
              case CmpOp.Ge => kernel[Double](xs, _ >= k)
          case _ => fallback(cmp)
      case eq @ Equality(negated, ColRef(name), Lit(v)) =>
        denseArray(name) match
          case xs: Array[Int] =>
            val k = v.asInstanceOf[Int]
            if negated then kernel[Int](xs, _ != k) else kernel[Int](xs, _ == k)
          case xs: Array[AnyRef] =>
            if negated then kernel[AnyRef](xs, _ != v) else kernel[AnyRef](xs, _ == v)
          case _ => fallback(eq)
      case other => fallback(other)
  end evalMask

  def fun[R](f: => R): Expr[Any, R] =
    Splice(_ => _ => f, IArray.empty)

  def fun[I, R](f: I => R)(arg: Expr[?, I]): Expr[Any, R] =
    val opt: (IArray[ExprFunc[?]] => ExprFunc[R]) = args =>
      val x1 = args(0).asInstanceOf[ExprFunc[I]]
      i => f(x1(i))
    Splice(opt, IArray(arg))

  def fun[I1, I2, R](f: (I1, I2) => R)(a1: Expr[?, I1], a2: Expr[?, I2]): Expr[Any, R] =
    val opt: (IArray[ExprFunc[?]] => ExprFunc[R]) = args =>
      val x1 = args(0).asInstanceOf[ExprFunc[I1]]
      val x2 = args(1).asInstanceOf[ExprFunc[I2]]
      i => f(x1(i), x2(i))
    Splice(opt, IArray(a1, a2))

  def fun[I1, I2, I3, R](
      f: (I1, I2, I3) => R
  )(a1: Expr[?, I1], a2: Expr[?, I2], a3: Expr[?, I3]): Expr[Any, R] =
    val opt: (IArray[ExprFunc[?]] => ExprFunc[R]) = args =>
      val x1 = args(0).asInstanceOf[ExprFunc[I1]]
      val x2 = args(1).asInstanceOf[ExprFunc[I2]]
      val x3 = args(2).asInstanceOf[ExprFunc[I3]]
      i => f(x1(i), x2(i), x3(i))
    Splice(opt, IArray(a1, a2, a3))

  def fun[I1, I2, I3, I4, R](
      f: (I1, I2, I3, I4) => R
  )(a1: Expr[?, I1], a2: Expr[?, I2], a3: Expr[?, I3], a4: Expr[?, I4]): Expr[Any, R] =
    val opt: (IArray[ExprFunc[?]] => ExprFunc[R]) = args =>
      val x1 = args(0).asInstanceOf[ExprFunc[I1]]
      val x2 = args(1).asInstanceOf[ExprFunc[I2]]
      val x3 = args(2).asInstanceOf[ExprFunc[I3]]
      val x4 = args(3).asInstanceOf[ExprFunc[I4]]
      i => f(x1(i), x2(i), x3(i), x4(i))
    Splice(opt, IArray(a1, a2, a3, a4))

  def fun[I1, I2, I3, I4, I5, R](
      f: (I1, I2, I3, I4, I5) => R
  )(
      a1: Expr[?, I1],
      a2: Expr[?, I2],
      a3: Expr[?, I3],
      a4: Expr[?, I4],
      a5: Expr[?, I5]
  ): Expr[Any, R] =
    val opt: (IArray[ExprFunc[?]] => ExprFunc[R]) = args =>
      val x1 = args(0).asInstanceOf[ExprFunc[I1]]
      val x2 = args(1).asInstanceOf[ExprFunc[I2]]
      val x3 = args(2).asInstanceOf[ExprFunc[I3]]
      val x4 = args(3).asInstanceOf[ExprFunc[I4]]
      val x5 = args(4).asInstanceOf[ExprFunc[I5]]
      i => f(x1(i), x2(i), x3(i), x4(i), x5(i))
    Splice(opt, IArray(a1, a2, a3, a4, a5))

  /** The whole current row as a named tuple in schema column order — the row
    * escape hatch for functions over many/all columns, e.g. a row hash:
    * `fun((r: NamedTuple.From[Row]) => hash(r.toTuple.toList))(row)`.
    */
  def row[T](using DataFrame.Ref[T]): Expr[Any, NamedTuple.From[T]] =
    RowExpr.asInstanceOf[Expr[Any, NamedTuple.From[T]]]

  /** A stateful running fold — build with [[DataFrame.scan]], attach with
    * [[DataFrame.withScan]]. Deliberately not an [[Expr]]: scans are only
    * meaningful evaluated strictly in row order.
    */
  final case class ScanExpr[B](
      init: B,
      opt: IArray[ExprFunc[?]] => (B, Int) => B,
      args: IArray[Expr[?, ?]]
  )

  /** Running column over one input column (inclusive of the current row):
    * `scan(seed)((bal: BigDecimal, v: BigDecimal) => bal + v)(col.value)`.
    */
  def scan[I, B](init: B)(step: (B, I) => B)(arg: Expr[?, I]): ScanExpr[B] =
    ScanExpr(
      init,
      args =>
        val x1 = args(0).asInstanceOf[ExprFunc[I]]
        (b, i) => step(b, x1(i)),
      IArray(arg)
    )

  /** Running column over two input columns. */
  def scan[I1, I2, B](
      init: B
  )(step: (B, I1, I2) => B)(a1: Expr[?, I1], a2: Expr[?, I2]): ScanExpr[B] =
    ScanExpr(
      init,
      args =>
        val x1 = args(0).asInstanceOf[ExprFunc[I1]]
        val x2 = args(1).asInstanceOf[ExprFunc[I2]]
        (b, i) => step(b, x1(i), x2(i)),
      IArray(a1, a2)
    )

  type StripExpr[T <: AnyNamedTuple] = InverseMapNT[T, [X] =>> Expr[?, X]]
  type StripGExpr[T <: AnyNamedTuple] = InverseMapNT[T, GExpr]
  type IsExprs[F <: AnyNamedTuple] = F match
    case NamedTuple[_, vs] => vs <:< Tuple.Map[vs, [X] =>> DataFrame.Expr[?, ?]]
  type IsGExprs[F <: AnyNamedTuple] =
    F <:< NamedTuple.Map[F, [X] =>> DataFrame.GExpr[?]]
  type GExprTags[F <: AnyNamedTuple] =
    Tuple.Map[DropNames[F], [X] =>> X match { case DataFrame.GExpr[t] => t }]
  type GExprRes[F <: AnyNamedTuple] =
    NamedTuple.Map[F, [X] =>> X match { case DataFrame.GExpr[t] => t }]
  type ExprRes[F <: AnyNamedTuple] =
    NamedTuple.Map[F, [X] =>> X match { case DataFrame.Expr[?, t] => t }]
  type ScanRes[F <: AnyNamedTuple] =
    NamedTuple.Map[F, [X] =>> X match { case DataFrame.ScanExpr[b] => b }]
  type IsScanRes[F <: AnyNamedTuple] = [T <: AnyNamedTuple] =>> T <:< ScanRes[F]
  type ColExprName[F <: ColExpr] = F match
    case ColRef[n, ?] => n
  type ColExprType[F <: ColExpr] = F match
    case ColRef[?, t] => t
  type ColName[F <: ColExpr] = [T <: String] =>> T <:< ColExprName[F]
  type ColType[F <: ColExpr] = [T] =>> T <:< ColExprType[F]
  type Key[Col <: String, T] = [K <: AnyNamedTuple] =>> K <:< FilterName[Col, T]
  type IsGExprRes[F <: AnyNamedTuple] = [T <: AnyNamedTuple] =>> T <:< GExprRes[F]
  type IsExprRes[F <: AnyNamedTuple] = [T <: AnyNamedTuple] =>> T <:< ExprRes[F]
  trait IsConcat0[T <: AnyNamedTuple, R <: AnyNamedTuple, C <: AnyNamedTuple]
  object IsConcat0:
    given [T <: AnyNamedTuple, R <: AnyNamedTuple, N <: Tuple, V <: Tuple]
      => (Tuple.Disjoint[Names[T], Names[R]] =:= true)
      => (
          N <:< Tuple.Concat[Names[T], Names[R]],
          V <:< Tuple.Concat[DropNames[T], DropNames[R]]
    ) => IsConcat0[T, R, NamedTuple[N, V]]()
  type IsConcat[T <: AnyNamedTuple, R <: AnyNamedTuple] =
    [C <: AnyNamedTuple] =>> IsConcat0[T, R, C]
  type IsGExprTags[F <: AnyNamedTuple] = [T <: Tuple] =>> T <:< GExprTags[F]
  type ExprLabels[Exprs <: Tuple] =
    Tuple.Map[Exprs, [E] =>> E match { case DataFrame.ColRef[n, ?] => n }]
  type IsExprLabels[Exprs <: Tuple] = [Ls <: Tuple] =>> Ls <:< ExprLabels[Exprs]

  final case class Ref[T]() extends Selectable:
    type Fields = Project[NamedTuple.From[T], ColRef]
    def selectDynamic(name: String): ColRef[?, ?] = ColRef(name)

  sealed trait Column[T]
  sealed trait Expr[L, T]
  sealed trait GExpr[T]

  case object GCount extends GExpr[Int]
  /** References key column `idx` of the grouping. */
  final case class GKeys[T](idx: Int = 0) extends GExpr[T]
  final case class GSum[A](name: String, num: Numeric[A]) extends GExpr[A]
  final case class GMin[A](name: String, ord: Ordering[A]) extends GExpr[A]
  final case class GMax[A](name: String, ord: Ordering[A]) extends GExpr[A]
  final case class GMean[A](name: String, frac: Fractional[A]) extends GExpr[A]
  final case class GFirst[A](name: String) extends GExpr[A]
  final case class GLast[A](name: String) extends GExpr[A]

  /** Materializes a per-group column aggregation: one output cell per group,
    * folded over that group's row indices (`foreachIdx`).
    */
  private def materializeAggCol[V: ClassTag](
      gexpr: GExpr[V],
      upstream: DataFrame[?],
      nGroups: Int,
      foreachIdx: (Int, Int => Unit) => Unit
  ): Array[V] =
    def getter(name: String): ExprFunc[V] = compile(upstream, ColRef[Any, V](name))
    def fold(name: String)(combine: (V, V) => V, finish: (V, Int) => V): Array[V] =
      val get = getter(name)
      val out = new Array[V](nGroups)
      var g = 0
      while g < nGroups do
        var acc: V = null.asInstanceOf[V]
        var n = 0
        foreachIdx(
          g,
          j =>
            val v = get(j)
            acc = if n == 0 then v else combine(acc, v)
            n += 1
        )
        require(n > 0, "aggregation over an empty group")
        out(g) = finish(acc, n)
        g += 1
      out
    gexpr match
      case GSum(name, num)    => fold(name)(num.plus, (a, _) => a)
      case GMin(name, ord)    => fold(name)(ord.min, (a, _) => a)
      case GMax(name, ord)    => fold(name)(ord.max, (a, _) => a)
      case GMean(name, frac)  => fold(name)(frac.plus, (a, n) => frac.div(a, frac.fromInt(n)))
      case GFirst(name)       => fold(name)((a, _) => a, (a, _) => a)
      case GLast(name)        => fold(name)((_, b) => b, (a, _) => a)
      case GKeys(_) | GCount =>
        throw IllegalStateException(s"not a column aggregation: $gexpr")
  end materializeAggCol

  sealed trait ColExpr extends Expr[?, ?]:
    def name: String
  final case class ColRef[L, T](name: String) extends Expr[L, T] with ColExpr

  final case class Splice[T](opt: IArray[ExprFunc[?]] => ExprFunc[T], args: IArray[Expr[?, ?]])
      extends Expr[Any, T]

  /** See [[DataFrame.row]] — compiled to a tuple of all columns in order. */
  case object RowExpr extends Expr[Any, Any]

  /** A constant. */
  final case class Lit[A](value: A) extends Expr[Any, A]

  enum CmpOp:
    case Lt, Le, Gt, Ge

  /** Reified ordering comparison — plan-visible, so predicate evaluation can
    * emit a primitive per-column kernel when the ordering is the natural one.
    */
  final case class Cmp[A](op: CmpOp, lhs: Expr[?, A], rhs: Expr[?, A], ord: Ordering[A])
      extends Expr[Any, Boolean]

  /** Reified (in)equality test. */
  final case class Equality[A](negated: Boolean, lhs: Expr[?, A], rhs: Expr[?, A])
      extends Expr[Any, Boolean]

  final case class And(lhs: Expr[?, Boolean], rhs: Expr[?, Boolean]) extends Expr[Any, Boolean]
  final case class Or(lhs: Expr[?, Boolean], rhs: Expr[?, Boolean]) extends Expr[Any, Boolean]
  final case class Not(e: Expr[?, Boolean]) extends Expr[Any, Boolean]

  private[ntdataframe] enum JoinMode:
    case Inner
    case LeftDefault(ds: IArray[AnyRef])
    case LeftOption

  enum ArithOp:
    case Add, Sub, Mul
  final case class Arith[A](op: ArithOp, lhs: Expr[?, A], rhs: Expr[?, A], num: Numeric[A])
      extends Expr[Any, A]

  private given [From <: IArray[Any], T: ClassTag]: scala.collection.BuildFrom[From, T, IArray[T]]
  with
    def fromSpecific(from: From)(it: IterableOnce[T]): IArray[T] = IArray.from(it)
    def newBuilder(from: From): scala.collection.mutable.Builder[T, IArray[T]] =
      IArray.newBuilder[T]

  type Single[N <: String, T] = NamedTuple[N *: EmptyTuple, T *: EmptyTuple]
  def column[N <: String: ValueOf, T: {ClassTag, DFShow}](
      data: Single[N, IterableOnce[T]]
  ): DataFrame[Single[N, T]] =
    val col = Col(valueOf[N], isDense = true, summon[ClassTag[T]], summon[DFShow[T]])
    val data0 = data.asInstanceOf[IterableOnce[T] *: EmptyTuple](0).iterator.toArray
    DataFrame(IArray(col), data0.length, IArray(data0))

  /** A frame from row literals: `DataFrame.of(BalanceRow(...))`. */
  def of[T: {Mirror.ProductOf, TagsOf}](rows: T*): DataFrame[T] = from(rows)

  /** The empty frame of a schema: `DataFrame.empty[LedgerEntry]`. */
  def empty[T: {Mirror.ProductOf, TagsOf}]: DataFrame[T] = from(Nil)

  def from[T: {Mirror.ProductOf as m, TagsOf as ts}](
      data: IterableOnce[T]
  ): DataFrame[T] =
    val it = data.iterator
    val cols = ts.names
      .lazyZip(ts.tags)
      .lazyZip(ts.shows)
      .map((name, tag, show) => Col(name, isDense = true, tag, show.asInstanceOf))
    val builders = cols.map(c =>
      c.tag match
        case given ClassTag[t2] =>
          Array.newBuilder[t2]
    )
    var len = 0
    while it.hasNext do
      val row = it.next()
      len += 1
      val p = row.asInstanceOf[Product]
      var i = 0
      while i < p.productArity do
        builders(i) match
          case b: ArrayBuilder[t3] => b.addOne(p.productElement(i).asInstanceOf[t3])
        i += 1
    val data0 = builders.map[AnyRef](_.result())
    DataFrame(cols, len, data0)

  def readCSV[T](
      src: IterableOnce[String]
  )(using
      ps: ParsersOf[NamedTuple.From[T]],
      ts: TagsOf[NamedTuple.From[T]]
  ): DataFrame[T] =
    readCSV[T](src, CSVFormat.default)

  def readCSV[T](
      src: IterableOnce[String],
      fmt: CSVFormat
  )(using
      ps: ParsersOf[NamedTuple.From[T]],
      ts: TagsOf[NamedTuple.From[T]]
  ): DataFrame[T] =
    readCSV[T](CSV.document(src, ts.names.toSeq, fmt))

  /** Decode the typed columns out of a structurally parsed document (see
    * [[CSV.document]]) — the path for files whose prelude/footer metadata the
    * caller also wants.
    */
  def readCSV[T](
      doc: CSVDocument
  )(using
      ps: ParsersOf[NamedTuple.From[T]],
      ts: TagsOf[NamedTuple.From[T]]
  ): DataFrame[T] =
    decodeDocument(
      doc,
      Some(ts.names),
      [T] => ps.parsers(_).asInstanceOf[DFCSVParser[T]],
      [T] => ts.shows(_).asInstanceOf[DFShow[T]],
      ts.tags
    )

  def readCSV[T](
      path: String
  )(using
      ps: ParsersOf[NamedTuple.From[T]],
      ts: TagsOf[NamedTuple.From[T]]
  ): DataFrame[T] =
    readCSV[T](path, CSVFormat.default)

  def readCSV[T](
      path: String,
      fmt: CSVFormat
  )(using
      ps: ParsersOf[NamedTuple.From[T]],
      ts: TagsOf[NamedTuple.From[T]]
  ): DataFrame[T] =
    import scala.jdk.CollectionConverters.given
    import java.nio.file.{Paths, Files}
    val s = Files.lines(Paths.get(path))
    try readCSV[T](s.iterator().asScala, fmt)
    finally s.close()

  def readAnyCSV(
      src: IterableOnce[String]
  ): DataFrame[Any] =
    readAnyCSV(src, CSVFormat.default)

  def readAnyCSV(
      src: IterableOnce[String],
      fmt: CSVFormat
  ): DataFrame[Any] =
    val all = CSV.parseAll(src, fmt)
    if all.isEmpty then return DataFrame(IArray.empty, 0, IArray.empty)
    readAnyCSV(CSV.documentAt(all, 0, fmt))

  /** All columns as strings from a structurally parsed document — the
    * exploration path for files whose schema is not yet known.
    */
  def readAnyCSV(doc: CSVDocument): DataFrame[Any] =
    decodeDocument(
      doc,
      None,
      [T] => _ => summon[DFCSVParser[String]].asInstanceOf[DFCSVParser[T]],
      [T] => _ => summon[DFShow[String]].asInstanceOf[DFShow[T]],
      _ => reflect.classTag[String]
    )

  def readAnyCSV(
      path: String
  ): DataFrame[Any] =
    import scala.jdk.CollectionConverters.given
    import java.nio.file.{Paths, Files}
    val s = Files.lines(Paths.get(path))
    try readAnyCSV(s.iterator().asScala)
    finally s.close()

  private def decodeDocument[T](
      doc: CSVDocument,
      ns: Option[IArray[String]],
      ps: [T] => Int => DFCSVParser[T],
      show: [T] => Int => DFShow[T],
      tag: Int => ClassTag[?]
  ): DataFrame[T] =
    import scala.collection.mutable

    val header = doc.header
    val colIdxs: IArray[Int] = ns match
      case Some(names) =>
        val idxLookup = header.map(_.trim).zipWithIndex.toMap
        assert(
          names.forall(idxLookup.contains),
          s"missing columns in CSV: ${names.filterNot(idxLookup.contains)}"
        )
        names.map(idxLookup(_))
      case None =>
        IArray.from(header.indices)
    val colNames = colIdxs.map(i => header(i).trim)

    var len = 0
    val dBufs = IArray.from(
      colNames.indices.map(i =>
        tag(i) match
          case given ClassTag[t4] =>
            Array.newBuilder[t4]
      )
    )

    for row <- doc.rows do
      len += 1
      require(
        row.length == header.length,
        s"Row has ${row.length} cells, expected ${header.length}: ${row.mkString("|")}"
      )
      val selectedCells = colIdxs.map(row(_))
      loop(selectedCells) { (cell, i) =>
        tag(i) match
          case given ClassTag[t5] =>
            val parser = ps[t5](i)
            val parsed = parser.parse(cell)
            dBufs(i).asInstanceOf[mutable.Builder[t5, Array[t5]]].addOne(parsed.asInstanceOf[t5])
      }

    val cBuf = IArray.newBuilder[Col[?]]
    loop(colNames)((name, i) =>
      tag(i) match
        case tag @ given ClassTag[t6] =>
          cBuf += Col(name, isDense = true, tag, show[t6](i))
    )
    val data = dBufs.map[AnyRef](_.result())
    DataFrame(cBuf.result(), len, data)
  end decodeDocument
end DataFrame

class DataFrame[T](
    private val cols: IArray[Col[?]],
    val len: Int,
    private val data: IArray[AnyRef]
):
  outerDf =>

  def columns[Exprs <: Tuple](
      f: DataFrame.Ref[T] ?=> Exprs
  )[Ls <: Tuple: {DataFrame.IsExprLabels[Exprs], SubNames[T]}]: DataFrame[FilterNames[Ls, T]] =
    val strings =
      f(using DataFrame.Ref[T]()).toIArray.map(_.asInstanceOf[DataFrame.ColRef[?, ?]].name)
    columnsRaw(strings)

  def columnsAny(names: String*): DataFrame[Any] =
    val missing = names.filterNot(n => cols.exists(_.name == n))
    require(
      missing.isEmpty,
      s"unknown column: ${missing.mkString(", ")}"
    )
    columnsRaw(IArray.from(names))

  def columnLabels: DataFrame[String] =
    // TODO: introduce series type?
    val col = Col(name = "label", isDense = true, reflect.classTag[String], summon[DFShow[String]])
    val data = cols.unsafeArray.map(_.name)
    DataFrame(IArray(col), cols.size, IArray(data))

  private def columnsRaw[U](names: IArray[String]): DataFrame[U] =
    val cBuf = IArray.newBuilder[Col[?]]
    val dBuf = IArray.newBuilder[AnyRef]
    DataFrame.loop(names): (name, _) =>
      // pre: all names are valid
      val i = cols.indexWhere(_.name == name)
      cBuf += cols(i)
      dBuf += data(i)
    DataFrame(cBuf.result(), len, dBuf.result())

  /** Rows of `other` appended below this frame's (both schemas equal) —
    * pandas/polars `concat`, Spark `union`. (NOT pandas `merge`, which is a
    * join — see [[join]]/[[leftJoin]].)
    */
  def concat[U](
      other: DataFrame[U]
  )(using NamedTuple.From[T] =:= NamedTuple.From[U]): DataFrame[T] = {
    // density (dense array vs RLE-sparse) is REPRESENTATION, not schema —
    // a lit-built sparse column concats with a dense sibling by inflating
    require(
      cols.length == other.cols.length
        && cols.corresponds(other.cols)((a, b) => a.copy(isDense = true) == b.copy(isDense = true)),
      s"concat schema mismatch:\n  left:  ${cols.mkString(" | ")}\n  right: ${other.cols.mkString(" | ")}"
    )
    val cBuf = IArray.newBuilder[Col[?]]
    val dBuf = IArray.newBuilder[AnyRef]
    DataFrame.loop(data) { (row, i) =>
      val cl = cols(i)
      val cr = other.cols(i)
      cl.tag match
        case given ClassTag[t7] =>
          def inflate(src: AnyRef, dense: Boolean, n: Int): Array[t7] =
            if dense then src.asInstanceOf[Array[t7]]
            else
              val sparse = src.asInstanceOf[SparseArr[t7]]
              val arr = new Array[t7](n)
              DataFrame.loop(sparse)((v, j) => arr(j) = v)
              arr
          if cl.isDense && cr.isDense then
            cBuf += cl
            dBuf += (row.asInstanceOf[Array[t7]] ++ other.data(i).asInstanceOf[Array[t7]])
          else if !cl.isDense && !cr.isDense then
            val sparse = row.asInstanceOf[SparseArr[t7]]
            val sparseRest = other.data(i).asInstanceOf[SparseArr[t7]]
            cBuf += cl
            dBuf += SparseArr(
              sparse.untils ++ sparseRest.untils.map(_ + len),
              sparse.values ++ sparseRest.values
            )
          else
            cBuf += cl.copy(isDense = true)
            dBuf += (inflate(row, cl.isDense, len) ++ inflate(other.data(i), cr.isDense, other.len))
    }
    DataFrame(cBuf.result(), len + other.len, dBuf.result())
  }

  /** Exactly these columns, in this order — projection, rename, and
    * derivation in one verb: plain `col` references reuse storage zero-copy
    * under the entry's label, computed expressions materialize, e.g.
    * `df.select((kind = col.kind, month = col.date.map(YearMonth.from)))`.
    */
  def select[F <: AnyNamedTuple](
      f: DataFrame.Ref[T] ?=> F
  )[R <: AnyNamedTuple: {IsExprRes[F], TagsOf as ts}]: DataFrame[R] =
    val exprs =
      f(using DataFrame.Ref[T]())
        .asInstanceOf[Tuple]
        .toIArray
        .map(_.asInstanceOf[DataFrame.Expr[?, ?]])
    val names = ts.names
    val cBuf = IArray.newBuilder[Col[?]]
    val dBuf = IArray.newBuilder[AnyRef]
    val dfShows = ts.shows
    def showOf[A](i: Int): DFShow[A] = dfShows(i).asInstanceOf[DFShow[A]]
    DataFrame.loop(ts.tags):
      case (tag @ given ClassTag[t13], i) =>
        exprs(i) match
          case DataFrame.ColRef(name) =>
            val idx = cols.indexWhere(_.name == name)
            cBuf += cols(idx).copy(name = names(i))
            dBuf += data(idx)
          case e =>
            val f0 = DataFrame.compile(this, e).asInstanceOf[ExprFunc[t13]]
            cBuf += Col[t13](names(i), isDense = true, tag, showOf[t13](i))
            dBuf += {
              val arr = new Array[t13](len)
              var j = 0
              while j < len do
                arr(j) = f0(j)
                j += 1
              arr
            }
    DataFrame(cBuf.result(), len, dBuf.result())
  end select

  /** Whole-frame aggregation, returning the values directly (not a frame):
    * `val totals = df.aggregate((total = sum(col.value), n = count))`.
    * Column aggregations require at least one row, like grouped `agg`.
    */
  def aggregate[F <: AnyNamedTuple](
      f: DataFrame.Ref[T] ?=> F
  ): DataFrame.GExprRes[F] =
    val gexprs =
      f(using DataFrame.Ref[T]())
        .asInstanceOf[Tuple]
        .toIArray
        .map(_.asInstanceOf[DataFrame.GExpr[?]])
    val foreachIdx: (Int, Int => Unit) => Unit = (_, g) =>
      var i = 0
      while i < len do
        g(i)
        i += 1
    val out = gexprs.map[Any]:
      case DataFrame.GCount => len
      case DataFrame.GKeys(_) =>
        throw IllegalArgumentException("group.key needs a grouping — use groupBy(...).agg")
      case other =>
        DataFrame
          .materializeAggCol[Any](
            other.asInstanceOf[DataFrame.GExpr[Any]],
            this,
            1,
            foreachIdx
          )(using reflect.ClassTag.Any)(0)
    Tuple.fromIArray(out).asInstanceOf[DataFrame.GExprRes[F]]
  end aggregate

  /** All rows materialised — the `Seq.from(df.materialiseRows)` shorthand. */
  def toVector(using Mirror.ProductOf[T]): Vector[T] = Vector.from(materialiseRows)

  /** One expression's values, no row materialisation:
    * `df.values(col.kind)`, `df.values(row.map(render))`. (Not a `toVector`
    * overload — overload resolution would break `col` given-injection.)
    *
    * A bare column ref is O(1) on a dense column — the backing array wrapped
    * as an immutable `ArraySeq` view — and a single inflating pass on a
    * sparse one; other expressions evaluate per row.
    */
  def values[A](expr: DataFrame.Ref[T] ?=> DataFrame.Expr[?, A]): IndexedSeq[A] =
    expr(using DataFrame.Ref[T]()) match
      case DataFrame.ColRef(name) =>
        val idx = cols.indexWhere(_.name == name)
        val col = cols(idx).asInstanceOf[Col[A]]
        col.tag match
          case given ClassTag[A] =>
            if col.isDense then
              val arr = data(idx).asInstanceOf[Array[A]]
              if arr.length == len then scala.collection.immutable.ArraySeq.unsafeWrapArray(arr)
              else scala.collection.immutable.ArraySeq.unsafeWrapArray(arr.take(len))
            else
              val sparse = data(idx).asInstanceOf[SparseArr[A]]
              val arr = new Array[A](len)
              DataFrame.loop(sparse)((v, i) => arr(i) = v)
              scala.collection.immutable.ArraySeq.unsafeWrapArray(arr)
        end match
      case e =>
        val getter = DataFrame.compile(this, e)
        Vector.tabulate(len)(getter(_))

  /** Iterate the rows: `for b <- balances do report(b)`. */
  def foreach(f: T => Unit)(using Mirror.ProductOf[T]): Unit = materialiseRows.foreach(f)

  /** The first `n` rows (fewer when the frame is shorter). */
  def head(n: Int): DataFrame[T] = selectRows(Array.range(0, n.min(len).max(0)))

  /** The last `n` rows (fewer when the frame is shorter). */
  def tail(n: Int): DataFrame[T] = selectRows(Array.range((len - n).max(0), len))

  /** The first row, when any. */
  def headOption(using Mirror.ProductOf[T]): Option[T] = materialiseRows.nextOption()

  /** The last row, when any — the latest entry of a sorted frame. */
  def lastOption(using Mirror.ProductOf[T]): Option[T] =
    if len == 0 then None else Some(rowBuilder(len - 1))

  /** The rows in reverse order — latest-first traversal of a sorted frame:
    * `for m <- monthAgg.reverse do …`.
    */
  def reverse: DataFrame[T] =
    selectRows(Array.tabulate(len)(i => len - 1 - i))

  /** The frame as CSV text (header + rows), written with the [[DFCSVWriter]]
    * duals of the read parsers so `readCSV` round-trips it. Cells are quoted
    * only when needed (standard `""` escaping).
    */
  def writeCSV(using ws: WritersOf[NamedTuple.From[T]]): String =
    writeCSV(CSVFormat.default)

  def writeCSV(fmt: CSVFormat)(using ws: WritersOf[NamedTuple.From[T]]): String =
    val writers = ws.writers
    val getters = cols.map(c => DataFrame.compile[Any](this, DataFrame.ColRef(c.name)))
    val sb = StringBuilder()
    sb ++= CSV.encodeLine(cols.map(_.name), fmt) += '\n'
    var i = 0
    while i < len do
      var j = 0
      while j < cols.length do
        if j > 0 then sb += fmt.separator
        val cell = writers(j).asInstanceOf[DFCSVWriter[Any]].write(getters(j)(i))
        sb ++= CSV.encodeCell(cell, fmt)
        j += 1
      sb += '\n'
      i += 1
    sb.result()

  /** Write the frame to a CSV file (UTF-8). */
  def writeCSV(path: String)(using WritersOf[NamedTuple.From[T]]): Unit =
    import java.nio.file.{Paths, Files}
    Files.writeString(Paths.get(path), writeCSV)
    ()

  /** This frame widened with computed columns (polars `with_columns`,
    * Spark `withColumn`): `df.withColumns((month = col.date.map(YearMonth.from)))`.
    * A plain [[DataFrame.lit]] constant is stored RLE-sparse (one cell for
    * the whole column) instead of materialising `len` copies.
    */
  def withColumns[F <: AnyNamedTuple](
      f: DataFrame.Ref[T] ?=> F
  )[
      R <: AnyNamedTuple: {IsExprRes[F], TagsOf as ts},
      C <: AnyNamedTuple: IsConcat[NamedTuple.From[T], R]
  ]: DataFrame[C] =
    val ref = new DataFrame.Ref[T]
    val exprs =
      f(using ref)
        .asInstanceOf[Tuple]
        .toIArray
        .map(_.asInstanceOf[DataFrame.Expr[?, ?]])
    val names = ts.names
    val cBuf = IArray.newBuilder[Col[?]] ++= cols
    val dBuf = IArray.newBuilder[AnyRef] ++= data
    val dfShows = ts.shows
    def showOf[T](i: Int): DFShow[T] = dfShows(i).asInstanceOf[DFShow[T]]
    DataFrame.loop(ts.tags):
      case (tag @ given ClassTag[t9], i) =>
        exprs(i) match
          case DataFrame.Lit(v) =>
            cBuf += Col[t9](names(i), isDense = false, tag, showOf[t9](i))
            dBuf += SparseArr[t9](IArray(len), IArray(v.asInstanceOf[t9]))
          case e0 =>
            val idxToValue = DataFrame.compile(this, e0).asInstanceOf[ExprFunc[t9]]
            cBuf += Col[t9](names(i), isDense = true, tag, showOf[t9](i))
            dBuf += {
              val arr = new Array[t9](len)
              var j = 0
              while j < len do
                arr(j) = idxToValue(j)
                j += 1
              arr
            }
    DataFrame(cBuf.result(), len, dBuf.result())
  end withColumns

  /** Running columns: each entry is a [[DataFrame.scan]] fold evaluated
    * strictly in row order, inclusive of the current row — running balances,
    * prefix sums, occurrence counters. Sort first to fix the order (suffix
    * sums are a descending sort away), e.g.
    * `df.withScan((balance = scan(seed)((b: BigDecimal, v: BigDecimal) => b + v)(col.value)))`.
    */
  def withScan[F <: AnyNamedTuple](
      f: DataFrame.Ref[T] ?=> F
  )[
      R <: AnyNamedTuple: {IsScanRes[F], TagsOf as ts},
      C <: AnyNamedTuple: IsConcat[NamedTuple.From[T], R]
  ]: DataFrame[C] =
    val scans =
      f(using DataFrame.Ref[T]())
        .asInstanceOf[Tuple]
        .toIArray
        .map(_.asInstanceOf[DataFrame.ScanExpr[?]])
    val names = ts.names
    val cBuf = IArray.newBuilder[Col[?]] ++= cols
    val dBuf = IArray.newBuilder[AnyRef] ++= data
    val dfShows = ts.shows
    def showOf[A](i: Int): DFShow[A] = dfShows(i).asInstanceOf[DFShow[A]]
    DataFrame.loop(ts.tags):
      case (tag @ given ClassTag[t11], i) =>
        val sc = scans(i).asInstanceOf[DataFrame.ScanExpr[t11]]
        val step = sc.opt(sc.args.map(DataFrame.compile(this, _)))
        cBuf += Col[t11](names(i), isDense = true, tag, showOf[t11](i))
        dBuf += {
          val arr = new Array[t11](len)
          var acc = sc.init
          var j = 0
          while j < len do
            acc = step(acc, j)
            arr(j) = acc
            j += 1
          arr
        }
    DataFrame(cBuf.result(), len, dBuf.result())
  end withScan

  /** [[withScan]] partitioned by a key column — SQL's `OVER (PARTITION BY
    * key)`: each scan folds independently per key value, in row order, with
    * no group/split/merge dance, e.g. per-account running balances on one
    * date-sorted ledger:
    * `df.withScanBy(col.kind, (balance = cumSum(col.value)))`.
    */
  def withScanBy[KF <: DataFrame.ColExpr, F <: AnyNamedTuple](
      key: DataFrame.Ref[T] ?=> KF,
      f: DataFrame.Ref[T] ?=> F
  )[
      R <: AnyNamedTuple: {IsScanRes[F], TagsOf as ts},
      C <: AnyNamedTuple: IsConcat[NamedTuple.From[T], R]
  ]: DataFrame[C] =
    val ref = DataFrame.Ref[T]()
    val keyGetter = DataFrame.compile[Any](this, DataFrame.ColRef(key(using ref).name))
    val scans =
      f(using ref)
        .asInstanceOf[Tuple]
        .toIArray
        .map(_.asInstanceOf[DataFrame.ScanExpr[?]])
    val names = ts.names
    val cBuf = IArray.newBuilder[Col[?]] ++= cols
    val dBuf = IArray.newBuilder[AnyRef] ++= data
    val dfShows = ts.shows
    def showOf[A](i: Int): DFShow[A] = dfShows(i).asInstanceOf[DFShow[A]]
    DataFrame.loop(ts.tags):
      case (tag @ given ClassTag[t13], i) =>
        val sc = scans(i).asInstanceOf[DataFrame.ScanExpr[t13]]
        val step = sc.opt(sc.args.map(DataFrame.compile(this, _)))
        cBuf += Col[t13](names(i), isDense = true, tag, showOf[t13](i))
        dBuf += {
          val arr = new Array[t13](len)
          val accs = mutable.HashMap.empty[Any, t13]
          var j = 0
          while j < len do
            val k = keyGetter(j)
            val acc = step(accs.getOrElse(k, sc.init), j)
            accs(k) = acc
            arr(j) = acc
            j += 1
          arr
        }
    DataFrame(cBuf.result(), len, dBuf.result())
  end withScanBy

  /** One row-level expression producing a named tuple, splatted into that
    * many new columns — for parses that yield several fields at once, e.g.
    * `df.withUnpacked(fun((d: String) => (category = ..., merchant = ...))(col.description))`.
    */
  def withUnpacked[R <: AnyNamedTuple](
      f: DataFrame.Ref[T] ?=> DataFrame.Expr[?, R]
  )[C <: AnyNamedTuple: IsConcat[NamedTuple.From[T], R]](using ts: TagsOf[R]): DataFrame[C] =
    val expr = f(using DataFrame.Ref[T]()).asInstanceOf[DataFrame.Expr[?, Product]]
    val func = DataFrame.compile(this, expr)
    val rows = new Array[Product](len)
    var j = 0
    while j < len do
      rows(j) = func(j)
      j += 1
    val names = ts.names
    val cBuf = IArray.newBuilder[Col[?]] ++= cols
    val dBuf = IArray.newBuilder[AnyRef] ++= data
    val dfShows = ts.shows
    def showOf[A](i: Int): DFShow[A] = dfShows(i).asInstanceOf[DFShow[A]]
    DataFrame.loop(ts.tags):
      case (tag @ given ClassTag[t12], i) =>
        cBuf += Col[t12](names(i), isDense = true, tag, showOf[t12](i))
        dBuf += {
          val arr = new Array[t12](len)
          var k = 0
          while k < len do
            arr(k) = rows(k).productElement(i).asInstanceOf[t12]
            k += 1
          arr
        }
    DataFrame(cBuf.result(), len, dBuf.result())
  end withUnpacked

  // NOTE the sort family deliberately has no `descending: Boolean` parameter:
  // same-parameter-count overloads break Ref given-injection for the col
  // shorthand, and a default arg on a def receiver crashes dotc 3.8 — the
  // descending variants are their own verb, `sortDesc`.

  /** Stable ascending sort, e.g. `df.sort(col.date)`. */
  def sort[F <: DataFrame.ColExpr](
      f: DataFrame.Ref[T] ?=> F
  )[
      Col <: String: {DataFrame.ColName[F], SubName[T]},
      V: {DataFrame.ColType[F], Ordering as ord}
  ]: DataFrame[T] =
    sortRaw(IArray(f(using DataFrame.Ref[T]()).name), IArray(ord), descending = false)

  /** Stable lexicographic sort on a two-column key, e.g.
    * `df.sort(col.year, col.month)`.
    */
  def sort[F1 <: DataFrame.ColExpr, F2 <: DataFrame.ColExpr](
      f1: DataFrame.Ref[T] ?=> F1,
      f2: DataFrame.Ref[T] ?=> F2
  )[
      L1 <: String: {DataFrame.ColName[F1], SubName[T]},
      V1: {DataFrame.ColType[F1], Ordering as ord1},
      L2 <: String: {DataFrame.ColName[F2], SubName[T]},
      V2: {DataFrame.ColType[F2], Ordering as ord2}
  ]: DataFrame[T] =
    val ref = DataFrame.Ref[T]()
    sortRaw(IArray(f1(using ref).name, f2(using ref).name), IArray(ord1, ord2), false)

  /** Stable lexicographic sort on a three-column key. */
  def sort[F1 <: DataFrame.ColExpr, F2 <: DataFrame.ColExpr, F3 <: DataFrame.ColExpr](
      f1: DataFrame.Ref[T] ?=> F1,
      f2: DataFrame.Ref[T] ?=> F2,
      f3: DataFrame.Ref[T] ?=> F3
  )[
      L1 <: String: {DataFrame.ColName[F1], SubName[T]},
      V1: {DataFrame.ColType[F1], Ordering as ord1},
      L2 <: String: {DataFrame.ColName[F2], SubName[T]},
      V2: {DataFrame.ColType[F2], Ordering as ord2},
      L3 <: String: {DataFrame.ColName[F3], SubName[T]},
      V3: {DataFrame.ColType[F3], Ordering as ord3}
  ]: DataFrame[T] =
    val ref = DataFrame.Ref[T]()
    sortRaw(
      IArray(f1(using ref).name, f2(using ref).name, f3(using ref).name),
      IArray(ord1, ord2, ord3),
      false
    )

  /** Stable descending sort — `df.sortDesc(col.date)` replaces the old
    * `sort(col.date, descending = true)`.
    */
  def sortDesc[F <: DataFrame.ColExpr](
      f: DataFrame.Ref[T] ?=> F
  )[
      Col <: String: {DataFrame.ColName[F], SubName[T]},
      V: {DataFrame.ColType[F], Ordering as ord}
  ]: DataFrame[T] =
    sortRaw(IArray(f(using DataFrame.Ref[T]()).name), IArray(ord), descending = true)

  /** Stable descending lexicographic sort on a two-column key. */
  def sortDesc[F1 <: DataFrame.ColExpr, F2 <: DataFrame.ColExpr](
      f1: DataFrame.Ref[T] ?=> F1,
      f2: DataFrame.Ref[T] ?=> F2
  )[
      L1 <: String: {DataFrame.ColName[F1], SubName[T]},
      V1: {DataFrame.ColType[F1], Ordering as ord1},
      L2 <: String: {DataFrame.ColName[F2], SubName[T]},
      V2: {DataFrame.ColType[F2], Ordering as ord2}
  ]: DataFrame[T] =
    val ref = DataFrame.Ref[T]()
    sortRaw(IArray(f1(using ref).name, f2(using ref).name), IArray(ord1, ord2), true)

  /** Stable descending lexicographic sort on a three-column key. */
  def sortDesc[F1 <: DataFrame.ColExpr, F2 <: DataFrame.ColExpr, F3 <: DataFrame.ColExpr](
      f1: DataFrame.Ref[T] ?=> F1,
      f2: DataFrame.Ref[T] ?=> F2,
      f3: DataFrame.Ref[T] ?=> F3
  )[
      L1 <: String: {DataFrame.ColName[F1], SubName[T]},
      V1: {DataFrame.ColType[F1], Ordering as ord1},
      L2 <: String: {DataFrame.ColName[F2], SubName[T]},
      V2: {DataFrame.ColType[F2], Ordering as ord2},
      L3 <: String: {DataFrame.ColName[F3], SubName[T]},
      V3: {DataFrame.ColType[F3], Ordering as ord3}
  ]: DataFrame[T] =
    val ref = DataFrame.Ref[T]()
    sortRaw(
      IArray(f1(using ref).name, f2(using ref).name, f3(using ref).name),
      IArray(ord1, ord2, ord3),
      true
    )

  private def sortRaw(
      names: IArray[String],
      ords: IArray[Ordering[?]],
      descending: Boolean
  ): DataFrame[T] =
    val getters = names.map(n => DataFrame.compile[Any](this, DataFrame.ColRef(n)))
    val cmp = new java.util.Comparator[Integer]:
      def compare(a: Integer, b: Integer): Int =
        var r = 0
        var k = 0
        while r == 0 && k < getters.length do
          r = ords(k).asInstanceOf[Ordering[Any]].compare(getters(k)(a.intValue), getters(k)(b.intValue))
          k += 1
        if descending then -r else r
    // boxed indices: Arrays.sort on objects is the stable sort
    val indices = Array.tabulate(len)(java.lang.Integer.valueOf)
    java.util.Arrays.sort(indices, cmp)
    selectRows(indices.map(_.intValue))
  end sortRaw

  /** Rows whose values satisfy the predicate, e.g.
    * `df.filter(col.date.map(range.contains))`. Plan-visible predicates
    * (comparison/logic operators) evaluate as column kernels via `evalMask`.
    */
  def filter(f: DataFrame.Ref[T] ?=> DataFrame.Expr[?, Boolean]): DataFrame[T] =
    val mask = DataFrame.evalMask(this, f(using DataFrame.Ref[T]()))
    val idxs = ArrayBuilder.ofInt()
    var i = 0
    while i < len do
      if mask(i) then idxs += i
      i += 1
    selectRows(idxs.result())

  /** Both sides of a predicate in one pass:
    * `val (balances, txs) = df.partition(col.kind.map(isBalance))`.
    */
  def partition(
      f: DataFrame.Ref[T] ?=> DataFrame.Expr[?, Boolean]
  ): (matches: DataFrame[T], rest: DataFrame[T]) =
    val mask = DataFrame.evalMask(this, f(using DataFrame.Ref[T]()))
    val yes = ArrayBuilder.ofInt()
    val no = ArrayBuilder.ofInt()
    var i = 0
    while i < len do
      (if mask(i) then yes else no) += i
      i += 1
    (matches = selectRows(yes.result()), rest = selectRows(no.result()))

  /** Assert a row-level invariant: the frame unchanged when every row
    * satisfies the predicate, otherwise throws naming the first failing
    * row's rendered cells — replaces asserts smuggled into value functions:
    * `df.requireRows("debit xor credit")((col.debit === "") || (col.credit === ""))`.
    */
  def requireRows(label: String)(
      f: DataFrame.Ref[T] ?=> DataFrame.Expr[?, Boolean]
  ): DataFrame[T] =
    val mask = DataFrame.evalMask(this, f(using DataFrame.Ref[T]()))
    var i = 0
    while i < len do
      if !mask(i) then
        val cells = rowStrings(i, i + 1).headOption.fold("")(_.mkString("[", ", ", "]"))
        throw IllegalStateException(s"requireRows '$label' failed at row $i: $cells")
      i += 1
    this

  /** A new frame of the given row indices, in order; all columns densify.
    * Dense columns gather through monomorphic per-array-type loops — the
    * generic `ClassTag` path went through reflective element access, and
    * this copy is the materializer under filter/sort/groupBy/joins.
    */
  private def selectRows(indices: Array[Int]): DataFrame[T] =
    val n = indices.length
    val dBuf = IArray.newBuilder[AnyRef]
    DataFrame.loop(cols) { (col, i) =>
      col.tag match
        case given ClassTag[c] =>
          if col.isDense then dBuf += DataFrame.gather(data(i), indices)
          else
            // todo: keep sparse?
            val sparse = data(i).asInstanceOf[SparseArr[c]]
            val newArr = Array.ofDim[c](n)
            var j = 0
            while j < n do
              newArr(j) = sparse(indices(j))
              j += 1
            dBuf += newArr
    }
    DataFrame(cols.map(_.copy(isDense = true)), n, dBuf.result())

  /** Rows deduplicated on a key column, keeping first occurrences in order. */
  def distinctOn[F <: DataFrame.ColExpr](
      f: DataFrame.Ref[T] ?=> F
  )[Col <: String: {DataFrame.ColName[F], SubName[T]}]: DataFrame[T] =
    distinctRaw(IArray(f(using DataFrame.Ref[T]()).name))

  /** Rows deduplicated on a two-column key, keeping first occurrences in order. */
  def distinctOn[F1 <: DataFrame.ColExpr, F2 <: DataFrame.ColExpr](
      f1: DataFrame.Ref[T] ?=> F1,
      f2: DataFrame.Ref[T] ?=> F2
  )[
      L1 <: String: {DataFrame.ColName[F1], SubName[T]},
      L2 <: String: {DataFrame.ColName[F2], SubName[T]}
  ]: DataFrame[T] =
    val ref = DataFrame.Ref[T]()
    distinctRaw(IArray(f1(using ref).name, f2(using ref).name))

  /** Rows deduplicated on a three-column key, keeping first occurrences in order. */
  def distinctOn[F1 <: DataFrame.ColExpr, F2 <: DataFrame.ColExpr, F3 <: DataFrame.ColExpr](
      f1: DataFrame.Ref[T] ?=> F1,
      f2: DataFrame.Ref[T] ?=> F2,
      f3: DataFrame.Ref[T] ?=> F3
  )[
      L1 <: String: {DataFrame.ColName[F1], SubName[T]},
      L2 <: String: {DataFrame.ColName[F2], SubName[T]},
      L3 <: String: {DataFrame.ColName[F3], SubName[T]}
  ]: DataFrame[T] =
    val ref = DataFrame.Ref[T]()
    distinctRaw(IArray(f1(using ref).name, f2(using ref).name, f3(using ref).name))

  /** Rows deduplicated on all columns, keeping first occurrences in order. */
  def distinct: DataFrame[T] = distinctRaw(columnNames)

  private def distinctRaw(names: IArray[String]): DataFrame[T] =
    val getters = names.map(n => DataFrame.compile[Any](this, DataFrame.ColRef(n)))
    val seen = mutable.HashSet.empty[Any]
    val idxs = ArrayBuilder.ofInt()
    var i = 0
    while i < len do
      if seen.add(DataFrame.compositeKey(getters, i)) then idxs += i
      i += 1
    selectRows(idxs.result())

  /** The same frame with one column renamed, zero-copy, e.g.
    * `df.rename(col.`Booking Date`, "date")`.
    */
  def rename[F <: DataFrame.ColExpr, N2 <: String & Singleton](
      f: DataFrame.Ref[T] ?=> F,
      to: N2
  )[N1 <: String: {DataFrame.ColName[F], SubName[T]}]: DataFrame[RenameCol[T, N1, N2]] =
    val from = f(using DataFrame.Ref[T]()).name
    require(
      from == to || !cols.exists(_.name == to),
      s"column already exists: $to"
    )
    val i = cols.indexWhere(_.name == from)
    val cBuf = IArray.newBuilder[Col[?]]
    DataFrame.loop(cols): (c, j) =>
      cBuf += (if j == i then c.copy(name = to) else c)
    DataFrame(cBuf.result(), len, data)

  /** Inner join on a shared key column, e.g. `df.join(other, col.id)`: rows
    * pair up where key values match; the right side must be unique on the
    * key. The right frame's columns (minus the key) are appended to the left
    * schema — their names must not clash with the left's.
    */
  /** Cartesian product (Spark `crossJoin`, polars `join(how="cross")`):
    * every row of this frame paired with every row of `other`, left-major
    * (for each left row, all right rows in order). With a distinct-values
    * axis frame on the right, this is per-group axis completion:
    * `kinds.crossJoin(months).leftJoinDefault(aggs, col.kind, col.month, defaults)`.
    */
  def crossJoin[U](
      other: DataFrame[U]
  )(using
    Tuple.Disjoint[Names[NamedTuple.From[T]], Names[NamedTuple.From[U]]] =:= true
  ): DataFrame[NamedTuple.Concat[NamedTuple.From[T], NamedTuple.From[U]]] =
    val n = len * other.len
    val leftIdx = new Array[Int](n)
    val rightIdx = new Array[Int](n)
    var k = 0
    var i = 0
    while i < len do
      var j = 0
      while j < other.len do
        leftIdx(k) = i
        rightIdx(k) = j
        k += 1
        j += 1
      i += 1
    val cBuf = IArray.newBuilder[Col[?]]
    val dBuf = IArray.newBuilder[AnyRef]
    def emit(src: DataFrame[?], idxs: Array[Int]): Unit =
      var ci = 0
      while ci < src.cols.length do
        val c = src.cols(ci)
        c.tag match
          case given ClassTag[c2] =>
            val get = DataFrame.compile(src, DataFrame.ColRef[Any, c2](c.name))
            val arr = new Array[c2](n)
            var r = 0
            while r < n do
              arr(r) = get(idxs(r))
              r += 1
            cBuf += c.copy(isDense = true)
            dBuf += arr
        ci += 1
    emit(this, leftIdx)
    emit(other, rightIdx)
    DataFrame(cBuf.result(), n, dBuf.result())
  end crossJoin

  def join[U, F <: DataFrame.ColExpr](
      other: DataFrame[U],
      on: DataFrame.Ref[T] ?=> F
  )[K <: String: {DataFrame.ColName[F], SubName[T], SubName[U]}](using
      Tuple.Disjoint[
        Names[NamedTuple.From[T]],
        DropName[Names[NamedTuple.From[U]], K]
      ] =:= true
  ): DataFrame[JoinResult[T, U, K]] =
    joinRaw(other, IArray(on(using DataFrame.Ref[T]()).name), DataFrame.JoinMode.Inner)

  /** Inner join on a two-column composite key, e.g.
    * `df.join(other, col.id, col.date)`.
    */
  def join[U, F1 <: DataFrame.ColExpr, F2 <: DataFrame.ColExpr](
      other: DataFrame[U],
      on1: DataFrame.Ref[T] ?=> F1,
      on2: DataFrame.Ref[T] ?=> F2
  )[
      K1 <: String: {DataFrame.ColName[F1], SubName[T], SubName[U]},
      K2 <: String: {DataFrame.ColName[F2], SubName[T], SubName[U]}
  ](using
      Tuple.Disjoint[
        Names[NamedTuple.From[T]],
        DropName[DropName[Names[NamedTuple.From[U]], K1], K2]
      ] =:= true
  ): DataFrame[JoinResult2[T, U, K1, K2]] =
    val ref = DataFrame.Ref[T]()
    joinRaw(other, IArray(on1(using ref).name, on2(using ref).name), DataFrame.JoinMode.Inner)

  /** Inner join on a three-column composite key. */
  def join[U, F1 <: DataFrame.ColExpr, F2 <: DataFrame.ColExpr, F3 <: DataFrame.ColExpr](
      other: DataFrame[U],
      on1: DataFrame.Ref[T] ?=> F1,
      on2: DataFrame.Ref[T] ?=> F2,
      on3: DataFrame.Ref[T] ?=> F3
  )[
      K1 <: String: {DataFrame.ColName[F1], SubName[T], SubName[U]},
      K2 <: String: {DataFrame.ColName[F2], SubName[T], SubName[U]},
      K3 <: String: {DataFrame.ColName[F3], SubName[T], SubName[U]}
  ](using
      Tuple.Disjoint[
        Names[NamedTuple.From[T]],
        DropName[DropName[DropName[Names[NamedTuple.From[U]], K1], K2], K3]
      ] =:= true
  ): DataFrame[JoinResult3[T, U, K1, K2, K3]] =
    val ref = DataFrame.Ref[T]()
    joinRaw(
      other,
      IArray(on1(using ref).name, on2(using ref).name, on3(using ref).name),
      DataFrame.JoinMode.Inner
    )

  /** Left join: like [[join]] but unmatched left rows are kept, with the
    * appended right columns filled from `defaults` — a named tuple of exactly
    * the right frame's non-key columns, e.g.
    * `df.leftJoinDefault(cats, col.id)((category = Unknown))`.
    */
  def leftJoinDefault[U, F <: DataFrame.ColExpr, D <: AnyNamedTuple](
      other: DataFrame[U],
      on: DataFrame.Ref[T] ?=> F,
      defaults: D
  )[K <: String: {DataFrame.ColName[F], SubName[T], SubName[U]}](using
    D <:< JoinCols[U, K],
    Tuple.Disjoint[
      Names[NamedTuple.From[T]],
      DropName[Names[NamedTuple.From[U]], K]
    ] =:= true
  ): DataFrame[JoinResult[T, U, K]] =
    val ds = defaults.asInstanceOf[Tuple].toIArray
    joinRaw(other, IArray(on(using DataFrame.Ref[T]()).name), DataFrame.JoinMode.LeftDefault(ds))

  /** Left join on a two-column composite key — see [[leftJoinDefault]], e.g.
    * `df.leftJoinDefault(cats, col.id, col.date, (category = Unknown))`.
    */
  def leftJoinDefault[U, F1 <: DataFrame.ColExpr, F2 <: DataFrame.ColExpr, D <: AnyNamedTuple](
      other: DataFrame[U],
      on1: DataFrame.Ref[T] ?=> F1,
      on2: DataFrame.Ref[T] ?=> F2,
      defaults: D
  )[
      K1 <: String: {DataFrame.ColName[F1], SubName[T], SubName[U]},
      K2 <: String: {DataFrame.ColName[F2], SubName[T], SubName[U]}
  ](using
    D <:< JoinCols2[U, K1, K2],
    Tuple.Disjoint[
      Names[NamedTuple.From[T]],
      DropName[DropName[Names[NamedTuple.From[U]], K1], K2]
    ] =:= true
  ): DataFrame[JoinResult2[T, U, K1, K2]] =
    val ref = DataFrame.Ref[T]()
    val ds = defaults.asInstanceOf[Tuple].toIArray
    joinRaw(other, IArray(on1(using ref).name, on2(using ref).name), DataFrame.JoinMode.LeftDefault(ds))

  /** Left join on a three-column composite key — see [[leftJoinDefault]]. */
  def leftJoinDefault[
      U,
      F1 <: DataFrame.ColExpr,
      F2 <: DataFrame.ColExpr,
      F3 <: DataFrame.ColExpr,
      D <: AnyNamedTuple
  ](
      other: DataFrame[U],
      on1: DataFrame.Ref[T] ?=> F1,
      on2: DataFrame.Ref[T] ?=> F2,
      on3: DataFrame.Ref[T] ?=> F3,
      defaults: D
  )[
      K1 <: String: {DataFrame.ColName[F1], SubName[T], SubName[U]},
      K2 <: String: {DataFrame.ColName[F2], SubName[T], SubName[U]},
      K3 <: String: {DataFrame.ColName[F3], SubName[T], SubName[U]}
  ](using
    D <:< JoinCols3[U, K1, K2, K3],
    Tuple.Disjoint[
      Names[NamedTuple.From[T]],
      DropName[DropName[DropName[Names[NamedTuple.From[U]], K1], K2], K3]
    ] =:= true
  ): DataFrame[JoinResult3[T, U, K1, K2, K3]] =
    val ref = DataFrame.Ref[T]()
    val ds = defaults.asInstanceOf[Tuple].toIArray
    joinRaw(
      other,
      IArray(on1(using ref).name, on2(using ref).name, on3(using ref).name),
      DataFrame.JoinMode.LeftDefault(ds)
    )

  /** Left join keeping every left row, the right side's non-key columns
    * wrapped in `Option` (`None` where no match) — coalesce downstream with
    * `col.x.orElse(col.y)`/`col.x.getOrElse(col.z)` instead of inventing
    * sentinel defaults: `df.leftJoin(cats, col.id)`.
    */
  def leftJoin[U, F <: DataFrame.ColExpr](
      other: DataFrame[U],
      on: DataFrame.Ref[T] ?=> F
  )[K <: String: {DataFrame.ColName[F], SubName[T], SubName[U]}](using
    Tuple.Disjoint[
      Names[NamedTuple.From[T]],
      DropName[Names[NamedTuple.From[U]], K]
    ] =:= true
  ): DataFrame[OptJoinResult[T, U, K]] =
    joinRaw(other, IArray(on(using DataFrame.Ref[T]()).name), DataFrame.JoinMode.LeftOption)

  /** Left join on a two-column composite key — see [[leftJoin]]. */
  def leftJoin[U, F1 <: DataFrame.ColExpr, F2 <: DataFrame.ColExpr](
      other: DataFrame[U],
      on1: DataFrame.Ref[T] ?=> F1,
      on2: DataFrame.Ref[T] ?=> F2
  )[
      K1 <: String: {DataFrame.ColName[F1], SubName[T], SubName[U]},
      K2 <: String: {DataFrame.ColName[F2], SubName[T], SubName[U]}
  ](using
    Tuple.Disjoint[
      Names[NamedTuple.From[T]],
      DropName[DropName[Names[NamedTuple.From[U]], K1], K2]
    ] =:= true
  ): DataFrame[OptJoinResult2[T, U, K1, K2]] =
    val ref = DataFrame.Ref[T]()
    joinRaw(other, IArray(on1(using ref).name, on2(using ref).name), DataFrame.JoinMode.LeftOption)

  /** Left join on a three-column composite key — see [[leftJoin]]. */
  def leftJoin[
      U,
      F1 <: DataFrame.ColExpr,
      F2 <: DataFrame.ColExpr,
      F3 <: DataFrame.ColExpr
  ](
      other: DataFrame[U],
      on1: DataFrame.Ref[T] ?=> F1,
      on2: DataFrame.Ref[T] ?=> F2,
      on3: DataFrame.Ref[T] ?=> F3
  )[
      K1 <: String: {DataFrame.ColName[F1], SubName[T], SubName[U]},
      K2 <: String: {DataFrame.ColName[F2], SubName[T], SubName[U]},
      K3 <: String: {DataFrame.ColName[F3], SubName[T], SubName[U]}
  ](using
    Tuple.Disjoint[
      Names[NamedTuple.From[T]],
      DropName[DropName[DropName[Names[NamedTuple.From[U]], K1], K2], K3]
    ] =:= true
  ): DataFrame[OptJoinResult3[T, U, K1, K2, K3]] =
    val ref = DataFrame.Ref[T]()
    joinRaw(
      other,
      IArray(on1(using ref).name, on2(using ref).name, on3(using ref).name),
      DataFrame.JoinMode.LeftOption
    )

  private def joinRaw[R](
      other: DataFrame[?],
      keyNames: IArray[String],
      mode: DataFrame.JoinMode
  ): DataFrame[R] =
    val keySet = keyNames.toSet
    val rightKey = keyNames.map(n => DataFrame.compile[Any](other, DataFrame.ColRef(n)))
    val rightIdx = mutable.HashMap.empty[Any, Int]
    var j = 0
    while j < other.len do
      val k = DataFrame.compositeKey(rightKey, j)
      require(
        rightIdx.put(k, j).isEmpty,
        s"join right side is not unique on '${keyNames.mkString(", ")}': $k"
      )
      j += 1
    val leftKey = keyNames.map(n => DataFrame.compile[Any](this, DataFrame.ColRef(n)))
    val leftIdxs = ArrayBuilder.ofInt()
    val rightIdxs = ArrayBuilder.ofInt()
    var i = 0
    while i < len do
      rightIdx.get(DataFrame.compositeKey(leftKey, i)) match
        case Some(r) =>
          leftIdxs += i
          rightIdxs += r
        case None =>
          if mode != DataFrame.JoinMode.Inner then
            leftIdxs += i
            rightIdxs += -1
      i += 1
    val left = selectRows(leftIdxs.result())
    val rIdx = rightIdxs.result()
    val n = rIdx.length
    val cBuf = IArray.newBuilder[Col[?]] ++= left.cols
    val dBuf = IArray.newBuilder[AnyRef] ++= left.data
    var ci = 0
    var di = 0 // index into defaults, aligned with the non-key right columns
    while ci < other.cols.length do
      val c = other.cols(ci)
      if !keySet(c.name) then
        c.tag match
          case given ClassTag[c2] =>
            val get = DataFrame.compile(other, DataFrame.ColRef[Any, c2](c.name))
            mode match
              case DataFrame.JoinMode.LeftOption =>
                val arr = new Array[Option[c2]](n)
                var r = 0
                while r < n do
                  arr(r) = if rIdx(r) >= 0 then Some(get(rIdx(r))) else None
                  r += 1
                val optTag = reflect.ClassTag[Option[c2]](classOf[Option[?]])
                cBuf += Col[Option[c2]](
                  c.name,
                  isDense = true,
                  optTag,
                  DFShow.optionShow(using c.dfShow.asInstanceOf[DFShow[c2]])
                )
                dBuf += arr
              case _ =>
                val default: c2 = mode match
                  case DataFrame.JoinMode.LeftDefault(ds) => ds(di).asInstanceOf[c2]
                  case _                                  => null.asInstanceOf[c2]
                val arr = new Array[c2](n)
                var r = 0
                while r < n do
                  arr(r) = if rIdx(r) >= 0 then get(rIdx(r)) else default
                  r += 1
                cBuf += c.copy(isDense = true)
                dBuf += arr
        di += 1
      ci += 1
    DataFrame(cBuf.result(), n, dBuf.result())
  end joinRaw

  def groupBy[F <: DataFrame.ColExpr](
      f: DataFrame.Ref[T] ?=> F
  )[
      Col <: String: {DataFrame.ColName[F], SubName[T]},
      K <: AnyNamedTuple: DataFrame.Key[Col, T]
  ]: DataFrame.GroupBy[K, T] =
    import scala.collection.mutable
    val ref = f(using DataFrame.Ref[T]())
    val name = ref.name
    val dataIdx = cols.indexWhere(_.name == name)
    val col = cols(dataIdx)

    def packCollsSparse[N <: String, K: ClassTag](
        buckets: mutable.LinkedHashMap[K, mutable.ArrayBuffer[Range]]
    ): DataFrame.GroupBy[Single[N, K], T] =
      val dCols =
        val cBuf = IArray.newBuilder[DataFrame.Col[?]]
        DataFrame.loop(cols) { (col, i) =>
          cBuf += (if i == dataIdx then col.copy(isDense = false) else col)
        }
        cBuf.result()
      val keysData = buckets.keysIterator.toArray
      val keys =
        DataFrame[Single[N, K]](
          IArray(col.copy(isDense = true)),
          keysData.length,
          IArray(keysData)
        )
      DataFrame.GroupByImpl(outerDf, Right(buckets), dataIdx, keys, dCols)
    end packCollsSparse

    def packColls[N <: String, K: ClassTag](
        buckets: mutable.LinkedHashMap[K, mutable.BitSet]
    ): DataFrame.GroupBy[Single[N, K], T] =
      val dcols =
        val cBuf = IArray.newBuilder[DataFrame.Col[?]]
        DataFrame.loop(cols) { (col, i) =>
          cBuf += (if i == dataIdx then col.copy(isDense = false)
                   else if col.isDense then col
                   else col.copy(isDense = true))
        }
        cBuf.result()
      val keysData = buckets.keysIterator.toArray
      val keys =
        DataFrame[Single[N, K]](
          IArray(col.copy(isDense = true)),
          keysData.length,
          IArray(keysData)
        )
      DataFrame.GroupByImpl(outerDf, Left(buckets), dataIdx, keys, dcols)
    end packColls

    type Name = Tuple.Head[Names[K]] & String
    type Target = DataFrame.GroupBy[K, T]

    col.tag match
      case given ClassTag[t0] =>
        val res: DataFrame.GroupBy[Single[Name, t0], T] =
          if col.isDense then
            val arr = data(dataIdx).asInstanceOf[IArray[t0]]
            val buckets = mutable.LinkedHashMap.empty[t0, mutable.BitSet]
            DataFrame.loop(arr)((elem, i) =>
              buckets.getOrElseUpdate(elem, mutable.BitSet.empty).add(i)
            )
            packColls[Name, t0](buckets)
          else
            val sparse = data(dataIdx).asInstanceOf[SparseArr[t0]]
            val buckets = mutable.LinkedHashMap.empty[t0, mutable.ArrayBuffer[Range]]
            DataFrame.loopRanges(sparse): (cell, from, limit) =>
              buckets.getOrElseUpdate(cell, mutable.ArrayBuffer.empty).addOne(from until limit)
            packCollsSparse[Name, t0](buckets)
          end if
        res.asInstanceOf[Target]
    end match
  end groupBy

  /** Group by two columns at once, e.g. `df.groupBy(col.month, col.category)`.
    * Groups keep first-occurrence order; `keys` is a frame of the distinct key
    * combinations.
    */
  def groupBy[F1 <: DataFrame.ColExpr, F2 <: DataFrame.ColExpr](
      f1: DataFrame.Ref[T] ?=> F1,
      f2: DataFrame.Ref[T] ?=> F2
  )[
      L1 <: String: {DataFrame.ColName[F1], SubName[T]},
      L2 <: String: {DataFrame.ColName[F2], SubName[T]}
  ]: DataFrame.GroupBy[FilterNames[(L1, L2), T], T] =
    val ref = DataFrame.Ref[T]()
    groupByRaw(IArray(f1(using ref).name, f2(using ref).name))

  /** Group by three columns at once. */
  def groupBy[F1 <: DataFrame.ColExpr, F2 <: DataFrame.ColExpr, F3 <: DataFrame.ColExpr](
      f1: DataFrame.Ref[T] ?=> F1,
      f2: DataFrame.Ref[T] ?=> F2,
      f3: DataFrame.Ref[T] ?=> F3
  )[
      L1 <: String: {DataFrame.ColName[F1], SubName[T]},
      L2 <: String: {DataFrame.ColName[F2], SubName[T]},
      L3 <: String: {DataFrame.ColName[F3], SubName[T]}
  ]: DataFrame.GroupBy[FilterNames[(L1, L2, L3), T], T] =
    val ref = DataFrame.Ref[T]()
    groupByRaw(IArray(f1(using ref).name, f2(using ref).name, f3(using ref).name))

  private def groupByRaw[K <: AnyNamedTuple](names: IArray[String]): DataFrame.GroupBy[K, T] =
    import scala.collection.mutable
    val getters = names.map(n => DataFrame.compile[Any](this, DataFrame.ColRef(n)))
    val buckets = mutable.LinkedHashMap.empty[Any, mutable.BitSet]
    var i = 0
    while i < len do
      val key = DataFrame.compositeKey(getters, i)
      buckets.getOrElseUpdate(key, mutable.BitSet.empty).add(i)
      i += 1
    val nGroups = buckets.size
    val keyRows = buckets.keysIterator.toArray
    val kCols = IArray.newBuilder[Col[?]]
    val kBuf = IArray.newBuilder[AnyRef]
    DataFrame.loop(names) { (name, j) =>
      val col = cols(cols.indexWhere(_.name == name))
      kCols += col.copy(isDense = true)
      col.tag match
        case given ClassTag[k] =>
          val arr = Array.ofDim[k](nGroups)
          var g = 0
          while g < nGroups do
            arr(g) = DataFrame.keyElem(keyRows(g), names.length, j).asInstanceOf[k]
            g += 1
          kBuf += arr
    }
    val keysDf = DataFrame[K](kCols.result(), nGroups, kBuf.result())
    DataFrame.GroupByNImpl(outerDf, buckets, keysDf)
  end groupByRaw

  /** The same frame nominally retyped to a schema-equivalent row type,
    * zero-copy — rebadge an ops-built named-tuple frame as its case-class
    * row, e.g. `frame.as[NetWorthRow]`.
    */
  def as[U](using NamedTuple.From[T] =:= NamedTuple.From[U]): DataFrame[U] =
    this.asInstanceOf[DataFrame[U]]

  /** Column metadata, for in-package consumers ([[DataFramePlot]]). */
  private[ntdataframe] def colsMeta: IArray[Col[?]] = cols

  /** Typed plotting: `df.plot.line(x = col.month, y = col.total, series =
    * col.category)` builds a Vega-Lite spec ([[VegaChart]]) from column refs —
    * see [[DataFramePlot]] for marks and options.
    */
  def plot: DataFramePlot[T] = DataFramePlot(this, "", -1, -1, 8)

  /** Column names in order — the read seam for external table renderers. */
  def columnNames: IArray[String] = cols.map(_.name)

  /** Runtime class names of the column element types, aligned with
    * [[columnNames]].
    */
  def columnTypeNames: IArray[String] = cols.map(_.tag.runtimeClass.getSimpleName)

  /** Rendered cell strings for rows `[from, until)` (clamped to bounds), one
    * array per row in column order — powers [[DataFrame.showDF]] and lets
    * external renderers page through a frame without touching its storage.
    */
  def rowStrings(from: Int, until: Int): IndexedSeq[IArray[String]] =
    (math.max(from, 0) until math.min(until, len)).map { i =>
      cols
        .zip(data)
        .map: (col, cdata) =>
          col.tag match
            case given ClassTag[t10] =>
              given DFShow[t10] = col.dfShow
              if col.isDense then
                val arr = cdata.asInstanceOf[Array[t10]]
                arr(i)
                  .ensuring(_ != null, s"de null at $i, ${col.name}, show: ${col.dfShow}")
                  .show
              else
                val sparse = cdata.asInstanceOf[SparseArr[t10]]
                sparse(i)
                  .ensuring(_ != null, s"sp null at $i, ${col.name}")
                  .show
    }

  def debugColumns: Seq[String] =
    cols.zipWithIndex
      .map((c, i) =>
        s"[name:=${c.name}, isDense:=${c.isDense}, tag:=${c.tag}, data:=${data.lift(i)}]"
      )

  def show(n: Int = 10): String = DataFrame.showDF(this, n)

  private def rowBuilder(using m: Mirror.ProductOf[T]): Int => T =
    val colGetters = cols.map(c => DataFrame.compile[Any](this, DataFrame.ColRef(c.name)))
    class arrProduct(arr: IArray[Any]) extends Product:
      def productArity: Int = arr.length
      def productElement(i: Int): Any = arr(i)
      def canEqual(that: Any): Boolean = false

    i => m.fromProduct(arrProduct(colGetters.map(_(i))))

  def materialiseRows(using Mirror.ProductOf[T]): Iterator[T] =
    val build = rowBuilder
    Iterator.tabulate(len)(build)

end DataFrame
