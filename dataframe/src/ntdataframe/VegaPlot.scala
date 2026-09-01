package ntdataframe

import scala.collection.mutable

import DataFrame.{Col, ColExpr, ColName, Ref}
import TupleUtils.SubName

/** A finished Vega-Lite specification (JSON text, data inlined). Produced by
  * [[DataFrame.plot]]; construct directly to pass a handcrafted spec through
  * to a display layer.
  */
final case class VegaChart(spec: String)

/** Typed plotting bridge: column refs in, Vega-Lite spec out.
  *
  * {{{
  * df.plot.line(x = col.month, y = col.total, series = col.category)
  * df.plot.titled("Spending").sized(700, 300).bar(col.month, col.total, col.category)
  * }}}
  *
  * Encoding types come from the column element types: numbers are
  * quantitative, `java.time` values temporal, everything else nominal (via its
  * `DFShow`). Options ([[titled]], [[sized]], [[maxSeries]]) are set before
  * the mark call. Charts default to at most 8 series — beyond that, the
  * smallest series (by summed |y|) fold into an "Other" series rather than
  * cycling colors; scatter plots with more than ~3 series are better faceted
  * than folded.
  */
final class DataFramePlot[T] private[ntdataframe] (
    df: DataFrame[T],
    title: String,
    width: Int,
    height: Int,
    seriesLimit: Int,
    animateOver: Option[String] = None,
    animateFps: Int = 20
):
  import VegaPlot.*

  /** The chart title. */
  def titled(t: String): DataFramePlot[T] =
    DataFramePlot(df, t, width, height, seriesLimit, animateOver, animateFps)

  /** Explicit plot size in pixels (defaults 640x320). */
  def sized(w: Int, h: Int): DataFramePlot[T] =
    DataFramePlot(df, title, w, h, seriesLimit, animateOver, animateFps)

  /** Loop the chart over a precomputed column: rows for EVERY value of
    * `over` ship once, the spec filters on a param, and the display layer
    * steps the param at `fps` (a `usermeta.animate` marker) — a permanent
    * animation with zero recomputation. Quantitative axes are pinned to the
    * whole column's extent so frames don't re-scale. The no-fps overload
    * runs at 20fps (a `fps` DEFAULT would crash dotc 3.8 on def receivers).
    */
  def animate[F <: ColExpr](
      over: Ref[T] ?=> F
  )[L <: String: {ColName[F], SubName[T]}]: DataFramePlot[T] =
    DataFramePlot(df, title, width, height, seriesLimit, Some(name(over)), animateFps)

  def animate[F <: ColExpr](
      over: Ref[T] ?=> F,
      fps: Int
  )[L <: String: {ColName[F], SubName[T]}]: DataFramePlot[T] =
    DataFramePlot(df, title, width, height, seriesLimit, Some(name(over)), fps.max(1).min(60))

  /** Series kept before folding the rest into "Other" (default 8, the size of
    * a categorical palette assigned in fixed order).
    */
  def maxSeries(n: Int): DataFramePlot[T] =
    require(n >= 2, s"maxSeries must be at least 2, got $n")
    DataFramePlot(df, title, width, height, n, animateOver, animateFps)

  def line[F1 <: ColExpr, F2 <: ColExpr](
      x: Ref[T] ?=> F1,
      y: Ref[T] ?=> F2
  )[
      L1 <: String: {ColName[F1], SubName[T]},
      L2 <: String: {ColName[F2], SubName[T]}
  ]: VegaChart = build("line", names(x, y), None)

  def line[F1 <: ColExpr, F2 <: ColExpr, F3 <: ColExpr](
      x: Ref[T] ?=> F1,
      y: Ref[T] ?=> F2,
      series: Ref[T] ?=> F3
  )[
      L1 <: String: {ColName[F1], SubName[T]},
      L2 <: String: {ColName[F2], SubName[T]},
      L3 <: String: {ColName[F3], SubName[T]}
  ]: VegaChart = build("line", names(x, y), Some(name(series)))

  /** Bars; with `series`, stacked bars. */
  def bar[F1 <: ColExpr, F2 <: ColExpr](
      x: Ref[T] ?=> F1,
      y: Ref[T] ?=> F2
  )[
      L1 <: String: {ColName[F1], SubName[T]},
      L2 <: String: {ColName[F2], SubName[T]}
  ]: VegaChart = build("bar", names(x, y), None)

  def bar[F1 <: ColExpr, F2 <: ColExpr, F3 <: ColExpr](
      x: Ref[T] ?=> F1,
      y: Ref[T] ?=> F2,
      series: Ref[T] ?=> F3
  )[
      L1 <: String: {ColName[F1], SubName[T]},
      L2 <: String: {ColName[F2], SubName[T]},
      L3 <: String: {ColName[F3], SubName[T]}
  ]: VegaChart = build("bar", names(x, y), Some(name(series)))

  /** Areas; with `series`, a stacked area chart. */
  def area[F1 <: ColExpr, F2 <: ColExpr](
      x: Ref[T] ?=> F1,
      y: Ref[T] ?=> F2
  )[
      L1 <: String: {ColName[F1], SubName[T]},
      L2 <: String: {ColName[F2], SubName[T]}
  ]: VegaChart = build("area", names(x, y), None)

  def area[F1 <: ColExpr, F2 <: ColExpr, F3 <: ColExpr](
      x: Ref[T] ?=> F1,
      y: Ref[T] ?=> F2,
      series: Ref[T] ?=> F3
  )[
      L1 <: String: {ColName[F1], SubName[T]},
      L2 <: String: {ColName[F2], SubName[T]},
      L3 <: String: {ColName[F3], SubName[T]}
  ]: VegaChart = build("area", names(x, y), Some(name(series)))

  /** Scatter plot. */
  def point[F1 <: ColExpr, F2 <: ColExpr](
      x: Ref[T] ?=> F1,
      y: Ref[T] ?=> F2
  )[
      L1 <: String: {ColName[F1], SubName[T]},
      L2 <: String: {ColName[F2], SubName[T]}
  ]: VegaChart = build("point", names(x, y), None)

  def point[F1 <: ColExpr, F2 <: ColExpr, F3 <: ColExpr](
      x: Ref[T] ?=> F1,
      y: Ref[T] ?=> F2,
      series: Ref[T] ?=> F3
  )[
      L1 <: String: {ColName[F1], SubName[T]},
      L2 <: String: {ColName[F2], SubName[T]},
      L3 <: String: {ColName[F3], SubName[T]}
  ]: VegaChart = build("point", names(x, y), Some(name(series)))

  private def name(f: Ref[T] ?=> ColExpr): String = f(using Ref[T]()).name
  private def names(f1: Ref[T] ?=> ColExpr, f2: Ref[T] ?=> ColExpr): (String, String) =
    (name(f1), name(f2))

  private def field(colName: String): Field =
    val i = df.colsMeta.indexWhere(_.name == colName)
    require(i >= 0, s"unknown column: $colName")
    Field(df.colsMeta(i), DataFrame.compile[Any](df, DataFrame.ColRef(colName)))

  private def build(mark: String, xy: (String, String), seriesName: Option[String]): VegaChart =
    val (xName, yName) = xy
    val xf = field(xName)
    val yf = field(yName)
    val sf = seriesName.map(field)
    val af = animateOver.map(field)

    // pin quantitative axes to the WHOLE column's extent when animating —
    // per-frame filtering must not re-scale the axes every step
    def extent(f: Field): Option[(Double, Double)] =
      Option.when(af.isDefined && f.kind == FieldKind.Quantitative && df.len > 0) {
        var lo = Double.MaxValue
        var hi = Double.MinValue
        var k = 0
        while k < df.len do
          val v = f.numValue(k)
          if v < lo then lo = v
          if v > hi then hi = v
          k += 1
        val pad = (hi - lo).abs * 0.05
        (lo - pad, hi + pad)
      }

    // Fold beyond seriesLimit into "Other": keep the largest series by summed
    // |y| (colors are assigned in fixed order, never cycled past the palette).
    val folded: Option[FoldPlan] = sf.flatMap { s =>
      if yf.kind != FieldKind.Quantitative then None
      else
        val totals = mutable.LinkedHashMap.empty[String, Double]
        var i = 0
        while i < df.len do
          val label = s.showValue(i)
          totals(label) = totals.getOrElse(label, 0d) + math.abs(yf.numValue(i))
          i += 1
        if totals.size <= seriesLimit then None
        else
          val keep = totals.toVector.sortBy(-_._2).take(seriesLimit - 1).map(_._1).toSet
          Some(FoldPlan(keep))
    }

    val values = Vector.newBuilder[Json]
    // (series label, x-json) -> summed y for the folded remainder
    val otherRows = mutable.LinkedHashMap.empty[String, Double]
    var i = 0
    while i < df.len do
      val seriesLabel = sf.map(_.showValue(i))
      val foldThis = folded.exists(f => !f.keep(seriesLabel.get))
      if foldThis then
        val xJson = xf.jsonValue(i).render
        otherRows(xJson) = otherRows.getOrElse(xJson, 0d) + yf.numValue(i)
      else
        val base = Vector(xName -> xf.jsonValue(i), yName -> yf.jsonValue(i))
        val withSeries = sf match
          case Some(s) => base :+ (s.col.name -> Json.Str(seriesLabel.get))
          case None    => base
        val withAnim = af match
          case Some(a) if a.col.name != xName && a.col.name != yName =>
            withSeries :+ (a.col.name -> a.jsonValue(i))
          case _ => withSeries
        values += Json.Obj(withAnim)
      i += 1
    for (xJson, ySum) <- otherRows do
      values += Json.Obj(
        Vector(xName -> Json.Raw(xJson), yName -> Json.num(ySum), sf.get.col.name -> Json.Str(OtherLabel))
      )

    // Deterministic entity -> color-slot mapping: sorted labels, Other last.
    val colorDomain = sf.map { s =>
      val labels = mutable.LinkedHashSet.empty[String]
      var j = 0
      while j < df.len do
        labels += s.showValue(j)
        j += 1
      folded match
        case Some(f) => labels.toVector.filter(f.keep).sorted :+ OtherLabel
        case None    => labels.toVector.sorted
    }

    val xEnc = encoding(xName, xf, axis = true, domain = extent(xf))
    val yEnc = encoding(yName, yf, axis = true, domain = extent(yf))
    val colorEnc = sf.zip(colorDomain).map { (s, domain) =>
      Json.Obj(
        Vector(
          "field" -> Json.Str(s.col.name),
          "type" -> Json.Str("nominal"),
          "scale" -> Json.Obj(Vector("domain" -> Json.Arr(domain.map(Json.Str(_)))))
        )
      )
    }
    val tooltip = Json.Arr(
      Vector(encoding(xName, xf, axis = false), encoding(yName, yf, axis = false))
        ++ sf.map(s =>
          Json.Obj(Vector("field" -> Json.Str(s.col.name), "type" -> Json.Str("nominal")))
        )
    )

    val markJson = mark match
      case "line" =>
        Json.Obj(
          Vector(
            "type" -> Json.Str("line"),
            "strokeWidth" -> Json.num(2),
            "point" -> Json.Obj(Vector("filled" -> Json.Bool(true), "size" -> Json.num(40)))
          )
        )
      case "area" =>
        Json.Obj(
          Vector(
            "type" -> Json.Str("area"),
            "opacity" -> Json.num(0.85),
            "line" -> Json.Obj(Vector("strokeWidth" -> Json.num(2)))
          )
        )
      case "point" =>
        Json.Obj(
          Vector("type" -> Json.Str("point"), "filled" -> Json.Bool(true), "size" -> Json.num(64))
        )
      case other => Json.Obj(Vector("type" -> Json.Str(other)))

    val fields = Vector.newBuilder[(String, Json)]
    fields += "$schema" -> Json.Str("https://vega.github.io/schema/vega-lite/v5.json")
    if title.nonEmpty then fields += "title" -> Json.Str(title)
    fields += "width" -> Json.num(if width > 0 then width else 640)
    fields += "height" -> Json.num(if height > 0 then height else 320)
    fields += "data" -> Json.Obj(Vector("values" -> Json.Arr(values.result())))
    af.foreach { a =>
      // ordered distinct values of the animated column, as JSON literals
      val distinct = mutable.LinkedHashSet.empty[String]
      var k = 0
      while k < df.len do
        distinct += a.jsonValue(k).render
        k += 1
      val vals = distinct.toVector
      fields += "transform" -> Json.Arr(
        Vector(Json.Obj(Vector("filter" -> Json.Str(s"datum['${a.col.name}'] == animate_value"))))
      )
      fields += "params" -> Json.Arr(
        Vector(
          Json.Obj(
            Vector("name" -> Json.Str("animate_value"), "value" -> Json.Raw(vals.headOption.getOrElse("null")))
          )
        )
      )
      fields += "usermeta" -> Json.Obj(
        Vector(
          "animate" -> Json.Obj(
            Vector(
              "param" -> Json.Str("animate_value"),
              "fps" -> Json.num(animateFps),
              "values" -> Json.Arr(vals.map(Json.Raw(_)))
            )
          )
        )
      )
    }
    fields += "mark" -> markJson
    fields += "encoding" -> Json.Obj(
      Vector("x" -> xEnc, "y" -> yEnc)
        ++ colorEnc.map("color" -> _)
        :+ ("tooltip" -> tooltip)
    )
    VegaChart(Json.Obj(fields.result()).render)
  end build

  private def encoding(
      colName: String,
      f: Field,
      axis: Boolean,
      domain: Option[(Double, Double)] = None
  ): Json =
    val fields = Vector.newBuilder[(String, Json)]
    fields += "field" -> Json.Str(colName)
    fields += "type" -> Json.Str(f.kind.vegaType)
    domain.foreach((lo, hi) =>
      fields += "scale" -> Json.Obj(
        Vector("domain" -> Json.Arr(Vector(Json.num(lo), Json.num(hi))))
      )
    )
    f.temporalFormat.foreach(fmt => fields += "format" -> Json.Str(fmt))
    if axis then
      f.temporalFormat.foreach(fmt =>
        fields += "axis" -> Json.Obj(Vector("format" -> Json.Str(fmt)))
      )
      // nominal x keeps the frame's row order rather than re-sorting labels
      if f.kind == FieldKind.Nominal then fields += "sort" -> Json.Raw("null")
    Json.Obj(fields.result())
