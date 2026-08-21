package notebook.kernel

import scala.collection.mutable
import scala.quoted.*

import notebook.core.{Widget, WidgetSpec}

/** In-memory reactive variables: the DAG-honest cross-cell `var`.
  *
  * `Vars.reactive("x", init)` declares one; like a widget, the value
  * materializes downstream in a managed cell exporting `x`, so readers hang
  * off that cell in the ordinary way. `Vars.set`/`Vars.update` from any cell
  * are reported to the server, which re-runs the managed cell and its
  * dependents after the writing cell's cascade — a write is a transaction,
  * never an invisible mutation.
  *
  * The value lives only in kernel memory (no codec): a kernel restart clears
  * it, the declaring cell re-runs, and `init` re-seeds the store. Cells that
  * read a reactive var are excluded from the output cache for the same
  * reason — their results can't be keyed by source hashes alone.
  */
/** The statically typed write side of a reactive var, returned by
  * [[Vars.reactive]]. Bind it and write through it:
  * {{{
  * val log = Vars.reactive("orderLog", Vector.empty[String])
  * // another cell:      log.update(_ :+ entry)
  * // downstream reader: orderLog.size
  * }}}
  * Writers referencing the handle binding get a real DAG edge onto the
  * declaring cell, so a fresh session always runs the declaration (seeding
  * the store) before any writer. Reading stays downstream through the
  * exported value binding — the handle deliberately has no `get`, which is
  * what keeps the declarer off the update path.
  */
final class ReactiveVar[A] private[kernel] (val name: String):
  def set(value: A): Unit = Vars.set(name, value)
  def update(f: A => A): Unit = Vars.update[A](name, f)

  /** The value right now, read from the store WITHOUT a dependency — this
    * cell will NOT re-run when the var changes. This is the read for
    * writer cells (seed a local, compute, `set` once at the end): reading
    * the exported binding instead would make the writer depend on the var
    * and re-run after its own write. Reactive readers use the binding.
    */
  def peek: A = Vars.get[A](name)

  /** Atomic read-modify-write that returns the new value, so the cell can
    * display or reuse the result without touching the reactive binding.
    * Multiple calls in one cell compose — each sees the previous result.
    */
  def updateAndGet(f: A => A): A =
    Vars.update[A](name, f)
    Vars.get[A](name)

  override def toString: String = s"ReactiveVar($name)"

object Vars:
  private val store = mutable.Map.empty[String, Any]
  private val declaredTypes = mutable.Map.empty[String, String]
  private val writeLog = mutable.LinkedHashSet.empty[String]

  /** Declare a reactive var and get its typed write handle. The static type
    * is captured and spliced into the managed cell's source, so downstream
    * cells see `x: A`, not `Any`. Re-declaring keeps the current value unless
    * the type changed; `init` only runs when there is no value to keep.
    */
  inline def reactive[A](name: String, init: => A): ReactiveVar[A] =
    ${ reactiveImpl[A]('name, 'init) }

  private def reactiveImpl[A: Type](name: Expr[String], init: Expr[A])(using Quotes): Expr[ReactiveVar[A]] =
    import quotes.reflect.*
    val shown = TypeRepr.of[A].show
    '{ Vars.register[A]($name, ${ Expr(shown) }, () => $init) }

  def register[A](name: String, tpe: String, init: () => A): ReactiveVar[A] =
    WidgetRuntime.register(Widget(name, WidgetSpec.ReactiveVar(tpe)))
    val typeChanged = declaredTypes.get(name).exists(_ != tpe)
    if typeChanged || !store.contains(name) then store(name) = init()
    declaredTypes(name) = tpe
    ReactiveVar[A](name)

  /** Read the current value — this is what the managed cell's generated
    * source calls; user cells read the exported binding instead.
    */
  def get[A](name: String): A = store.get(name) match
    case Some(v) => v.asInstanceOf[A]
    case None =>
      throw IllegalStateException(
        s"reactive var '$name' is not initialized — run its declaring cell first"
      )

  /** Overwrite the value. The managed cell and its dependents re-run after
    * the writing cell's own cascade completes — but only when the value
    * actually CHANGED. That change-detection is what lets a cell read and
    * write the same var: the re-run writes the same value again, nothing
    * propagates, and the cascade converges instead of cycling.
    */
  def set[A](name: String, value: A): Unit =
    require(
      store.contains(name),
      s"reactive var '$name' is not declared — declare it with Vars.reactive first"
    )
    val changed =
      try store(name) != value
      catch case _: Throwable => true // unequatable values always propagate
    store(name) = value
    if changed then writeLog += name

  /** Read-modify-write in one step (`Vars.update[Int]("n", _ + 1)`). */
  def update[A](name: String, f: A => A): Unit =
    set(name, f(get[A](name)))

  private[kernel] def beginWrites(): Unit = writeLog.clear()
  private[kernel] def endWrites(): Vector[String] =
    val ws = writeLog.toVector
    writeLog.clear()
    ws

  /** Kernel reset: all session state is gone, including var values. */
  private[kernel] def clear(): Unit =
    store.clear()
    declaredTypes.clear()
    writeLog.clear()
