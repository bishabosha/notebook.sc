package notebook.kernel

import notebook.core.KernelProtocol.KernelResponse.*

/** Micro-benchmark for the per-eval overhead: evaluates trivial cells and
  * prints the duration/compile/exec split — the gap is kernel bookkeeping
  * (DepScan, wrapper IO, member extraction, display capture). Run with
  * `./mill kernel.test.runMain notebook.kernel.Bench`.
  */
object Bench:
  def main(args: Array[String]): Unit =
    val evaluator = Evaluator(Nil)
    // warm up JIT + resident compiler
    for i <- 1 to 15 do evaluator.eval(s"warm$i", s"val w$i = $i")

    val n = 30
    var total = 0L
    var compile = 0L
    var exec = 0L
    val t0 = System.nanoTime()
    for i <- 1 to n do
      evaluator.eval(s"bench$i", s"val b$i = $i * 2") match
        case ev: Evaluated =>
          total += ev.durationMs
          compile += ev.compileMs
          exec += ev.execMs
        case other => sys.error(s"unexpected: $other")
    val wallMs = (System.nanoTime() - t0) / 1_000_000
    println(s"n=$n wall=${wallMs}ms avg=${wallMs / n}ms")
    println(
      s"avg duration=${total / n}ms compile=${compile / n}ms exec=${exec / n}ms " +
        s"bookkeeping=${(total - compile - exec) / n}ms"
    )

    // a dependent-cell tick, the widget-cascade shape: upstream val + chart-ish dependent
    evaluator.eval("up", "val points = 100")
    for i <- 1 to 10 do evaluator.eval("dep", "val ys = (0 until points).map(_ * 2)\nys.sum")
    var depTotal = 0L
    var depCompile = 0L
    val m = 10
    for i <- 1 to m do
      evaluator.eval("dep", "val ys = (0 until points).map(_ * 2)\nys.sum") match
        case ev: Evaluated =>
          depTotal += ev.durationMs
          depCompile += ev.compileMs
        case other => sys.error(s"unexpected: $other")
    println(s"dependent-cell avg duration=${depTotal / m}ms compile=${depCompile / m}ms")

    // the slider shape: a value-only upstream edit (API unchanged) + the
    // dependent's re-run. The dependent must skip compilation entirely —
    // its classfiles still link against the recompiled upstream.
    var upTotal = 0L
    var tickTotal = 0L
    var tickCompile = 0L
    for i <- 1 to m do
      evaluator.eval("up", s"val points = ${100 + i}") match
        case ev: Evaluated => upTotal += ev.durationMs
        case other         => sys.error(s"unexpected: $other")
      evaluator.eval("dep", "val ys = (0 until points).map(_ * 2)\nys.sum") match
        case ev: Evaluated =>
          tickTotal += ev.durationMs
          tickCompile += ev.compileMs
        case other => sys.error(s"unexpected: $other")
    println(
      s"widget-tick avg: upstream(recompiles)=${upTotal / m}ms " +
        s"dependent duration=${tickTotal / m}ms compile=${tickCompile / m}ms (want 0)"
    )