end DataFramePlot

private[ntdataframe] object VegaPlot:

  val OtherLabel = "Other"

  final case class FoldPlan(keep: Set[String])

  enum FieldKind(val vegaType: String):
    case Quantitative extends FieldKind("quantitative")
    case Temporal extends FieldKind("temporal")
    case Nominal extends FieldKind("nominal")

  final case class Field(col: Col[?], get: DataFrame.ExprFunc[Any]):
    val kind: FieldKind =
      val cls = col.tag.runtimeClass
      if cls == classOf[Int] || cls == classOf[Long] || cls == classOf[Double]
        || cls == classOf[Float] || cls == classOf[Short] || cls == classOf[Byte]
        || classOf[java.lang.Number].isAssignableFrom(cls)
      then FieldKind.Quantitative
      else if classOf[java.time.temporal.TemporalAccessor].isAssignableFrom(cls) then
        FieldKind.Temporal
      else FieldKind.Nominal

    /** d3 time format for axis/tooltip labels, where the precision is known. */
    def temporalFormat: Option[String] =
      val cls = col.tag.runtimeClass
      if cls == classOf[java.time.YearMonth] then Some("%b %Y")
      else if cls == classOf[java.time.LocalDate] then Some("%d %b %Y")
      else None

    def showValue(i: Int): String =
      col.dfShow.asInstanceOf[DFShow[Any]].show(get(i))

    def numValue(i: Int): Double = get(i) match
      case n: java.lang.Number => n.doubleValue
      case other               => throw IllegalStateException(s"not numeric: $other")

    def jsonValue(i: Int): Json = kind match
      case FieldKind.Quantitative =>
        get(i) match
          case d: java.lang.Double if d.isNaN || d.isInfinite => Json.Raw("null")
          case f: java.lang.Float if f.isNaN || f.isInfinite  => Json.Raw("null")
          case n                                              => Json.Num(n.toString)
      case FieldKind.Temporal => Json.Str(get(i).toString)
      case FieldKind.Nominal  => Json.Str(showValue(i))
  end Field

  /** A minimal JSON tree — just enough to assemble specs without a
    * dependency; [[Json.Num]] carries a pre-rendered literal.
    */
  enum Json:
    case Str(v: String)
    case Num(v: String)
    case Bool(v: Boolean)
    /** Pre-rendered JSON, spliced verbatim. */
    case Raw(v: String)
    case Arr(items: Vector[Json])
    case Obj(fields: Vector[(String, Json)])

    def render: String =
      val sb = StringBuilder()
      renderTo(sb)
      sb.result()

    private def renderTo(sb: StringBuilder): Unit = this match
      case Str(v)  => Json.escapeTo(sb, v)
      case Num(v)  => sb ++= v
      case Bool(v) => sb ++= v.toString
      case Raw(v)  => sb ++= v
      case Arr(items) =>
        sb += '['
        var first = true
        for it <- items do
          if !first then sb += ','
          first = false
          it.renderTo(sb)
        sb += ']'
      case Obj(fields) =>
        sb += '{'
        var first = true
        for (k, v) <- fields do
          if !first then sb += ','
          first = false
          Json.escapeTo(sb, k)
          sb += ':'
          v.renderTo(sb)
        sb += '}'

  object Json:
    def num(d: Double): Json =
      if d == math.floor(d) && !d.isInfinite && math.abs(d) < 1e15 then Num(d.toLong.toString)
      else Num(d.toString)

    private def escapeTo(sb: StringBuilder, s: String): Unit =
      sb += '"'
      var i = 0
      while i < s.length do
        s.charAt(i) match
          case '"'  => sb ++= "\\\""
          case '\\' => sb ++= "\\\\"
          case '\n' => sb ++= "\\n"
          case '\r' => sb ++= "\\r"
          case '\t' => sb ++= "\\t"
          case c if c < 0x20 => sb ++= f"\\u${c.toInt}%04x"
          case c    => sb += c
        i += 1
      sb += '"'
end VegaPlot
