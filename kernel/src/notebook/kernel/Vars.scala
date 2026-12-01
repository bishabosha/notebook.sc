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
  * exported value binding, or (stage one of "everything is a reactive var",
  * TODO.md) through the handle itself, which now has two reads that DO make
  * the reading cell re-run, and one that does not:
  *
  *  - [[get]]     — the value; the cell re-runs when the value CHANGES;
  *  - [[updated]] — "is this run part of a write to this var, and with what
  *                  value"; the cell re-runs on EVERY write;
  *  - [[peek]]    — the value, with no subscription (for writers).
  *
  * Which cells re-run is decided by what they actually read while running:
  * each evaluation reports the vars it read and observed.
  */
final class ReactiveVar[A] private[kernel] (val name: String, cellId: String = ""):
  def set(value: A): Unit = Vars.set(name, value)
  def update(f: A => A): Unit = Vars.update[A](name, f)

  /** The current value. Reading it this way subscribes the cell to the
    * var's VALUE: it re-runs when a write changes the value (a write of an
    * equal value does not re-run it).
    */
  def get: A = Vars.read[A](name)

  /** `Some(current value)` exactly when this cell is running as part of the
    * transaction of a write to this var — from any writer, changed value or
    * not — and `None` on every other run. Asking subscribes the cell to the
    * var's WRITES: it re-runs on every one.
    *
    * {{{
    * request.updated.foreach(r => save(r))   // act on each write, once
    * }}}
    *
    * A cell that observes a var and then writes it sees its own write as a
    * further transaction, so it must not write unconditionally.
    */
  def updated: Option[A] = Vars.observe[A](name, cellId)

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
  // every write of the current evaluation, changed value or not
  private val touchLog = mutable.LinkedHashSet.empty[String]
  // vars the current evaluation read through `get` / asked `updated` of
  private val readLog = mutable.LinkedHashSet.empty[String]
  private val observeLog = mutable.LinkedHashSet.empty[String]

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
    ReactiveVar[A](name, WidgetRuntime.managedIdFor(name))

  /** [[ReactiveVar.get]]: the value, recording that this evaluation read it. */
  def read[A](name: String): A =
    readLog += name
    get[A](name)

  /** [[ReactiveVar.updated]]: the server threads the var whose write is
    * being propagated into every evaluation of that transaction, as the
    * cascade's trigger (the var's managed cell id).
    */
  def observe[A](name: String, cellId: String): Option[A] =
    observeLog += name
    if cellId.nonEmpty && EvalContext.trigger.contains(cellId) then Some(get[A](name)) else None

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
    touchLog += name
    if changed then writeLog += name

  /** Read-modify-write in one step (`Vars.update[Int]("n", _ + 1)`). */
  def update[A](name: String, f: A => A): Unit =
    set(name, f(get[A](name)))

  private[kernel] def beginWrites(): Unit =
    writeLog.clear()
    touchLog.clear()
    readLog.clear()
    observeLog.clear()
  private[kernel] def endWrites(): Vector[String] =
    val ws = writeLog.toVector
    writeLog.clear()
    ws
  private def drain(log: mutable.LinkedHashSet[String]): Vector[String] =
    val names = log.toVector
    log.clear()
    names
  /** every var written by the evaluation just finished, changed or not */
  private[kernel] def endTouches(): Vector[String] = drain(touchLog)
  private[kernel] def endReads(): Vector[String] = drain(readLog)
  private[kernel] def endObserves(): Vector[String] = drain(observeLog)

  /** Kernel reset: all session state is gone, including var values. */
  private[kernel] def clear(): Unit =
    store.clear()
    declaredTypes.clear()
    writeLog.clear()
    touchLog.clear()
    readLog.clear()
    observeLog.clear()
