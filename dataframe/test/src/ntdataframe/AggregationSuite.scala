package ntdataframe

import java.time.{LocalDate, YearMonth}

import ntdataframe.DataFrame.{col, group, fun, sum, mean, min, max}

/** Acceptance test: fincalc's `aggregateMonthlyData` (YearMonth × Category
  * totals over BigDecimal amounts) expressed as dataframe operations.
  */
class AggregationSuite extends munit.FunSuite:
  import TupleUtils.{given scala.deriving.Mirror}

  case class Tx(date: LocalDate, category: String, diff: BigDecimal)

  val txs = List(
    Tx(LocalDate.parse("2024-01-03"), "food", BigDecimal("-12.50")),
    Tx(LocalDate.parse("2024-01-15"), "food", BigDecimal("-7.25")),
    Tx(LocalDate.parse("2024-01-20"), "rent", BigDecimal("-900")),
    Tx(LocalDate.parse("2024-02-01"), "food", BigDecimal("-20.00")),
    Tx(LocalDate.parse("2024-02-11"), "salary", BigDecimal("3000")),
    Tx(LocalDate.parse("2024-02-27"), "food", BigDecimal("-5.00"))
  )

  type TxMonth = (date: LocalDate, category: String, diff: BigDecimal, month: YearMonth)

  def withMonth: DataFrame[TxMonth] = DataFrame
    .from(txs)
    .withComputed((month = fun((d: LocalDate) => YearMonth.from(d))(col.date)))

  test("fincalc monthly aggregation: multi-key groupBy + sum"):
    val aggregated = withMonth
      .groupBy(col.month, col.category)
      .agg(group.key ++ (total = sum(col.diff)))
    val monthly = aggregated.sort(col.month)

    val rows = Seq.from(monthly.materialiseRows)
    assertEquals(
      rows,
      Seq(
        (month = YearMonth.of(2024, 1), category = "food", total = BigDecimal("-19.75")),
        (month = YearMonth.of(2024, 1), category = "rent", total = BigDecimal("-900")),
        (month = YearMonth.of(2024, 2), category = "food", total = BigDecimal("-25.00")),
        (month = YearMonth.of(2024, 2), category = "salary", total = BigDecimal("3000"))
      )
    )

  test("multi-key group lookup"):
    val grouped = withMonth.groupBy(col.month, col.category)
    val janFood = grouped.get((YearMonth.of(2024, 1), "food")).get
    assertEquals(janFood.len, 2)
    assertEquals(grouped.get((YearMonth.of(2024, 3), "food")), None)

  test("row filter by date range"):
    val jan = withMonth.filter(fun((m: YearMonth) => m == YearMonth.of(2024, 1))(col.month))
    assertEquals(jan.len, 3)
    val nothing = withMonth.filter(fun((m: YearMonth) => m == YearMonth.of(2023, 1))(col.month))
    assertEquals(nothing.len, 0)

  test("single-key groupBy agg keeps first-occurrence order and sums"):
    val byCategory = withMonth
      .groupBy(col.category)
      .agg(group.key ++ (total = sum(col.diff), n = group.size))

    val rows = Seq.from(byCategory.materialiseRows)
    assertEquals(
      rows,
      Seq(
        (category = "food", total = BigDecimal("-44.75"), n = 4),
        (category = "rent", total = BigDecimal("-900"), n = 1),
        (category = "salary", total = BigDecimal("3000"), n = 1)
      )
    )

  test("mean, min and max aggregations"):
    val stats = withMonth
      .groupBy(col.category)
      .agg((cat = group.key.category, avg = mean(col.diff), lo = min(col.diff), hi = max(col.diff)))

    val rows = Seq.from(stats.materialiseRows)
    assertEquals(
      rows.head,
      (
        cat = "food",
        avg = BigDecimal("-11.1875"),
        lo = BigDecimal("-20.00"),
        hi = BigDecimal("-5.00")
      )
    )
