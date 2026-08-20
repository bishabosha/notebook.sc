package ntdataframe

import java.time.LocalDate

import ntdataframe.DataFrame.col

/** distinctOn / rename / join / leftJoinDefault — the relational ops the
  * fincalc ledger pipeline needs (merge accounts, unify vendor schemas,
  * apply id → category lookups).
  */
class OpsSuite extends munit.FunSuite:
  import TupleUtils.{given scala.deriving.Mirror}

  case class Row(id: String, date: LocalDate, name: String, amount: BigDecimal)

  def d(s: String): LocalDate = LocalDate.parse(s)

  val rows = List(
    Row("a", d("2024-01-01"), "coffee", BigDecimal("-3.50")),
    Row("b", d("2024-01-02"), "rent", BigDecimal("-900")),
    Row("a", d("2024-01-01"), "coffee dup", BigDecimal("-3.50")),
    Row("a", d("2024-01-03"), "same id, later date", BigDecimal("-1.00")),
    Row("c", d("2024-01-04"), "salary", BigDecimal("3000"))
  )

  def frame: DataFrame[Row] = DataFrame.from(rows)

  test("distinctOn single key keeps first occurrences in order"):
    val df = frame.distinctOn(col.id)
    assertEquals(Seq.from(df.materialiseRows.map(_.name)), Seq("coffee", "rent", "salary"))

  test("distinctOn two keys — the mergeCompatible dedup"):
    val df = frame.distinctOn(col.id, col.date)
    assertEquals(
      Seq.from(df.materialiseRows.map(_.name)),
      Seq("coffee", "rent", "same id, later date", "salary")
    )

  test("distinct on all columns"):
    val doubled = frame.merge(frame)
    assertEquals(doubled.len, rows.length * 2)
    assertEquals(doubled.distinct.len, rows.length)

  test("rename is zero-copy on values and rewrites the schema"):
    val df = frame.rename(col.amount, "diff")
    assertEquals(df.columnNames.toSeq, Seq("id", "date", "name", "diff"))
    val total = df.materialiseRows.map(_.diff).sum
    assertEquals(total, rows.map(_.amount).sum)

  test("rename refuses a clashing target name"):
    intercept[IllegalArgumentException]:
      frame.rename(col.amount, "name")

  test("inner join appends right columns and drops unmatched"):
    val cats = DataFrame.column((id = Seq("a", "b"))).withValue((category = "spend"))
    val joined = frame.join(cats, col.id)
    assertEquals(joined.columnNames.toSeq, Seq("id", "date", "name", "amount", "category"))
    // "c" has no match and is dropped; all four a/b rows survive
    assertEquals(joined.len, 4)
    assert(joined.materialiseRows.forall(_.category == "spend"))

  test("leftJoinDefault keeps unmatched rows with defaults"):
    val cats = DataFrame
      .column((id = Seq("a", "b")))
      .withComputed((category = DataFrame.fun((i: String) => s"cat-$i")(col.id)))
    val joined = frame.leftJoinDefault(cats, col.id, (category = "unknown"))
    assertEquals(joined.len, rows.length)
    val byId = Seq.from(joined.materialiseRows.map(r => r.id -> r.category))
    assertEquals(
      byId,
      Seq("a" -> "cat-a", "b" -> "cat-b", "a" -> "cat-a", "a" -> "cat-a", "c" -> "unknown")
    )

  test("join rejects a non-unique right side"):
    val dup = DataFrame.column((id = Seq("a", "a"))).withValue((category = "x"))
    intercept[IllegalArgumentException]:
      frame.join(dup, col.id)
end OpsSuite
