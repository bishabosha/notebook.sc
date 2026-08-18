package notebook.ui

import com.raquo.laminar.api.L.*

import notebook.core.{TypeNode, TypeTree}

/** Renders a type syntax tree with token-level highlighting; refinement
  * bodies (`{ ... }`) are foldable, collapsed by default, so huge types like
  * `Mirror.Of[...]` stay one line until expanded.
  */
object TypeView:

  def apply(tree: TypeTree): HtmlElement =
    span(cls := "ty", render(tree.root))

  private def punct(s: String): HtmlElement = span(cls := "ty-punct", s)

  private def interleave(nodes: Vector[TypeNode], sep: String): Vector[Node] =
    nodes.zipWithIndex.flatMap { (n, i) =>
      if i == 0 then Vector(render(n)) else Vector(punct(sep), render(n))
    }

  private def render(node: TypeNode): HtmlElement = node match
    case TypeNode.Ref(name)     => span(cls := "ty-name", name)
    case TypeNode.Constant(v)   => span(cls := "ty-const", v)
    case TypeNode.Other(text)   => span(cls := "ty-other", text)
    case TypeNode.Applied(tycon, args) =>
      span(render(tycon), punct("["), interleave(args, ", "), punct("]"))
    case TypeNode.TupleOf(elems) =>
      span(punct("("), interleave(elems, ", "), punct(")"))
    case TypeNode.NamedTupleOf(names, values) =>
      span(
        punct("("),
        names.zip(values).zipWithIndex.flatMap { case ((n, v), i) =>
          val entry = Vector[Node](span(cls := "ty-label", n), punct(": "), render(v))
          if i == 0 then entry else punct(", ") +: entry
        },
        punct(")")
      )
    case TypeNode.FunctionOf(params, result) =>
      span(punct("("), interleave(params, ", "), punct(") => "), render(result))
    case TypeNode.Infix(op, operands) =>
      span(interleave(operands, s" $op "))
    case TypeNode.Refined(base, kinds, names, values) =>
      val openVar = Var(false)
      span(
        render(base),
        child <-- openVar.signal.map { open =>
          if !open then
            span(
              cls := "ty-fold",
              title := s"${names.length} members — click to expand",
              onClick --> (_ => openVar.set(true)),
              "{…}"
            )
          else
            span(
              punct("{"),
              span(
                cls := "ty-fold",
                title := "collapse",
                onClick --> (_ => openVar.set(false)),
                " –"
              ),
              div(
                cls := "ty-members",
                kinds.lazyZip(names).lazyZip(values).toVector.map { (kind, name, value) =>
                  div(
                    cls := "ty-member",
                    span(cls := "ty-kw", kind + " "),
                    span(cls := "ty-label", name),
                    punct(" = "),
                    render(value)
                  )
                }
              ),
              punct("}")
            )
        }
      )
