package ntdataframe

import java.time.LocalDate

import ntdataframe.DataFrame.{col, fun, group, scan, sum, first, last, row}

/** groups / withScan / withUnpacked / row / composite-key joins / first-last —
  * the windowed and row-level ops that keep the fincalc pipeline (running
  * balances, month-by-month reports, cleaner parses, category lookups) inside
  * the frame world.
  */
class WindowSuite extends munit.FunSuite:
  import TupleUtils.{given scala.deriving.Mirror}

  case class Tx(kind: String, date: LocalDate, name: String, amount: BigDecimal)

  def d(s: String): LocalDate = LocalDate.parse(s)

  val txs = List(
    Tx("A", d("2024-01-05"), "coffee", BigDecimal("-3.50")),
    Tx("B", d("2024-01-10"), "rent", BigDecimal("-900")),
    Tx("A", d("2024-02-01"), "salary", BigDecimal("3000")),
    Tx("A", d("2024-02-14"), "flowers", BigDecimal("-20")),
    Tx("B", d("2024-03-01"), "rent", BigDecimal("-900"))
  )

  // a val, not a def: calling `sort` (default arg + trailing inferred type
  // clause) on a def receiver crashes dotc 3.8.x during default-arg lifting
  val frame: DataFrame[Tx] = DataFrame.from(txs)

  test("groups iterates single-key groups in first-occurrence order"):
    val gs = frame.groupBy(col.kind).groups.toSeq
    assertEquals(gs.map(_(0)), Seq("A", "B"))
    assertEquals(gs.map(_(1).len), Seq(3, 2))
    assertEquals(
      Seq.from(gs(0)(1).materialiseRows.map(_.name)),
      Seq("coffee", "salary", "flowers")
    )

  test("groups on a sorted frame yields keys in sorted order (multi-key)"):
    // intermediate vals: dotc 3.8.x crashes on chained calls with inferred
    // trailing type-parameter clauses
    val sorted: DataFrame[Tx] = frame.sort(col.date)
    val monthly = sorted.withComputed((month = fun((d: LocalDate) => d.getMonthValue)(col.date)))
    val gs = monthly.groupBy(col.month, col.kind).groups.toSeq
    assertEquals(gs.map(_(0)), Seq((1, "A"), (1, "B"), (2, "A"), (3, "B")))
    val febA = gs(2)(1)
    assertEquals(Seq.from(febA.materialiseRows.map(_.name)), Seq("salary", "flowers"))

  test("groups agrees with get"):
    val g = frame.groupBy(col.kind)
    for (k, df) <- g.groups do
      assertEquals(Seq.from(df.materialiseRows), Seq.from(g.get(k).get.materialiseRows))

  test("groups works on a sparse (RLE) grouping column"):
    val sorted: DataFrame[Tx] = frame.sort(col.kind)
    val tagged = sorted.withValue((source = "test")) // withValue columns are RLE-sparse
    val sparse = tagged.groupBy(col.source)
    val gs = sparse.groups.toSeq
    assertEquals(gs.map(_(0)), Seq("test"))
    assertEquals(gs(0)(1).len, txs.length)

  test("withScan computes an inclusive running balance"):
    val ledger: DataFrame[Tx] = frame.sort(col.date)
    val bal = ledger.withScan(
      (balance = scan(BigDecimal(1000))((b: BigDecimal, v: BigDecimal) => b + v)(col.amount))
    )
    assertEquals(
      Seq.from(bal.materialiseRows.map(_.balance)),
      Seq(
        BigDecimal("996.50"),
        BigDecimal("96.50"),
        BigDecimal("3096.50"),
        BigDecimal("3076.50"),
        BigDecimal("2176.50")
      )
    )

  test("withScan over two columns and per-group via groups + merge"):
    val sorted: DataFrame[Tx] = frame.sort(col.date)
    val byKind = sorted.groupBy(col.kind)
    val perKind = byKind.groups
      .map: (_, g) =>
        g.withScan(
          (note = scan("")((acc: String, k: String, n: String) => s"$acc/$k:$n")(col.kind, col.name))
        )
      .reduce(_.merge(_))
    assertEquals(
      Seq.from(perKind.materialiseRows.map(_.note)),
      Seq("/A:coffee", "/A:coffee/A:salary", "/A:coffee/A:salary/A:flowers", "/B:rent", "/B:rent/B:rent")
    )

  test("withUnpacked splats a named-tuple expression into columns"):
    val unpacked = frame.withUnpacked(
      fun((n: String, a: BigDecimal) => (upper = n.toUpperCase, sign = a.signum))(
        col.name,
        col.amount
      )
    )
    assertEquals(
      unpacked.columnNames.toSeq,
      Seq("kind", "date", "name", "amount", "upper", "sign")
    )
    assertEquals(
      Seq.from(unpacked.materialiseRows.map(r => (r.upper, r.sign))),
      Seq(("COFFEE", -1), ("RENT", -1), ("SALARY", 1), ("FLOWERS", -1), ("RENT", -1))
    )

  test("row exposes the whole row in schema order"):
    val hashed = frame.withComputed(
      (rowHash = fun((r: NamedTuple.From[Tx]) => r.toTuple.toList.mkString("|"))(row))
    )
    val first = hashed.materialiseRows.next()
    assertEquals(first.rowHash, s"A|${d("2024-01-05")}|coffee|-3.50")

  test("composite-key inner join"):
    case class Lookup(kind: String, date: LocalDate, category: String)
    val cats = DataFrame.from(
      List(
        Lookup("A", d("2024-01-05"), "drinks"),
        Lookup("B", d("2024-01-10"), "housing")
      )
    )
    val joined = frame.join(cats, col.kind, col.date)
    assertEquals(joined.len, 2)
    assertEquals(
      Seq.from(joined.materialiseRows.map(r => (r.name, r.category))),
      Seq(("coffee", "drinks"), ("rent", "housing"))
    )

  test("composite-key leftJoinDefault keeps unmatched rows"):
    case class Lookup(kind: String, date: LocalDate, category: String)
    val cats = DataFrame.from(List(Lookup("A", d("2024-02-01"), "income")))
    val joined = frame.leftJoinDefault(cats, col.kind, col.date, (category = "unknown"))
    assertEquals(joined.len, txs.length)
    assertEquals(
      Seq.from(joined.materialiseRows.map(_.category)),
      Seq("unknown", "unknown", "income", "unknown", "unknown")
    )

  test("three-key leftJoinDefault"):
    case class Lookup(kind: String, date: LocalDate, name: String, category: String)
    val cats = DataFrame.from(List(Lookup("A", d("2024-01-05"), "coffee", "drinks")))
    val joined = frame.leftJoinDefault(cats, col.kind, col.date, col.name, (category = "?"))
    assertEquals(
      Seq.from(joined.materialiseRows.map(_.category)),
      Seq("drinks", "?", "?", "?", "?")
    )

  test("composite-key join rejects a non-unique right side"):
    case class Lookup(kind: String, date: LocalDate, category: String)
    val dup = DataFrame.from(
      List(Lookup("A", d("2024-01-05"), "x"), Lookup("A", d("2024-01-05"), "y"))
    )
    intercept[IllegalArgumentException]:
      frame.join(dup, col.kind, col.date)

  test("first and last aggregations"):
    val sorted: DataFrame[Tx] = frame.sort(col.date)
    val byKind = sorted.groupBy(col.kind)
    val agged = byKind.agg(group.key ++ (firstName = first(col.name), lastName = last(col.name)))
    assertEquals(
      Seq.from(agged.materialiseRows.map(r => (r.kind, r.firstName, r.lastName))),
      Seq(("A", "coffee", "flowers"), ("B", "rent", "rent"))
    )

  test("fun arity 4 and 5"):
    val f4 = frame.withComputed(
      (
        combo = fun((k: String, dt: LocalDate, n: String, a: BigDecimal) => s"$k$dt$n$a")(
          col.kind,
          col.date,
          col.name,
          col.amount
        )
      )
    )
    assertEquals(f4.materialiseRows.next().combo, s"A${d("2024-01-05")}coffee-3.50")
