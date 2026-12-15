package notebook.api

import scalanotation.ReadWriter

/** Declarations of reactive vars — see [[Var]]. Each must be the right-hand
  * side of a `val`.
  */

/** Expands to the name of the enclosing `val`. */
inline def enclosingValName: String = ${ Var.valName }

/** Plain state, with no editor. */
inline def reactive[A](init: => A)(using ReadWriter[A]): Var[A] =
  Var.declare(enclosingValName, None, init)

/** A dropdown over `options`. The default is `default` when it is one of the
  * options, otherwise the first option (or `""` when there are none).
  */
inline def select(options: Seq[String], default: String = ""): Var[String] =
  Var.declare(enclosingValName, Some(Control.Select(options.toVector)), Var.choice(options, default))

/** A free-text input. */
inline def text(default: String = ""): Var[String] =
  Var.declare(enclosingValName, Some(Control.Text), default)

/** An integer slider over `[min, max]`; `default` is clamped into range. */
inline def slider(min: Int, max: Int, default: Int, step: Int = 1): Var[Int] =
  Var.declare(enclosingValName, Some(Control.Slider(min, max, step.max(1))), default.max(min).min(max))

/** A button. The var counts presses; what matters is that a press is a
  * write: `go.updated.foreach(_ => run())`.
  */
inline def button(label: String = "run"): Var[Int] =
  Var.declare(enclosingValName, Some(Control.Button(label)), 0)

/** Several fields submitted together, declared as a named tuple of
  * [[field]] descriptions:
  * `val paste = form((file = field.text("day01"), body = field.textArea()))`.
  * The var holds the named tuple of their values, read as `paste.file`.
  */
inline def form[N <: Tuple, V <: Tuple](fields: NamedTuple.NamedTuple[N, V])(using
    ReadWriter[NamedTuple.NamedTuple[N, Tuple.InverseMap[V, FormInput]]]
): FormVar[NamedTuple.NamedTuple[N, Tuple.InverseMap[V, FormInput]]] =
  Var.declareForm[NamedTuple.NamedTuple[N, Tuple.InverseMap[V, FormInput]]](
    enclosingValName,
    scala.compiletime.constValueTuple[N].toList.map(_.toString),
    fields.toTuple.asInstanceOf[Product]
  )

/** An input from outside the notebook: a var the notebook writes whenever
  * the file or directory at `path` changes. Read it to make a cell depend on
  * that path: `val inputs = { inputsDir.get; os.list(dir) }`.
  */
inline def watch(path: String): Var[Long] =
  Var.declare(enclosingValName, Some(Control.Watch(path)), Var.stamp(path))
