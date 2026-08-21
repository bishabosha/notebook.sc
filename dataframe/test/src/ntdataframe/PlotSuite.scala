package ntdataframe

import java.time.YearMonth

import ntdataframe.DataFrame.col

/** The `df.plot` -> Vega-Lite bridge: encoding types from column types,
  * series color domains, folding past the palette size.
  */
class PlotSuite extends munit.FunSuite:
  import TupleUtils.{given scala.deriving.Mirror}

  case class Row(month: YearMonth, category: String, total: BigDecimal)

  def ym(s: String): YearMonth = YearMonth.parse(s)

  val rows = List(
    Row(ym("2024-01"), "food", BigDecimal("-120.50")),
    Row(ym("2024-01"), "rent", BigDecimal("-900")),
    Row(ym("2024-02"), "food", BigDecimal("-98.20")),
    Row(ym("2024-02"), "rent", BigDecimal("-900"))
  )

  def frame: DataFrame[Row] = DataFrame.from(rows)

  test("line spec: temporal x, quantitative y, inline data"):
    val VegaChart(spec) = frame.plot.line(x = col.month, y = col.total)
    assert(spec.contains(""""$schema":"https://vega.github.io/schema/vega-lite/v5.json""""))
    assert(spec.contains(""""x":{"field":"month","type":"temporal""""))
    assert(spec.contains(""""y":{"field":"total","type":"quantitative""""))
    assert(spec.contains(""""month":"2024-01""""))
    assert(spec.contains(""""total":-120.50"""))
    assert(spec.contains(""""type":"line""""))
    assert(spec.contains(""""tooltip""""))

  test("series overload adds a color encoding with a sorted domain"):
    val VegaChart(spec) = frame.plot.bar(x = col.month, y = col.total, series = col.category)
    assert(spec.contains(""""color":{"field":"category","type":"nominal""""))
    assert(spec.contains(""""domain":["food","rent"]"""))
    assert(spec.contains(""""category":"food""""))

  test("title and size options land in the spec"):
    val VegaChart(spec) = frame.plot.titled("Spending").sized(700, 300).line(col.month, col.total)
    assert(spec.contains(""""title":"Spending""""))
    assert(spec.contains(""""width":700"""))
    assert(spec.contains(""""height":300"""))

  test("YearMonth columns get a month-precision time format"):
    val VegaChart(spec) = frame.plot.line(col.month, col.total)
    assert(spec.contains(""""axis":{"format":"%b %Y"}"""))

  test("series beyond maxSeries fold into Other, keeping the largest"):
    val many = DataFrame.from(
      (1 to 5).flatMap(i =>
        List(
          Row(ym("2024-01"), s"cat$i", BigDecimal(i * 100)),
          Row(ym("2024-02"), s"cat$i", BigDecimal(i * 100))
        )
      )
    )
    val VegaChart(spec) = many.plot.maxSeries(3).line(col.month, col.total, col.category)
    // top two by |total| kept, the rest folded per month
    assert(spec.contains(""""domain":["cat4","cat5","Other"]"""))
    assert(spec.contains(""""category":"Other""""))
    // folded rows sum cat1+cat2+cat3 = 600 per month
    assert(spec.contains(""""total":600,"category":"Other""""))
    assert(!spec.contains(""""category":"cat1""""))

  test("nominal x axis keeps frame row order"):
    case class CatRow(category: String, total: BigDecimal)
    val byCat = DataFrame.from(
      List(CatRow("zeta", BigDecimal(5)), CatRow("alpha", BigDecimal(3)))
    )
    val VegaChart(spec) = byCat.plot.bar(col.category, col.total)
    assert(spec.contains(""""sort":null"""))

  test("spec is valid JSON shape (balanced, escapes strings)"):
    case class Odd(`name "x"`: String, n: Int)
    val df = DataFrame.from(List(Odd("a\"b\\c", 1)))
    val VegaChart(spec) = df.plot.bar(col.`name "x"`, col.n)
    assert(spec.contains("\"name \\\"x\\\"\":\"a\\\"b\\\\c\""))
end PlotSuite
