package ntdataframe

import ntdataframe.DataFrame.{col, map2, sum, <}

/** Micro-benchmark: what does the interpreted expression path (`fun`/`mapN`
  * routed through `ExprFunc` chains) cost per row versus a hand-written
  * loop over the same column arrays? Run with
  * `./mill dataframe.test.runMain ntdataframe.ExprBench`.
  */
object ExprBench:
  import TupleUtils.{given scala.deriving.Mirror}

  case class Row(id: Int, x: Int, y: Double, b: BigDecimal)

  val N = 1_000_000

  def time[A](label: String, reps: Int = 10)(body: => A): A =
    var best = Long.MaxValue
    var result: A = null.asInstanceOf[A]
    var i = 0
    while i < reps do
      val t0 = System.nanoTime()
      result = body
      val dt = System.nanoTime() - t0
      if dt < best then best = dt
      i += 1
    println(f"$label%-42s ${best / 1e6}%8.2f ms  (${best.toDouble / N}%6.2f ns/row)")
    result

  def main(args: Array[String]): Unit =
    val rows = List.tabulate(N)(i => Row(i, i * 7 % 1000, i * 0.5, BigDecimal(i % 97)))
    val df = DataFrame.from(rows)
    // raw arrays for the handwritten baselines
    val xs = Array.tabulate(N)(i => i * 7 % 1000)
    val ys = Array.tabulate(N)(i => i * 0.5)
    val bs = Array.tabulate(N)(i => BigDecimal(i % 97))

    println(s"rows: $N (best of 10)")
    println("-- filter: Int column < constant")
    val f1 = time("expr    filter(col.x < 500)")(df.filter(col.x < 500))
    val f2 = time("manual  index-collect over Array[Int]"):
      val idx = scala.collection.mutable.ArrayBuilder.ofInt()
      var i = 0
      while i < N do
        if xs(i) < 500 then idx += i
        i += 1
      idx.result()
    println(s"   (lens: ${f1.len} vs ${f2.length})")

    println("-- computed: Int * Double column")
    val c1 = time("expr    (col.x, col.y).map2(_ * _)"):
      df.withComputed((z = (col.x, col.y).map2(_ * _)))
    val c2 = time("manual  fused loop into Array[Double]"):
      val out = new Array[Double](N)
      var i = 0
      while i < N do
        out(i) = xs(i) * ys(i)
        i += 1
      out
    println(s"   (check: ${c1.len} rows, last=${c2.last})")

    println("-- aggregate: BigDecimal sum (the fincalc shape)")
    val s1 = time("expr    aggregate(sum(col.b))")(df.aggregate((total = sum(col.b))))
    val s2 = time("manual  while-loop sum over Array[BigDecimal]"):
      var acc = BigDecimal(0)
      var i = 0
      while i < N do
        acc += bs(i)
        i += 1
      acc
    println(s"   (equal: ${s1.total == s2})")

    println("-- aggregate: Int sum (worst case for boxing)")
    val s3 = time("expr    aggregate(sum(col.x))")(df.aggregate((total = sum(col.x))))
    val s4 = time("manual  while-loop sum over Array[Int]"):
      var acc = 0L
      var i = 0
      while i < N do
        acc += xs(i)
        i += 1
      acc
    println(s"   (values: ${s3.total} vs ${s4})")
end ExprBench
