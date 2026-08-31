package ntdataframe

import java.time.{LocalDate, YearMonth}

import ntdataframe.DataFrame.{col, fun, lit, sum, max, count, cumSum, scan, row, ===, !==, map, map2, map3, map4, map5, containsSubstring, nonEmpty, unary_!, unary_-, &&, ||, <, >, >=, +, -, `*`, orElse, getOrElse, isIn}

/** select / aggregate / expression operators / cumSum / multi-column sort /
  * toVector / writeCSV round-trip — the 0.1.13 ceremony-reduction batch.
  */
class VerbsSuite extends munit.FunSuite:

  case class Tx(kind: String, date: LocalDate, name: String, amount: BigDecimal)

  def d(s: String): LocalDate = LocalDate.parse(s)

  val txs = List(
    Tx("A", d("2024-01-05"), "coffee", BigDecimal("-3.50")),
    Tx("B", d("2024-01-10"), "rent", BigDecimal("-900")),
    Tx("A", d("2024-02-01"), "salary", BigDecimal("3000")),
    Tx("A", d("2024-02-14"), "flowers", BigDecimal("-20")),
    Tx("B", d("2024-03-01"), "rent", BigDecimal("-900"))
  )

  val frame: DataFrame[Tx] = DataFrame.from(txs)

  test("select projects, renames, and computes in one verb"):
    val slim = frame.select(
      (
        account = col.kind,
        month = col.date.map(YearMonth.from),
        amount = col.amount
      )
    )
    assertEquals(slim.columnNames.toSeq, Seq("account", "month", "amount"))
    val first = slim.materialiseRows.next()
    assertEquals(first.account, "A")
    assertEquals(first.month, YearMonth.of(2024, 1))

  test("select of plain col refs is zero-copy rename"):
    val slim = frame.select((who = col.kind, what = col.name))
    assertEquals(
      Seq.from(slim.materialiseRows.map(r => (r.who, r.what))).take(2),
      Seq(("A", "coffee"), ("B", "rent"))
    )

  test("aggregate returns whole-frame values directly"):
    val stats = frame.aggregate(
      (total = sum(col.amount), latest = max(col.date), n = count)
    )
    assertEquals(stats.total, BigDecimal("1176.50"))
    assertEquals(stats.latest, d("2024-03-01"))
    assertEquals(stats.n, txs.length)

  test("expression operators: === and logical ops in filter"):
    val rents = frame.filter(col.name === lit("rent"))
    assertEquals(rents.len, 2)
    val notRentA = frame.filter((col.name !== lit("rent")) && (col.kind === lit("A")))
    assertEquals(notRentA.len, 3)
    val either = frame.filter((col.name === lit("coffee")) || (col.name === lit("salary")))
    assertEquals(either.len, 2)
    val negated = frame.filter(!(col.name === lit("rent")))
    assertEquals(negated.len, 3)

  test("expression operators: ordering, string ops, isIn, map"):
    val feb = frame.filter(col.date >= lit(d("2024-02-01")))
    assertEquals(feb.len, 3)
    val early = frame.filter(col.date < lit(d("2024-01-10")))
    assertEquals(early.len, 1)
    val f = frame.filter(col.name.containsSubstring(lit("off")))
    assertEquals(f.len, 1)
    val ne = frame.filter(col.name.nonEmpty)
    assertEquals(ne.len, txs.length)
    val chosen = frame.filter(col.name.isIn(Set("rent", "salary")))
    assertEquals(chosen.len, 3)
    val upper = frame.withColumns((up = col.name.map(_.toUpperCase)))
    assertEquals(upper.materialiseRows.next().up, "COFFEE")

  test("cumSum is the running-sum scan"):
    val sorted: DataFrame[Tx] = frame.sort(col.date)
    val cum = sorted.withScan((running = cumSum(col.amount)))
    assertEquals(
      Seq.from(cum.materialiseRows.map(_.running)),
      Seq(
        BigDecimal("-3.50"),
        BigDecimal("-903.50"),
        BigDecimal("2096.50"),
        BigDecimal("2076.50"),
        BigDecimal("1176.50")
      )
    )

  test("multi-column sort is lexicographic and stable"):
    val byKindDate = frame.sort(col.kind, col.date)
    assertEquals(
      Seq.from(byKindDate.materialiseRows.map(_.name)),
      Seq("coffee", "salary", "flowers", "rent", "rent")
    )
    val desc = frame.sortDesc(col.kind, col.date)
    assertEquals(
      Seq.from(desc.materialiseRows.map(_.name)),
      Seq("rent", "rent", "flowers", "salary", "coffee")
    )

  test("toVector materialises all rows"):
    assertEquals(frame.toVector, txs.toVector)

  test("writeCSV round-trips through readCSV"):
    case class Tricky(name: String, note: String, amount: BigDecimal, when: LocalDate)
    val rows = List(
      Tricky("plain", "no escaping", BigDecimal("1.50"), d("2024-01-01")),
      Tricky("comma, inside", "quote \" inside", BigDecimal("-2"), d("2024-02-02")),
      Tricky("", "blank name above", BigDecimal("0"), d("2024-03-03"))
    )
    val df = DataFrame.from(rows)
    val csv = df.writeCSV
    val back = DataFrame.readCSV[Tricky](csv.linesIterator.toList)
    assertEquals(back.toVector, rows.toVector)

  test("writeCSV writes Option blanks that read back as None"):
    case class Maybe(id: Int, tag: Option[String])
    val rows = List(Maybe(1, Some("x")), Maybe(2, None))
    val df = DataFrame.from(rows)
    val back = DataFrame.readCSV[Maybe](df.writeCSV.linesIterator.toList)
    assertEquals(back.toVector, rows.toVector)

  test("map2/map3 infer input types from the columns"):
    val labelled = frame.withColumns(
      (
        pair = (col.kind, col.name).map2((k, n) => s"$k/$n"),
        triple = (col.kind, col.date, col.amount).map3((k, d, a) => s"$k$d$a")
      )
    )
    val first = labelled.materialiseRows.next()
    assertEquals(first.pair, "A/coffee")
    assertEquals(first.triple, s"A${d("2024-01-05")}-3.50")

  test("map4/map5 infer input types from the columns"):
    val labelled = frame.withColumns(
      (
        four = (col.kind, col.date, col.name, col.amount).map4((k, d, n, a) => s"$k$d$n$a"),
        five = (col.kind, col.date, col.name, col.amount, col.kind).map5((k, d, n, a, k2) =>
          s"$k$d$n$a$k2"
        )
      )
    )
    val first = labelled.materialiseRows.next()
    assertEquals(first.four, s"A${d("2024-01-05")}coffee-3.50")
    assertEquals(first.five, s"A${d("2024-01-05")}coffee-3.50A")

  test("lit is a plan-visible constant column"):
    val tagged = frame.select((name = col.name, source = lit("import"), n = lit(1)))
    assertEquals(
      Seq.from(tagged.materialiseRows.map(r => (r.name, r.source, r.n))).take(2),
      Seq(("coffee", "import", 1), ("rent", "import", 1))
    )

  test("partition splits both sides in one pass"):
    val (negatives, positives) = frame.partition(col.amount < lit(BigDecimal(0)))
    assertEquals(negatives.len, 4)
    assertEquals(positives.len, 1)
    assertEquals(positives.materialiseRows.next().name, "salary")

  test("requireRows passes through and names the failing row"):
    assertEquals(frame.requireRows("has name")(col.name.nonEmpty).len, frame.len)
    val err = intercept[IllegalStateException]:
      frame.requireRows("all positive")(col.amount >= lit(BigDecimal(0)))
    assert(err.getMessage.nn.contains("all positive"), err.getMessage)
    assert(err.getMessage.nn.contains("coffee"), err.getMessage)

  test("occurrence counts equal values 1-based in row order"):
    val sorted: DataFrame[Tx] = frame.sort(col.date)
    val idx = sorted.withScan((nth = DataFrame.occurrence(col.kind)))
    assertEquals(
      Seq.from(idx.materialiseRows.map(r => (r.kind, r.nth))),
      Seq(("A", 1), ("B", 1), ("A", 2), ("A", 3), ("B", 2))
    )

  test("headOption and lastOption"):
    assertEquals(frame.headOption.map(_.name), Some("coffee"))
    assertEquals(frame.lastOption.map(_.name), Some("rent"))
    val empty = frame.filter(col.name === lit("nope"))
    assertEquals(empty.headOption, None)
    assertEquals(empty.lastOption, None)

  test("reverse flips row order"):
    assertEquals(frame.reverse.toVector, txs.reverse.toVector)
    assertEquals(frame.reverse.reverse.toVector, txs.toVector)

  test("values extracts one expression's column"):
    assertEquals(frame.values(col.name), txs.map(_.name).toVector)
    // bare dense col refs wrap the backing array (primitive columns included)
    val nth = frame.withScan((nth = DataFrame.occurrence(col.kind)))
    assertEquals(nth.values(col.nth), Vector(1, 1, 2, 3, 2))
    // lit columns are RLE-sparse — values inflates them
    val tagged = frame.withColumns((source = lit("test")))
    assertEquals(tagged.values(col.source), Vector.fill(txs.length)("test"))
    assertEquals(
      frame.values((col.kind, col.name).map2((k, n) => s"$k/$n")).take(2),
      Vector("A/coffee", "B/rent")
    )

  test("foreach iterates rows in order"):
    val seen = collection.mutable.ListBuffer.empty[String]
    for tx <- frame do seen += tx.name
    assertEquals(seen.toList, txs.map(_.name))

  test("composite-key groupBy still deduplicates and orders after key rework"):
    val g = frame.groupBy(col.kind, col.name)
    assertEquals(g.keys.len, 4) // (A,coffee) (B,rent) (A,salary) (A,flowers)
    assertEquals(g.get(("B", "rent")).map(_.len), Some(2))
    val gs = g.groups.toSeq
    assertEquals(gs.map(_(0)), Seq(("A", "coffee"), ("B", "rent"), ("A", "salary"), ("A", "flowers")))

  test("reified arithmetic on numeric columns"):
    val computed = frame.withColumns(
      (
        twice = col.amount * lit(BigDecimal(2)),
        negated = -col.amount,
        shifted = col.amount + lit(BigDecimal(1)),
        zero = col.amount - col.amount
      )
    )
    val first = computed.materialiseRows.next()
    assertEquals(first.twice, BigDecimal("-7.00"))
    assertEquals(first.negated, BigDecimal("3.50"))
    assertEquals(first.shifted, BigDecimal("-2.50"))
    assertEquals(first.zero, BigDecimal(0))

  test("column-vs-column comparisons"):
    val tagged = frame.withColumns((cutoff = lit(d("2024-02-01"))))
    assertEquals(tagged.filter(col.date >= col.cutoff).len, 3)
    assertEquals(tagged.filter(col.date < col.cutoff).len, 2)

  test("leftJoin wraps right columns in Option; orElse/getOrElse coalesce"):
    case class Cat(name: String, category: String)
    val cats = DataFrame.from(List(Cat("rent", "housing"), Cat("coffee", "drinks")))
    val joined = frame.leftJoin(cats, col.name)
    assertEquals(
      Seq.from(joined.materialiseRows.map(_.category)),
      Seq(Some("drinks"), Some("housing"), None, None, Some("housing"))
    )
    case class Fallback(name: String, alt: String)
    val alts = DataFrame.from(List(Fallback("salary", "income")))
    val j2 = joined.leftJoin(alts, col.name)
    val chained = j2.withColumns((chosen = col.category.orElse(col.alt).getOrElse(lit("?"))))
    assertEquals(
      Seq.from(chained.materialiseRows.map(_.chosen)),
      Seq("drinks", "housing", "income", "?", "housing")
    )

  test("concat joins string expressions with a separator"):
    val labelled = frame.withColumns((label = DataFrame.concatStr("/")(col.kind, col.name)))
    assertEquals(labelled.materialiseRows.next().label, "A/coffee")

  test("of and empty frame literals"):
    assertEquals(DataFrame.of(txs(0), txs(1)).toVector, Vector(txs(0), txs(1)))
    assertEquals(DataFrame.empty[Tx].len, 0)

  test("groupBy transform maps groups and merges in group order"):
    val sorted: DataFrame[Tx] = frame.sort(col.date)
    val ranked = sorted
      .groupBy(col.kind)
      .transform((_, g) => g.withScan((nth = DataFrame.occurrence(col.kind))))
    assertEquals(
      Seq.from(ranked.materialiseRows.map(r => (r.kind, r.nth))),
      Seq(("A", 1), ("A", 2), ("A", 3), ("B", 1), ("B", 2))
    )
    val none = DataFrame.empty[Tx].groupBy(col.kind).transform((_, g) => g)
    assertEquals(none.len, 0)

  test("withScanBy folds each key independently"):
    val sorted: DataFrame[Tx] = frame.sort(col.date)
    val bal = sorted.withScanBy(col.kind, (running = cumSum(col.amount)))
    assertEquals(
      Seq.from(bal.materialiseRows.map(_.running)),
      Seq(
        BigDecimal("-3.50"),
        BigDecimal("-900"),
        BigDecimal("2996.50"),
        BigDecimal("2976.50"),
        BigDecimal("-1800")
      )
    )

  test("crossJoin pairs every left row with every right row, left-major"):
    case class K(team: String)
    case class M(round: Int)
    val ks = DataFrame.of(K("A"), K("B"))
    val ms = DataFrame.of(M(1), M(2), M(3))
    val grid = ks.crossJoin(ms)
    assertEquals(grid.len, 6)
    assertEquals(
      Seq.from(grid.materialiseRows.map(r => (r.team, r.round))),
      Seq(("A", 1), ("A", 2), ("A", 3), ("B", 1), ("B", 2), ("B", 3))
    )
    assertEquals(ks.crossJoin(DataFrame.empty[M]).len, 0)

  test("crossJoin + leftJoinDefault is per-group axis completion"):
    case class Agg(team: String, round: Int, pts: Int)
    val aggs = DataFrame.of(Agg("A", 1, 5), Agg("B", 3, 7))
    val ks = DataFrame.of((team = "A"), (team = "B"))
    val ms = DataFrame.of((round = 1), (round = 2), (round = 3))
    val dense = ks.crossJoin(ms).leftJoinDefault(aggs, col.team, col.round, (pts = 0))
    assertEquals(
      Seq.from(dense.materialiseRows.map(r => (r.team, r.round, r.pts))),
      Seq(("A", 1, 5), ("A", 2, 0), ("A", 3, 0), ("B", 1, 0), ("B", 2, 0), ("B", 3, 7))
    )

  test("concat aligns mixed density (lit-sparse + dense)"):
    val a = frame.head(2).withColumns((source = lit("x"))) // sparse source col
    val b = frame.tail(2).withColumns((source = col.name.map(_ => "y"))) // dense
    val both = a.concat(b)
    assertEquals(both.values(col.source), Vector("x", "x", "y", "y"))
    val bothRev = b.concat(a)
    assertEquals(bothRev.values(col.source), Vector("y", "y", "x", "x"))
end VerbsSuite
